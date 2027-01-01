//! Symlink-proof & TOCTOU-proof container `/dev` USB node injection, verified unlink,
//! host `TIOCVHANGUP`, cgroup `usbfs` FD holder detection/termination, and `USBDEVFS_CONNECT`.

use aegis_proto::UsbActiveHolder;
use std::ffi::CStr;
use std::fs;
use std::io;
use std::mem::{size_of, MaybeUninit};
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, OwnedFd};
use std::ptr;
use std::thread;
use std::time::Duration;

use super::classify::{
    probe_single_usb_device, rdev_major, ScannedUsbDevice, CDC_ACM_TTY_MAJOR, USB_DEVICE_MAJOR,
};
use super::DesktopUsbTarget;
use crate::sys::{fchmod, fstat, fstatat_nofollow, kill, open_cloexec, openat_cloexec, to_cstr};

const TMPFS_MAGIC: i64 = 0x0102_1994;
pub(crate) const TIOCVHANGUP: u32 = 0x5437;
pub(crate) const USBDEVFS_IOCTL: u32 = 0xC010_5512;
pub(crate) const USBDEVFS_CONNECT: u32 = 0x5517;
const HOLDER_TERM_WAIT_MS: u64 = 300;
const HOLDER_POLL_STEP_MS: u64 = 25;

#[repr(C)]
pub(crate) struct UsbDevFsIoctl {
    pub ifno: libc::c_int,
    pub ioctl_code: libc::c_int,
    pub data: *mut libc::c_void,
}

#[cfg(target_pointer_width = "64")]
const _: () = assert!(size_of::<UsbDevFsIoctl>() == 16);

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct InjectedNode {
    pub guest_path: String,
    pub rdev: libc::dev_t,
}

/// Open `/proc/<leader_pid>/root` -> `dev` (`O_DIRECTORY | O_NOFOLLOW`), asserting `TMPFS_MAGIC`.
fn open_container_dev(leader_pid: i32) -> Result<(OwnedFd, libc::dev_t), String> {
    if leader_pid <= 1 { return Err("invalid container leader_pid".into()); }
    let root_path = to_cstr(&format!("/proc/{leader_pid}/root"), "container root path")?;
    let root_fd = open_cloexec(&root_path, libc::O_RDONLY | libc::O_DIRECTORY, 0)
        .map_err(|e| format!("open /proc/{leader_pid}/root failed: {e}"))?;
    let dev_fd = openat_cloexec(root_fd.as_fd(), c"dev", libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW, 0)
        .map_err(|e| format!("open container /dev failed: {e}"))?;

    let mut sfs = MaybeUninit::<libc::statfs>::uninit();
    // SAFETY: `dev_fd` is an open directory FD and `sfs` points to writable `libc::statfs`.
    if unsafe { libc::fstatfs(dev_fd.as_raw_fd(), sfs.as_mut_ptr()) } != 0 {
        return Err(format!("fstatfs(container /dev) failed: {}", io::Error::last_os_error()));
    }
    // SAFETY: `libc::fstatfs` returned 0, guaranteeing `sfs` is fully initialized.
    let f_type = unsafe { sfs.assume_init() }.f_type as i64;
    if f_type != TMPFS_MAGIC { return Err(format!("container /dev is not tmpfs (f_type=0x{f_type:x})")); }
    let st = fstat(dev_fd.as_fd()).map_err(|e| format!("fstat(container /dev) failed: {e}"))?;
    #[allow(clippy::unnecessary_cast)]
    Ok((dev_fd, st.st_dev as libc::dev_t))
}

fn open_dir_nofollow(parent: BorrowedFd<'_>, seg: &CStr, expected_st_dev: libc::dev_t) -> io::Result<OwnedFd> {
    let dir_fd = openat_cloexec(parent, seg, libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW, 0)?;
    let st = fstat(dir_fd.as_fd())?;
    #[allow(clippy::unnecessary_cast)]
    if st.st_dev as libc::dev_t != expected_st_dev {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "crossed /dev filesystem boundary"));
    }
    Ok(dir_fd)
}

fn ensure_dir_nofollow(
    parent: BorrowedFd<'_>,
    seg: &CStr,
    mode: libc::mode_t,
    expected_st_dev: libc::dev_t,
) -> Result<OwnedFd, String> {
    // SAFETY: `parent` is a valid directory FD and `seg` is a NUL-terminated path segment.
    if unsafe { libc::mkdirat(parent.as_raw_fd(), seg.as_ptr(), mode) } != 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::EEXIST) {
            return Err(format!("mkdirat({seg:?}) failed: {err}"));
        }
    }
    let dir_fd = open_dir_nofollow(parent, seg, expected_st_dev)
        .map_err(|e| format!("open_dir_nofollow({seg:?}) failed: {e}"))?;
    let _ = fchmod(dir_fd.as_fd(), mode);
    Ok(dir_fd)
}

