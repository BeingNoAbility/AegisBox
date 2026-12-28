//! Security-critical linear container mount primitives:
//! minimal synthetic `/dev`, hardened `/proc` (`hidepid=2,gid=65533`), masked RO `/sys`,
//! L1 host UID 0 `/proc/<pid>` masks, `tmpfs`, `bind_mount`, and `setns`.

use aegis_proto::PROCFS_HIDEPID_GID;
use std::collections::HashSet;
use std::ffi::CString;
use std::fs;
use std::path::Path;

pub(super) fn setup_minimal_dev(newroot: &str, enable_gpu: bool) -> Result<(), String> {
    let dev = format!("{newroot}/dev");
    fs::create_dir_all(&dev).map_err(|e| format!("mkdir /dev: {e}"))?;
    // /dev MUST allow opening whitelisted pseudo-devices (NO MS_NODEV!), while keeping MS_NOSUID | MS_NOEXEC
    mount_tmpfs(&dev, "mode=755,size=16M", false, true)?;

    // Minimal safe pseudo-devices ONLY (NO /dev/block/*, /dev/mem, /dev/kmsg, /dev/binder!)
    for (name, major, minor, mode) in [
        ("null", 1u32, 3u32, 0o666u32),
        ("zero", 1, 5, 0o666),
        ("full", 1, 7, 0o666),
        ("random", 1, 8, 0o666),
        ("urandom", 1, 9, 0o666),
        ("tty", 5, 0, 0o666),
    ] {
        let p = CString::new(format!("{dev}/{name}")).unwrap();
        let rdev = libc::makedev(major, minor);
        unsafe {
            let _ = libc::mknod(p.as_ptr(), (libc::S_IFCHR | mode) as _, rdev);
            let _ = libc::chmod(p.as_ptr(), mode as _);
        }
    }

    // Isolated devpts (newinstance) + /dev/ptmx -> pts/ptmx
    let pts = format!("{dev}/pts");
    fs::create_dir_all(&pts).map_err(|e| format!("mkdir /dev/pts: {e}"))?;
    let pts_c = CString::new(pts.as_str()).unwrap();
    let fstype = CString::new("devpts").unwrap();
    let opts = CString::new("newinstance,ptmxmode=0666,mode=0620").unwrap();
    let _ = unsafe {
        libc::mount(
            fstype.as_ptr(),
            pts_c.as_ptr(),
            fstype.as_ptr(),
            libc::MS_NOSUID | libc::MS_NOEXEC,
            opts.as_ptr() as *const libc::c_void,
        )
    };
    let _ = std::os::unix::fs::symlink("pts/ptmx", format!("{dev}/ptmx"));

    // Standard fd symlinks
    let _ = std::os::unix::fs::symlink("/proc/self/fd", format!("{dev}/fd"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/0", format!("{dev}/stdin"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/1", format!("{dev}/stdout"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/2", format!("{dev}/stderr"));

    // /dev/shm tmpfs (512MB)
    let shm = format!("{dev}/shm");
    let _ = fs::create_dir_all(&shm);
    mount_tmpfs(&shm, "mode=1777,size=512M", false, false)?;

    // Optional Adreno GPU whitelist (/dev/kgsl-3d0 + /dev/dma_heap/system + /dev/dma_heap/qcom,system)
    if enable_gpu && Path::new("/dev/kgsl-3d0").exists() {
        let dst = format!("{dev}/kgsl-3d0");
        let _ = fs::write(&dst, b"");
        let _ = bind_mount("/dev/kgsl-3d0", &dst, false, true);

        let heap_dir = format!("{dev}/dma_heap");
        let _ = fs::create_dir_all(&heap_dir);
        for h in ["system", "qcom,system"] {
            let src = format!("/dev/dma_heap/{h}");
            if Path::new(&src).exists() {
                let d = format!("{heap_dir}/{h}");
                let _ = fs::write(&d, b"");
                let _ = bind_mount(&src, &d, false, true);
            }
        }
    }
    Ok(())
}

/// Mount independent per-superblock procfs with `hidepid=2,gid=65533,nosuid,nodev,noexec`
/// (explicit non-zero unused gid prevents UID 0 / GID 0 from silently bypassing hidepid=2!).
pub(super) fn mount_hardened_proc(target: &str, read_only: bool) -> Result<(), String> {
    let src = CString::new("proc").unwrap();
    let dst = CString::new(target).unwrap();
    let opts = CString::new(format!("hidepid=2,gid={PROCFS_HIDEPID_GID}")).unwrap();
    let mut flags = libc::MS_NOSUID | libc::MS_NODEV | libc::MS_NOEXEC;
    if read_only {
        flags |= libc::MS_RDONLY;
    }

    if unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            src.as_ptr(),
            flags,
            opts.as_ptr() as *const libc::c_void,
        )
    } != 0
    {
        return Err(format!(
            "mount hardened procfs({target}, ro={read_only}) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // Mask sensitive kernel files under /proc
    for rel in [
        "sysrq-trigger",
        "kcore",
        "kmsg",
        "keys",
        "acpi",
        "scsi",
        "timer_list",
    ] {
        let p = format!("{target}/{rel}");
        if Path::new(&p).exists() {
            if Path::new(&p).is_dir() {
                let _ = mount_tmpfs(&p, "mode=000,size=4k", true, false);
            } else {
                let _ = bind_mount("/dev/null", &p, true, true);
            }
        }
    }
    // Remount /proc/sys read-only
    let proc_sys = format!("{target}/sys");
    if Path::new(&proc_sys).exists() {
        let _ = bind_mount(&proc_sys, &proc_sys, true, true);
    }
    Ok(())
}

pub(super) fn mount_hardened_sys(target: &str) -> Result<(), String> {
    let src = CString::new("sysfs").unwrap();
    let dst = CString::new(target).unwrap();
    let _ = unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            src.as_ptr(),
            libc::MS_RDONLY | libc::MS_NOSUID | libc::MS_NODEV | libc::MS_NOEXEC,
            std::ptr::null(),
        )
    };
    for rel in ["power", "firmware", "fs/selinux", "kernel/debug", "block"] {
        let p = format!("{target}/{rel}");
        if Path::new(&p).is_dir() {
            let _ = mount_tmpfs(&p, "mode=000,size=4k", true, false);
        }
    }
    Ok(())
}

pub(super) fn collect_host_uid0_pids(container_pids: &HashSet<i32>) -> Vec<i32> {
    let mut out = Vec::new();
    if let Ok(entries) = fs::read_dir("/proc") {
        for ent in entries.flatten() {
            if let Ok(pid) = ent.file_name().to_string_lossy().parse::<i32>() {
                if container_pids.contains(&pid) {
                    continue;
                }
                if let Ok(st) = fs::read_to_string(format!("/proc/{pid}/status")) {
                    for line in st.lines() {
                        if let Some(rest) = line.strip_prefix("Uid:") {
                            if rest.split_whitespace().next() == Some("0") {
                                out.push(pid);
                            }
                            break;
                        }
                    }
                }
            }
        }
    }
    out
}

/// On L1 (GKI 5.15), statically bind-mask every host UID 0 PID directory (/proc/1, vold, netd, aegisd...)
/// inside Lane B's private sub-Mount-NS using a shared empty read-only tmpfs directory.
pub(super) fn mask_host_uid0_proc_dirs(host_root_pids: &[i32]) {
    let mask_dir = "/run/aegis/.proc_mask";
    let _ = fs::create_dir_all(mask_dir);
    if mount_tmpfs(mask_dir, "mode=000,size=4k", true, false).is_err() {
        return;
    }
    for &pid in host_root_pids {
        let target = format!("/proc/{pid}");
        if Path::new(&target).is_dir() {
            let _ = bind_mount(mask_dir, &target, true, true);
        }
    }
}

pub(super) fn mount_tmpfs(
    target: &str,
    opts: &str,
    read_only: bool,
    allow_dev: bool,
) -> Result<(), String> {
    let src = CString::new("tmpfs").unwrap();
    let dst = CString::new(target).unwrap();
    let data = CString::new(opts).unwrap();
    let mut flags = libc::MS_NOSUID;
    if allow_dev {
        flags |= libc::MS_NOEXEC;
    } else {
        flags |= libc::MS_NODEV;
    }
    if read_only {
        flags |= libc::MS_RDONLY;
    }
    if unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            src.as_ptr(),
            flags,
            data.as_ptr() as *const libc::c_void,
        )
    } != 0
    {
        return Err(format!(
            "mount tmpfs {target} failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

pub(super) fn bind_mount(
    src: &str,
    dst: &str,
    read_only: bool,
    noexec: bool,
) -> Result<(), String> {
    let src_c = CString::new(src).unwrap();
    let dst_c = CString::new(dst).unwrap();
    if unsafe {
        libc::mount(
            src_c.as_ptr(),
            dst_c.as_ptr(),
            std::ptr::null(),
            libc::MS_BIND | libc::MS_REC,
            std::ptr::null(),
        )
    } != 0
    {
        return Err(format!(
            "bind mount {src} -> {dst} failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    if read_only {
        let mut rflags =
            libc::MS_BIND | libc::MS_REMOUNT | libc::MS_RDONLY | libc::MS_NOSUID | libc::MS_NODEV;
        if noexec {
            rflags |= libc::MS_NOEXEC;
        }
        let _ = unsafe {
            libc::mount(
                std::ptr::null(),
                dst_c.as_ptr(),
                std::ptr::null(),
                rflags,
                std::ptr::null(),
            )
        };
    }
    Ok(())
}

pub(super) fn enter_ns(pid: i32, ns_name: &str, nstype: libc::c_int) -> Result<(), String> {
    let p = CString::new(format!("/proc/{pid}/ns/{ns_name}")).unwrap();
    let fd = unsafe { libc::open(p.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
    if fd < 0 {
        return Err(format!(
            "open /proc/{pid}/ns/{ns_name} failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let rc = unsafe { libc::setns(fd, nstype) };
    let err = std::io::Error::last_os_error();
    unsafe {
        libc::close(fd);
    }
    if rc != 0 {
        return Err(format!("setns({ns_name}) failed: {err}"));
    }
    Ok(())
}