fn unlinkat_ignore_enoent(dir_fd: BorrowedFd<'_>, leaf: &CStr) -> Result<(), String> {
    // SAFETY: `dir_fd` is a valid directory FD and `leaf` is a NUL-terminated leaf name.
    if unsafe { libc::unlinkat(dir_fd.as_raw_fd(), leaf.as_ptr(), 0) } != 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::ENOENT) {
            return Err(format!("unlinkat({leaf:?}) failed: {err}"));
        }
    }
    Ok(())
}

/// `unlinkat` -> `mknodat(S_IFCHR | 0o600)` -> `fchownat(AT_SYMLINK_NOFOLLOW)` -> `fstatat` verify.
fn mknod_char_verified(
    dir_fd: BorrowedFd<'_>,
    leaf: &CStr,
    rdev: libc::dev_t,
    lane_a_uid: u32,
) -> Result<(), String> {
    unlinkat_ignore_enoent(dir_fd, leaf)?;
    let mode: libc::mode_t = (libc::S_IFCHR | 0o600) as libc::mode_t;
    // SAFETY: `dir_fd` is a verified tmpfs directory FD, `leaf` is NUL-terminated, `rdev` verified.
    if unsafe { libc::mknodat(dir_fd.as_raw_fd(), leaf.as_ptr(), mode, rdev) } != 0 {
        return Err(format!("mknodat({leaf:?}) failed: {}", io::Error::last_os_error()));
    }
    // SAFETY: `dir_fd` is a valid directory FD, `leaf` is NUL-terminated, `AT_SYMLINK_NOFOLLOW` set.
    if unsafe {
        libc::fchownat(
            dir_fd.as_raw_fd(),
            leaf.as_ptr(),
            lane_a_uid as libc::uid_t,
            lane_a_uid as libc::gid_t,
            libc::AT_SYMLINK_NOFOLLOW,
        )
    } != 0
    {
        let err = io::Error::last_os_error();
        let _ = unlinkat_ignore_enoent(dir_fd, leaf);
        return Err(format!("fchownat({leaf:?}) failed: {err}"));
    }
    let st = match fstatat_nofollow(dir_fd, leaf) {
        Ok(st) => st,
        Err(e) => {
            let _ = unlinkat_ignore_enoent(dir_fd, leaf);
            return Err(format!("post-mknod fstatat({leaf:?}) failed: {e}"));
        }
    };
    #[allow(clippy::unnecessary_cast)]
    let verified = (st.st_mode & libc::S_IFMT) == libc::S_IFCHR
        && (st.st_rdev as libc::dev_t) == rdev
        && st.st_uid == lane_a_uid as libc::uid_t
        && (st.st_mode & 0o777) == 0o600;
    if !verified {
        let _ = unlinkat_ignore_enoent(dir_fd, leaf);
        return Err(format!("post-mknod verify mismatch for {leaf:?} (mode=0o{:o}, uid={})", st.st_mode, st.st_uid));
    }
    Ok(())
}

/// Inject verified host `ttyACM*` + `/dev/bus/usb/BBB/DDD` char nodes into container `/dev` tmpfs.
pub(crate) fn inject_usb_device(
    target: &DesktopUsbTarget,
    expected: &ScannedUsbDevice,
) -> Result<(Vec<InjectedNode>, Vec<String>), String> {
    let (dev_fd, dev_st_dev) = open_container_dev(target.leader_pid)?;
    let bus_dir = ensure_dir_nofollow(dev_fd.as_fd(), c"bus", 0o755, dev_st_dev)?;
    let usb_dir = ensure_dir_nofollow(bus_dir.as_fd(), c"usb", 0o755, dev_st_dev)?;
    let c_bbb = to_cstr(&format!("{:03}", expected.info.bus), "usb bus dir")?;
    let c_ddd = to_cstr(&format!("{:03}", expected.info.devnum), "usb devnum leaf")?;
    let bbb_dir = ensure_dir_nofollow(usb_dir.as_fd(), &c_bbb, 0o755, dev_st_dev)?;

    // Re-verify host sysfs identity and lstat st_rdev immediately before node creation.
    let fresh = probe_single_usb_device(&expected.info.sysfs_id)
        .ok_or_else(|| format!("USB device '{}' disappeared before attach", expected.info.sysfs_id))?;
    if fresh.info.bus != expected.info.bus
        || fresh.info.devnum != expected.info.devnum
        || fresh.info.vendor_id != expected.info.vendor_id
        || fresh.info.product_id != expected.info.product_id
        || fresh.usb_rdev != expected.usb_rdev
    {
        return Err(format!("USB device '{}' re-enumerated during attach; retry", expected.info.sysfs_id));
    }

    let mut created = Vec::with_capacity(fresh.tty_rdevs.len() + 1);
    let mut tty_paths = Vec::with_capacity(fresh.tty_rdevs.len());
    for (tty_path, tty_rdev) in &fresh.tty_rdevs {
        let Some(leaf) = tty_path.strip_prefix("/dev/") else { continue };
        let c_leaf = to_cstr(leaf, "tty leaf")?;
        if let Err(e) = mknod_char_verified(dev_fd.as_fd(), &c_leaf, *tty_rdev, target.lane_a_uid) {
            unlink_injected_nodes(target.leader_pid, &created);
            return Err(e);
        }
        created.push(InjectedNode { guest_path: tty_path.clone(), rdev: *tty_rdev });
        tty_paths.push(tty_path.clone());
    }
    if let Err(e) = mknod_char_verified(bbb_dir.as_fd(), &c_ddd, fresh.usb_rdev, target.lane_a_uid) {
        unlink_injected_nodes(target.leader_pid, &created);
        return Err(e);
    }
    created.push(InjectedNode { guest_path: fresh.info.dev_node.clone(), rdev: fresh.usb_rdev });
    Ok((created, tty_paths))
}

/// Safely unlink injected char nodes in container `/dev` after verifying `S_ISCHR && st_rdev`.
pub(crate) fn unlink_injected_nodes(leader_pid: i32, nodes: &[InjectedNode]) {
    if nodes.is_empty() {
        return;
    }
    let Ok((dev_fd, dev_st_dev)) = open_container_dev(leader_pid) else { return };
    for node in nodes {
        let Some(rel) = node.guest_path.strip_prefix("/dev/") else { continue };
        let segs: Vec<&str> = rel.split('/').filter(|s| !s.is_empty()).collect();
        let Some((&leaf, parents)) = segs.split_last() else { continue };
        let mut cur_owned: Option<OwnedFd> = None;
        let mut ok = true;
        for seg in parents {
            let Ok(cseg) = to_cstr(seg, "dev seg") else { ok = false; break };
            let pfd = cur_owned.as_ref().map_or(dev_fd.as_fd(), OwnedFd::as_fd);
            match open_dir_nofollow(pfd, &cseg, dev_st_dev) {
                Ok(next) => cur_owned = Some(next),
                Err(_) => { ok = false; break }
            }
        }
        if !ok {
            continue;
        }
        let Ok(cleaf) = to_cstr(leaf, "dev leaf") else { continue };
        let dir_fd = cur_owned.as_ref().map_or(dev_fd.as_fd(), OwnedFd::as_fd);
        if let Ok(st) = fstatat_nofollow(dir_fd, &cleaf) {
            #[allow(clippy::unnecessary_cast)]
            if (st.st_mode & libc::S_IFMT) == libc::S_IFCHR && (st.st_rdev as libc::dev_t) == node.rdev {
                let _ = unlinkat_ignore_enoent(dir_fd, &cleaf);
            }
        }
    }
}

/// Revoke all open container handles to a host `cdc_acm` `/dev/ttyACM*` node via `TIOCVHANGUP`.
pub(crate) fn vhangup_host_tty(path: &str) {
    if !path.starts_with("/dev/ttyACM") {
        return;
    }
    let Ok(cpath) = to_cstr(path, "host tty path") else { return };
    let Ok(fd) = open_cloexec(&cpath, libc::O_RDONLY | libc::O_NONBLOCK | libc::O_NOCTTY | libc::O_NOFOLLOW, 0) else {
        return;
    };
    if let Ok(st) = fstat(fd.as_fd()) {
        #[allow(clippy::unnecessary_cast)]
        let rdev = st.st_rdev as libc::dev_t;
        if (st.st_mode & libc::S_IFMT) == libc::S_IFCHR && rdev_major(rdev) == CDC_ACM_TTY_MAJOR {
            // SAFETY: `fd` is a verified open `cdc_acm` char device; `TIOCVHANGUP` takes no argument.
            unsafe { let _ = libc::ioctl(fd.as_raw_fd(), TIOCVHANGUP as libc::Ioctl); }
        }
    }
}

/// Scan `<cgroup_dir>/cgroup.procs` for guest tasks holding an open FD matching `target_rdev`.
pub(crate) fn find_cgroup_rdev_holders(
    cgroup_dir: &str,
    leader_pid: i32,
    target_rdev: libc::dev_t,
) -> Vec<UsbActiveHolder> {
    let Ok(procs) = fs::read_to_string(format!("{cgroup_dir}/cgroup.procs")) else { return Vec::new() };
    let mut holders = Vec::new();
    for line in procs.lines() {
        let Ok(pid) = line.trim().parse::<i32>() else { continue };
        if pid <= 1 || pid == leader_pid {
            continue;
        }
        let Ok(comm_raw) = fs::read_to_string(format!("/proc/{pid}/comm")) else { continue };
        let comm = comm_raw.trim().to_string();
        let Ok(fds) = fs::read_dir(format!("/proc/{pid}/fd")) else { continue };
        for fde in fds.flatten() {
            let Ok(cpath) = to_cstr(&fde.path().to_string_lossy(), "proc fd path") else { continue };
            let mut st = MaybeUninit::<libc::stat>::uninit();
            // SAFETY: `stat(2)` follows `/proc/<pid>/fd/<n>` magic symlink to target inode.
            if unsafe { libc::stat(cpath.as_ptr(), st.as_mut_ptr()) } == 0 {
                // SAFETY: `libc::stat` returned 0, guaranteeing `st` is initialized.
                let st = unsafe { st.assume_init() };
                #[allow(clippy::unnecessary_cast)]
                if (st.st_mode & libc::S_IFMT) == libc::S_IFCHR && (st.st_rdev as libc::dev_t) == target_rdev {
                    holders.push(UsbActiveHolder { pid, comm });
                    break;
                }
            }
        }
    }
    holders.sort_by_key(|h| h.pid);
    holders
}

/// Terminate container tasks holding `target_rdev`: re-verify -> `SIGTERM` -> 300ms poll -> `SIGKILL`.
pub(crate) fn terminate_rdev_holders(cgroup_dir: &str, leader_pid: i32, target_rdev: libc::dev_t) {
    let initial = find_cgroup_rdev_holders(cgroup_dir, leader_pid, target_rdev);
    if initial.is_empty() { return; }
    for h in &initial { let _ = kill(h.pid, libc::SIGTERM); }
    for _ in 0..(HOLDER_TERM_WAIT_MS / HOLDER_POLL_STEP_MS).max(1) {
        thread::sleep(Duration::from_millis(HOLDER_POLL_STEP_MS));
        if find_cgroup_rdev_holders(cgroup_dir, leader_pid, target_rdev).is_empty() { return; }
    }
    for h in find_cgroup_rdev_holders(cgroup_dir, leader_pid, target_rdev) {
        let _ = kill(h.pid, libc::SIGKILL);
    }
    for _ in 0..4 {
        thread::sleep(Duration::from_millis(HOLDER_POLL_STEP_MS));
        if find_cgroup_rdev_holders(cgroup_dir, leader_pid, target_rdev).is_empty() { break; }
    }
}

/// Re-bind stock host kernel drivers via `USBDEVFS_IOCTL(USBDEVFS_CONNECT)` ONLY (never `authorized`).
pub(crate) fn reconnect_host_usb_interfaces(dev_node: &str, num_interfaces: u32) {
    if !dev_node.starts_with("/dev/bus/usb/") {
        return;
    }
    let Ok(cpath) = to_cstr(dev_node, "host usbfs path") else { return };
    let Ok(fd) = open_cloexec(&cpath, libc::O_RDWR | libc::O_NONBLOCK | libc::O_NOFOLLOW, 0) else { return };
    let Ok(st) = fstat(fd.as_fd()) else { return };
    #[allow(clippy::unnecessary_cast)]
    let rdev = st.st_rdev as libc::dev_t;
    if (st.st_mode & libc::S_IFMT) != libc::S_IFCHR || rdev_major(rdev) != USB_DEVICE_MAJOR {
        return;
    }
    for ifno in 0..num_interfaces.clamp(1, 16) {
        let mut req = UsbDevFsIoctl {
            ifno: ifno as libc::c_int,
            ioctl_code: USBDEVFS_CONNECT as libc::c_int,
            data: ptr::null_mut(),
        };
        // SAFETY: `fd` is a verified `usbfs` char device and `req` matches `struct usbdevfs_ioctl`.
        unsafe { let _ = libc::ioctl(fd.as_raw_fd(), USBDEVFS_IOCTL as libc::Ioctl, &mut req); }
    }
}
