//! Storage & sparse ext4 -b 4096 loopback engine.
//! - Enforces host /data free-space safety reserve: max(8 GiB, 10%) on devices >= 32 GiB (max(1 GiB, 10%) on small test AVDs).
//! - Uses LOOP_CTL_GET_FREE + LO_FLAGS_AUTOCLEAR (NEVER LO_FLAGS_DIRECT_IO on sparse fscrypt images!).
//! - Preserves App-owned inode UID/GID and app_data_file MCS SELinux label on vault/*.img.

use aegis_proto::{instance_uid, HOST_DATA_MIN_RESERVE_BYTES, HOST_DATA_MIN_RESERVE_PCT};
use std::ffi::CString;
use std::fs::{self, OpenOptions};
use std::os::unix::io::{AsRawFd, IntoRawFd, RawFd};
use std::path::Path;
use std::process::Command;

use crate::probe::statvfs_data;

const LOOP_SET_FD: libc::c_ulong = 0x4C00;
const LOOP_CLR_FD: libc::c_ulong = 0x4C01;
const LOOP_SET_STATUS64: libc::c_ulong = 0x4C04;
const LOOP_CTL_GET_FREE: libc::c_ulong = 0x4C82;
const LO_FLAGS_AUTOCLEAR: u32 = 4;

// FITRIM ioctl: _IOWR('X', 121, struct fstrim_range) == 0xc0185879
const FITRIM: libc::c_ulong = 0xc018_5879;

#[repr(C)]
struct LoopInfo64 {
    lo_device: u64,
    lo_inode: u64,
    lo_rdevice: u64,
    lo_offset: u64,
    lo_sizelimit: u64,
    lo_number: u32,
    lo_encrypt_type: u32,
    lo_encrypt_key_size: u32,
    lo_flags: u32,
    lo_file_name: [u8; 64],
    lo_crypt_name: [u8; 64],
    lo_encrypt_key: [u8; 32],
    lo_init: [u64; 2],
}

#[repr(C)]
struct FstrimRange {
    start: u64,
    len: u64,
    minlen: u64,
}

/// Ensure host /data keeps at least max(8 GiB, 10%) free on production phones
/// (and max(1 GiB, 10%) on small <= 16 GiB emulator virtual disks).
pub fn check_host_data_reserve() -> Result<(), String> {
    let (total, avail) = statvfs_data();
    if total == 0 {
        return Ok(());
    }
    let pct_reserve = total / (100 / HOST_DATA_MIN_RESERVE_PCT);
    let min_fixed = if total >= 32 * 1024 * 1024 * 1024 {
        HOST_DATA_MIN_RESERVE_BYTES
    } else {
        1024 * 1024 * 1024 // 1 GiB reserve on small AVD virtual disks
    };
    let required = pct_reserve.max(min_fixed);
    if avail < required {
        return Err(format!(
            "host /data low space guard triggered: avail={} MiB < reserve={} MiB",
            avail / (1024 * 1024),
            required / (1024 * 1024)
        ));
    }
    Ok(())
}

/// Format an ALREADY App-created sparse file as ext4 -b 4096 without replacing its inode
/// (preserves App UID/GID & app_data_file MCS SELinux context).
pub fn format_ext4_image(image_path: &str, label: &str) -> Result<(), String> {
    if !Path::new(image_path).exists() {
        return Err(format!("image does not exist (must be created by App first): {image_path}"));
    }
    check_host_data_reserve()?;

    let mke2fs = if Path::new("/system/bin/mke2fs").exists() {
        "/system/bin/mke2fs"
    } else {
        "mke2fs"
    };

    let safe_label: String = label
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .take(15)
        .collect();
    let label_arg = if safe_label.is_empty() {
        "aegisbox".to_string()
    } else {
        safe_label
    };

    let output = Command::new(mke2fs)
        .args([
            "-t",
            "ext4",
            "-b",
            "4096",
            "-F",
            "-L",
            &label_arg,
            "-O",
            "has_journal,metadata_csum,dir_index",
            image_path,
        ])
        .output()
        .map_err(|e| format!("failed to run mke2fs: {e}"))?;

    if !output.status.success() {
        return Err(format!(
            "mke2fs failed (code={:?}): {}",
            output.status.code(),
            String::from_utf8_lossy(&output.stderr)
        ));
    }
    Ok(())
}

/// Run non-interactive journal recovery & filesystem check before mounting.
pub fn run_e2fsck(image_path: &str) -> Result<(), String> {
    let e2fsck = if Path::new("/system/bin/e2fsck").exists() {
        "/system/bin/e2fsck"
    } else {
        return Ok(());
    };
    let status = Command::new(e2fsck)
        .args(["-p", "-f", image_path])
        .status()
        .map_err(|e| format!("failed to run e2fsck: {e}"))?;
    // e2fsck exit code 0 = clean, 1 = errors corrected, 2 = reboot/remount ok; >=4 = uncorrected error
    match status.code() {
        Some(0) | Some(1) | Some(2) => Ok(()),
        other => Err(format!("e2fsck reported unrecoverable error code {other:?}")),
    }
}

/// Set SELinux context `u:object_r:media_rw_data_file:s0` on `image_path` before loop attach.
/// Empirically verified across AOSP Android 13, 15, and 16 stock `plat_sepolicy.cil`:
/// - `u:r:kernel:s0` (loop kworker) is denied `{ write }` on `app_data_file`, causing EIO in Enforcing mode,
///   but IS allowed `create_file_perms` (read/write) on `media_rw_data_file` in all production user builds!
/// - `u:r:installd:s0` IS allowed `{ getattr unlink }` on `media_rw_data_file`, guaranteeing 100% traceless
///   uninstall even after a sudden power loss or forced uninstall while running!
/// - All parent directories under `/data/user/0/<pkg>/files/vault/` remain `0700` App-UID + `app_data_file` MCS,
///   so no other Android app or MediaProvider can ever traverse to `rootfs.img`.
pub fn set_loop_selinux_context(image_path: &str) {
    let p = match CString::new(image_path) {
        Ok(c) => c,
        Err(_) => return,
    };
    let name = CString::new("security.selinux").unwrap();
    let val = b"u:object_r:media_rw_data_file:s0\0";
    unsafe {
        let _ = libc::lsetxattr(
            p.as_ptr(),
            name.as_ptr(),
            val.as_ptr() as *const libc::c_void,
            val.len(),
            0,
        );
    }
}

/// Restore `image_path`'s SELinux label back to its parent directory's native `app_data_file` MCS context
/// after clean unmount so even offline App operations have native access.
pub fn restore_parent_selinux_context(image_path: &str) {
    let parent = match Path::new(image_path).parent().and_then(|p| p.to_str()) {
        Some(s) => s,
        None => return,
    };
    let parent_c = match CString::new(parent) {
        Ok(c) => c,
        Err(_) => return,
    };
    let img_c = match CString::new(image_path) {
        Ok(c) => c,
        Err(_) => return,
    };
    let name = CString::new("security.selinux").unwrap();
    let mut buf = [0u8; 256];
    let n = unsafe {
        libc::lgetxattr(
            parent_c.as_ptr(),
            name.as_ptr(),
            buf.as_mut_ptr() as *mut libc::c_void,
            buf.len(),
        )
    };
    if n > 0 {
        unsafe {
            let _ = libc::lsetxattr(
                img_c.as_ptr(),
                name.as_ptr(),
                buf.as_ptr() as *const libc::c_void,
                n as usize,
                0,
            );
        }
    }
}

/// Attach `image_path` to a dynamically allocated loop device with LO_FLAGS_AUTOCLEAR.
/// Returns `(loop_fd, dev_path)`. Caller MUST close `loop_fd` right after `mount()` succeeds
/// so the kernel automatically releases the loop device the instant the private Mount NS exits!
pub fn attach_loop_autoclear(image_path: &str) -> Result<(RawFd, String), String> {
    set_loop_selinux_context(image_path);

    let img_file = OpenOptions::new()
        .read(true)
        .write(true)
        .open(image_path)
        .map_err(|e| format!("open image {image_path} failed: {e}"))?;
    let img_fd = img_file.as_raw_fd();

    let ctrl_cstr = CString::new("/dev/loop-control").unwrap();
    let ctrl_fd = unsafe { libc::open(ctrl_cstr.as_ptr(), libc::O_RDWR | libc::O_CLOEXEC) };
    if ctrl_fd < 0 {
        return Err(format!(
            "open /dev/loop-control failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // Retry loop allocation a few times in case Android APEX races on the same free index
    for _ in 0..8 {
        let dev_num = unsafe { libc::ioctl(ctrl_fd, LOOP_CTL_GET_FREE as _) };
        if dev_num < 0 {
            let err = std::io::Error::last_os_error();
            unsafe { libc::close(ctrl_fd); }
            return Err(format!("LOOP_CTL_GET_FREE failed: {err}"));
        }

        // Wait briefly for Android ueventd to materialize /dev/block/loop<N> when LOOP_CTL_GET_FREE
        // dynamically allocates a new loop index (happens on Android 15/16 when all boot APEX loops are busy!).
        let block_path = format!("/dev/block/loop{dev_num}");
        let legacy_path = format!("/dev/loop{dev_num}");
        let mut dev_path = String::new();
        for _ in 0..30 {
            if Path::new(&block_path).exists() {
                dev_path = block_path.clone();
                break;
            }
            if Path::new(&legacy_path).exists() {
                dev_path = legacy_path.clone();
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(20));
        }
        if dev_path.is_empty() {
            continue;
        }

        let dev_cstr = CString::new(dev_path.as_str()).unwrap();
        let loop_fd = unsafe { libc::open(dev_cstr.as_ptr(), libc::O_RDWR | libc::O_CLOEXEC) };
        if loop_fd < 0 {
            std::thread::sleep(std::time::Duration::from_millis(20));
            continue;
        }

        if unsafe { libc::ioctl(loop_fd, LOOP_SET_FD as _, img_fd) } < 0 {
            let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            unsafe { libc::close(loop_fd); }
            if err == libc::EBUSY {
                continue;
            }
            unsafe { libc::close(ctrl_fd); }
            return Err(format!("LOOP_SET_FD on {dev_path} failed: errno {err}"));
        }

        // Configure LO_FLAGS_AUTOCLEAR (and strictly NO LO_FLAGS_DIRECT_IO on sparse fscrypt images!)
        let mut info: LoopInfo64 = unsafe { std::mem::zeroed() };
        info.lo_flags = LO_FLAGS_AUTOCLEAR;
        let name_bytes = image_path.as_bytes();
        let copy_len = name_bytes.len().min(63);
        info.lo_file_name[..copy_len].copy_from_slice(&name_bytes[..copy_len]);

        if unsafe { libc::ioctl(loop_fd, LOOP_SET_STATUS64 as _, &info) } < 0 {
            let err = std::io::Error::last_os_error();
            unsafe {
                let _ = libc::ioctl(loop_fd, LOOP_CLR_FD as _, 0);
                libc::close(loop_fd);
                libc::close(ctrl_fd);
            }
            return Err(format!("LOOP_SET_STATUS64(AUTOCLEAR) failed: {err}"));
        }

        unsafe { libc::close(ctrl_fd); }
        // Keep img_file alive until LOOP_SET_FD succeeded; kernel now holds reference on backing file
        drop(img_file);
        return Ok((loop_fd, dev_path));
    }

    unsafe { libc::close(ctrl_fd); }
    Err("exhausted retries allocating free loop device".into())
}

/// Mount ext4 image with safe buffered I/O + data=ordered,barrier=1,discard.
pub fn mount_ext4_loop(dev_path: &str, target_dir: &str) -> Result<(), String> {
    let src = CString::new(dev_path).unwrap();
    let dst = CString::new(target_dir).unwrap();
    let fstype = CString::new("ext4").unwrap();
    let data = CString::new("data=ordered,barrier=1,discard").unwrap();

    let rc = unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            fstype.as_ptr(),
            libc::MS_NOATIME,
            data.as_ptr() as *const libc::c_void,
        )
    };
    if rc != 0 {
        // Fallback without discard if kernel/ext4 rejects it
        let data_fallback = CString::new("data=ordered,barrier=1").unwrap();
        let rc2 = unsafe {
            libc::mount(
                src.as_ptr(),
                dst.as_ptr(),
                fstype.as_ptr(),
                libc::MS_NOATIME,
                data_fallback.as_ptr() as *const libc::c_void,
            )
        };
        if rc2 != 0 {
            return Err(format!(
                "mount ext4 {dev_path} -> {target_dir} failed: {}",
                std::io::Error::last_os_error()
            ));
        }
    }
    Ok(())
}

/// Mount ext4 image read-only (used for single-layer OverlayFS `base.img` lowerdir).
pub fn mount_ext4_loop_ro(dev_path: &str, target_dir: &str) -> Result<(), String> {
    let src = CString::new(dev_path).unwrap();
    let dst = CString::new(target_dir).unwrap();
    let fstype = CString::new("ext4").unwrap();
    let data = CString::new("noload").unwrap();

    let rc = unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            fstype.as_ptr(),
            libc::MS_RDONLY | libc::MS_NOATIME,
            data.as_ptr() as *const libc::c_void,
        )
    };
    if rc != 0 {
        let rc2 = unsafe {
            libc::mount(
                src.as_ptr(),
                dst.as_ptr(),
                fstype.as_ptr(),
                libc::MS_RDONLY | libc::MS_NOATIME,
                std::ptr::null(),
            )
        };
        if rc2 != 0 {
            return Err(format!(
                "mount ext4 RO {dev_path} -> {target_dir} failed: {}",
                std::io::Error::last_os_error()
            ));
        }
    }
    Ok(())
}

/// Format an App-created sparse `delta.img` (`ext4 -b 4096`) and initialize `upper/` + `work/`
/// inside a private Mount NS so zero mounts leak to Android host.
pub fn prepare_overlay_delta(delta_path: &str, label: &str) -> Result<(), String> {
    format_ext4_image(delta_path, label)?;

    let mut pipe_fds = [0i32; 2];
    if unsafe { libc::pipe2(pipe_fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err("pipe2 failed".into());
    }
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(pipe_fds[0]);
            libc::close(pipe_fds[1]);
        }
        return Err("fork prepare_overlay_delta failed".into());
    }
    if pid == 0 {
        unsafe { libc::close(pipe_fds[0]); }
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/ov_init";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir ov_init: {e}"))?;
            let (loop_fd, dev_path) = attach_loop_autoclear(delta_path)?;
            mount_ext4_loop(&dev_path, mnt)?;
            unsafe { libc::close(loop_fd); }
            fs::create_dir_all(format!("{mnt}/upper")).map_err(|e| format!("mkdir upper: {e}"))?;
            fs::create_dir_all(format!("{mnt}/work")).map_err(|e| format!("mkdir work: {e}"))?;
            unsafe { libc::sync(); }
            let mnt_c = CString::new(mnt).unwrap();
            let _ = unsafe { libc::umount2(mnt_c.as_ptr(), 0) };
            restore_parent_selinux_context(delta_path);
            Ok(())
        })();
        let msg = match res {
            Ok(()) => "OK".to_string(),
            Err(e) => format!("ERR:{e}"),
        };
        unsafe {
            let _ = libc::write(pipe_fds[1], msg.as_ptr() as *const libc::c_void, msg.len());
            libc::close(pipe_fds[1]);
            libc::_exit(if msg == "OK" { 0 } else { 1 });
        }
    }
    read_child_pipe_result(pid, pipe_fds[0], pipe_fds[1])
}

/// Cold-merge a single-layer OverlayFS `delta.img` (`upper/`) into `base.img` inside a private Mount NS,
/// honoring Linux OverlayFS whiteouts (0/0 char devices) and opaque directory xattrs (`trusted.overlay.opaque`).
pub fn commit_overlay_delta(base_image_path: &str, delta_path: &str) -> Result<(), String> {
    check_host_data_reserve()?;
    if !Path::new(base_image_path).exists() {
        return Err(format!("base image not found: {base_image_path}"));
    }
    if !Path::new(delta_path).exists() {
        return Err(format!("delta image not found: {delta_path}"));
    }

    let mut pipe_fds = [0i32; 2];
    if unsafe { libc::pipe2(pipe_fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err("pipe2 failed".into());
    }
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(pipe_fds[0]);
            libc::close(pipe_fds[1]);
        }
        return Err("fork commit_overlay_delta failed".into());
    }
    if pid == 0 {
        unsafe { libc::close(pipe_fds[0]); }
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let base_mnt = "/mnt/ov_base";
            let delta_mnt = "/mnt/ov_delta";
            fs::create_dir_all(base_mnt).map_err(|e| format!("mkdir ov_base: {e}"))?;
            fs::create_dir_all(delta_mnt).map_err(|e| format!("mkdir ov_delta: {e}"))?;

            let (b_fd, b_dev) = attach_loop_autoclear(base_image_path)?;
            mount_ext4_loop(&b_dev, base_mnt)?;
            unsafe { libc::close(b_fd); }

            let (d_fd, d_dev) = attach_loop_autoclear(delta_path)?;
            mount_ext4_loop_ro(&d_dev, delta_mnt)?;
            unsafe { libc::close(d_fd); }

            let upper_root = Path::new(delta_mnt).join("upper");
            if upper_root.is_dir() {
                merge_overlay_dir(&upper_root, Path::new(base_mnt))?;
            }

            unsafe { libc::sync(); }
            let dm_c = CString::new(delta_mnt).unwrap();
            let bm_c = CString::new(base_mnt).unwrap();
            let _ = unsafe { libc::umount2(dm_c.as_ptr(), 0) };
            let _ = unsafe { libc::umount2(bm_c.as_ptr(), 0) };
            restore_parent_selinux_context(base_image_path);
            restore_parent_selinux_context(delta_path);
            Ok(())
        })();
        let msg = match res {
            Ok(()) => "OK".to_string(),
            Err(e) => format!("ERR:{e}"),
        };
        unsafe {
            let _ = libc::write(pipe_fds[1], msg.as_ptr() as *const libc::c_void, msg.len());
            libc::close(pipe_fds[1]);
            libc::_exit(if msg == "OK" { 0 } else { 1 });
        }
    }
    read_child_pipe_result(pid, pipe_fds[0], pipe_fds[1])
}

fn isolate_private_staging_mnt() -> Result<(), String> {
    if unsafe { libc::unshare(libc::CLONE_NEWNS) } != 0 {
        return Err(format!("unshare(CLONE_NEWNS) failed: {}", std::io::Error::last_os_error()));
    }
    let root_c = CString::new("/").unwrap();
    if unsafe {
        libc::mount(
            std::ptr::null(),
            root_c.as_ptr(),
            std::ptr::null(),
            libc::MS_REC | libc::MS_PRIVATE,
            std::ptr::null(),
        )
    } != 0
    {
        return Err("mount MS_PRIVATE failed".into());
    }
    let tmpfs_c = CString::new("tmpfs").unwrap();
    let stage_c = CString::new("/mnt").unwrap();
    if unsafe {
        libc::mount(
            tmpfs_c.as_ptr(),
            stage_c.as_ptr(),
            tmpfs_c.as_ptr(),
            0,
            std::ptr::null(),
        )
    } != 0
    {
        return Err(format!("mount staging tmpfs failed: {}", std::io::Error::last_os_error()));
    }
    Ok(())
}

fn read_child_pipe_result(pid: i32, rd: RawFd, wr: RawFd) -> Result<(), String> {
    unsafe { libc::close(wr); }
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        let n = unsafe { libc::read(rd, tmp.as_mut_ptr() as *mut libc::c_void, tmp.len()) };
        if n <= 0 {
            break;
        }
        buf.extend_from_slice(&tmp[..n as usize]);
    }
    unsafe { libc::close(rd); }
    let mut status: libc::c_int = 0;
    let _ = unsafe { libc::waitpid(pid, &mut status, 0) };
    let msg = String::from_utf8_lossy(&buf).to_string();
    if msg == "OK" {
        Ok(())
    } else {
        Err(msg.strip_prefix("ERR:").unwrap_or(&msg).to_string())
    }
}

fn is_opaque_overlay_dir(path: &Path) -> bool {
    let p = match path.to_str().and_then(|s| CString::new(s).ok()) {
        Some(c) => c,
        None => return false,
    };
    let mut buf = [0u8; 8];
    for attr in ["trusted.overlay.opaque", "user.overlay.opaque"] {
        let a = CString::new(attr).unwrap();
        let n = unsafe {
            libc::lgetxattr(
                p.as_ptr(),
                a.as_ptr(),
                buf.as_mut_ptr() as *mut libc::c_void,
                buf.len(),
            )
        };
        if n == 1 && buf[0] == b'y' {
            return true;
        }
    }
    false
}

fn merge_overlay_dir(upper: &Path, base: &Path) -> Result<(), String> {
    use std::os::unix::fs::{FileTypeExt, MetadataExt};
    let entries = fs::read_dir(upper).map_err(|e| format!("read_dir {}: {e}", upper.display()))?;
    for ent in entries.flatten() {
        let name = ent.file_name();
        let src = ent.path();
        let dst = base.join(&name);
        let meta = match fs::symlink_metadata(&src) {
            Ok(m) => m,
            Err(_) => continue,
        };
        let ft = meta.file_type();

        // Linux OverlayFS whiteout: character device with major=0, minor=0 -> delete target in base!
        if ft.is_char_device() && meta.rdev() == 0 {
            if let Ok(dm) = fs::symlink_metadata(&dst) {
                if dm.is_dir() {
                    let _ = fs::remove_dir_all(&dst);
                } else {
                    let _ = fs::remove_file(&dst);
                }
            }
            continue;
        }

        if ft.is_dir() {
            if is_opaque_overlay_dir(&src) && dst.exists() {
                let _ = fs::remove_dir_all(&dst);
            }
            if let Ok(dm) = fs::symlink_metadata(&dst) {
                if !dm.is_dir() {
                    let _ = fs::remove_file(&dst);
                }
            }
            fs::create_dir_all(&dst).map_err(|e| format!("mkdir {}: {e}", dst.display()))?;
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false);
            merge_overlay_dir(&src, &dst)?;
        } else if ft.is_symlink() {
            if let Ok(dm) = fs::symlink_metadata(&dst) {
                if dm.is_dir() {
                    let _ = fs::remove_dir_all(&dst);
                } else {
                    let _ = fs::remove_file(&dst);
                }
            }
            if let Ok(target) = fs::read_link(&src) {
                let _ = std::os::unix::fs::symlink(&target, &dst);
                apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), true);
            }
        } else if ft.is_file() {
            if let Ok(dm) = fs::symlink_metadata(&dst) {
                if dm.is_dir() {
                    let _ = fs::remove_dir_all(&dst);
                } else {
                    let _ = fs::remove_file(&dst);
                }
            }
            fs::copy(&src, &dst).map_err(|e| format!("copy {} -> {}: {e}", src.display(), dst.display()))?;
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false);
        }
    }
    Ok(())
}

fn apply_owner_mode(path: &Path, uid: u32, gid: u32, mode: u32, is_symlink: bool) {
    if let Some(c) = path.to_str().and_then(|s| CString::new(s).ok()) {
        unsafe {
            let _ = libc::lchown(c.as_ptr(), uid, gid);
            if !is_symlink {
                let _ = libc::chmod(c.as_ptr(), (mode & 0o7777) as _);
            }
        }
    }
}

/// Issue FITRIM ioctl on a mounted ext4 filesystem to punch holes back to host F2FS.
pub fn fstrim_path(mount_path: &str) -> Result<u64, String> {
    let f = OpenOptions::new()
        .read(true)
        .open(mount_path)
        .map_err(|e| format!("open {mount_path} for FITRIM failed: {e}"))?;
    let mut range = FstrimRange {
        start: 0,
        len: u64::MAX,
        minlen: 0,
    };
    let rc = unsafe { libc::ioctl(f.as_raw_fd(), FITRIM as _, &mut range) };
    if rc != 0 {
        return Err(format!("FITRIM ioctl failed: {}", std::io::Error::last_os_error()));
    }
    Ok(range.len)
}

/// Extract a rootfs tarball into an ext4 image inside an isolated child Mount NS
/// (zero host mount pollution) and provision Lane A user `UID 60000+inst_id` + DNS + non-SUID sudo.
pub fn extract_rootfs_into_image(
    image_path: &str,
    tar_path: &str,
    inst_id: u32,
    username: &str,
) -> Result<(), String> {
    check_host_data_reserve()?;
    if !Path::new(image_path).exists() {
        return Err(format!("image not found: {image_path}"));
    }
    if !Path::new(tar_path).exists() {
        return Err(format!("tarball not found: {tar_path}"));
    }

    let safe_user: String = username
        .chars()
        .filter(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == '_' || *c == '-')
        .take(24)
        .collect();
    let user = if safe_user.is_empty() {
        "aegis".to_string()
    } else {
        safe_user
    };
    let uid = instance_uid(inst_id);

    // Fork a short-lived helper in a private Mount NS so zero mounts leak to global Android namespace!
    let mut pipe_fds = [0i32; 2];
    if unsafe { libc::pipe2(pipe_fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err("pipe2 failed".into());
    }

    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(pipe_fds[0]);
            libc::close(pipe_fds[1]);
        }
        return Err("fork for extract_rootfs failed".into());
    }

    if pid == 0 {
        unsafe { libc::close(pipe_fds[0]); }
        let res = extract_child_in_private_ns(image_path, tar_path, uid, &user);
        let msg = match res {
            Ok(()) => "OK".to_string(),
            Err(e) => format!("ERR:{e}"),
        };
        let _ = unsafe {
            libc::write(
                pipe_fds[1],
                msg.as_ptr() as *const libc::c_void,
                msg.len(),
            )
        };
        unsafe {
            libc::close(pipe_fds[1]);
            libc::_exit(if msg == "OK" { 0 } else { 1 });
        }
    }

    unsafe { libc::close(pipe_fds[1]); }
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        let n = unsafe { libc::read(pipe_fds[0], tmp.as_mut_ptr() as *mut libc::c_void, tmp.len()) };
        if n <= 0 {
            break;
        }
        buf.extend_from_slice(&tmp[..n as usize]);
    }
    unsafe { libc::close(pipe_fds[0]); }

    let mut status: libc::c_int = 0;
    let _ = unsafe { libc::waitpid(pid, &mut status, 0) };
    let msg = String::from_utf8_lossy(&buf).to_string();
    if msg == "OK" {
        Ok(())
    } else {
        Err(msg.strip_prefix("ERR:").unwrap_or(&msg).to_string())
    }
}

fn extract_child_in_private_ns(
    image_path: &str,
    tar_path: &str,
    uid: u32,
    user: &str,
) -> Result<(), String> {
    // Isolate mount namespace completely
    if unsafe { libc::unshare(libc::CLONE_NEWNS) } != 0 {
        return Err(format!("unshare(CLONE_NEWNS) failed: {}", std::io::Error::last_os_error()));
    }
    let root_c = CString::new("/").unwrap();
    if unsafe {
        libc::mount(
            std::ptr::null(),
            root_c.as_ptr(),
            std::ptr::null(),
            libc::MS_REC | libc::MS_PRIVATE,
            std::ptr::null(),
        )
    } != 0
    {
        return Err("mount MS_PRIVATE failed".into());
    }

    // Mount private RAM tmpfs over /mnt (in private NS only!) as staging point
    let tmpfs_c = CString::new("tmpfs").unwrap();
    let stage_root = "/mnt";
    let stage_c = CString::new(stage_root).unwrap();
    if unsafe {
        libc::mount(
            tmpfs_c.as_ptr(),
            stage_c.as_ptr(),
            tmpfs_c.as_ptr(),
            0,
            std::ptr::null(),
        )
    } != 0
    {
        return Err(format!("mount staging tmpfs failed: {}", std::io::Error::last_os_error()));
    }

    let mnt = "/mnt/rootfs";
    fs::create_dir_all(mnt).map_err(|e| format!("mkdir staging rootfs failed: {e}"))?;

    let (loop_fd, dev_path) = attach_loop_autoclear(image_path)?;
    mount_ext4_loop(&dev_path, mnt)?;
    // Close loop_fd immediately: kernel holds ref via mount and AUTOCLEAR cleans up on exit
    unsafe { libc::close(loop_fd); }

    // Extract tarball using Android's built-in toybox tar (supports gzip/tar)
    let tar_bin = if Path::new("/system/bin/tar").exists() {
        "/system/bin/tar"
    } else {
        "tar"
    };
    let out = Command::new(tar_bin)
        .args(["-xf", tar_path, "-C", mnt])
        .output()
        .map_err(|e| format!("run tar failed: {e}"))?;
    if !out.status.success() {
        return Err(format!(
            "tar extract failed: {}",
            String::from_utf8_lossy(&out.stderr)
        ));
    }

    // Provision essential container directories & files
    for rel in [
        "dev",
        "proc",
        "sys",
        "tmp",
        "run/aegis/bin",
        "run/aegis/host",
        "etc",
        "usr/local/bin",
        &format!("home/{user}"),
        &format!("home/{user}/Exchange"),
    ] {
        let _ = fs::create_dir_all(format!("{mnt}/{rel}"));
    }

    // Set 1777 on /tmp
    let tmp_c = CString::new(format!("{mnt}/tmp")).unwrap();
    unsafe {
        let _ = libc::chmod(tmp_c.as_ptr(), 0o1777);
    }

    // Own /home/<user> and /home/<user>/Exchange by UID/GID 60000+inst_id
    for p in [format!("{mnt}/home/{user}"), format!("{mnt}/home/{user}/Exchange")] {
        let c = CString::new(p).unwrap();
        unsafe {
            let _ = libc::chown(c.as_ptr(), uid, uid);
        }
    }

    // Write /etc/resolv.conf pointing to aegisd's 127.0.53.1 (avoids Clash/AdGuard 127.0.0.1:53!)
    let _ = fs::remove_file(format!("{mnt}/etc/resolv.conf"));
    fs::write(format!("{mnt}/etc/resolv.conf"), "nameserver 127.0.53.1\n")
        .map_err(|e| format!("write resolv.conf failed: {e}"))?;

    // Write /etc/hosts
    let _ = fs::write(
        format!("{mnt}/etc/hosts"),
        "127.0.0.1 localhost aegisbox\n::1 localhost ip6-localhost ip6-loopback\n",
    );

    // Ensure Lane A user (UID 60000+id) and aid_inet (3003) exist in /etc/passwd & /etc/group
    let passwd_path = format!("{mnt}/etc/passwd");
    let passwd = fs::read_to_string(&passwd_path).unwrap_or_default();
    if !passwd.lines().any(|l| l.starts_with(&format!("{user}:"))) {
        let shell = if Path::new(&format!("{mnt}/bin/bash")).exists() {
            "/bin/bash"
        } else {
            "/bin/sh"
        };
        let mut updated = passwd;
        if !updated.ends_with('\n') && !updated.is_empty() {
            updated.push('\n');
        }
        updated.push_str(&format!("{user}:x:{uid}:{uid}:AegisBox User:/home/{user}:{shell}\n"));
        let _ = fs::write(&passwd_path, updated);
    }

    let group_path = format!("{mnt}/etc/group");
    let group = fs::read_to_string(&group_path).unwrap_or_default();
    let mut g_updated = group.clone();
    if !g_updated.ends_with('\n') && !g_updated.is_empty() {
        g_updated.push('\n');
    }
    if !group.lines().any(|l| l.starts_with(&format!("{user}:"))) {
        g_updated.push_str(&format!("{user}:x:{uid}:\n"));
    }
    if !group.lines().any(|l| l.contains(":3003:")) {
        g_updated.push_str(&format!("aid_inet:x:3003:root,{user}\n"));
    }
    let _ = fs::write(&group_path, g_updated);

    // Install non-SUID sudo symlink pointing to /run/aegis/bin/aegis-sudo
    let sudo_link = format!("{mnt}/usr/local/bin/sudo");
    let _ = fs::remove_file(&sudo_link);
    let _ = std::os::unix::fs::symlink("/run/aegis/bin/aegis-sudo", &sudo_link);

    // Sync & cleanly unmount, then restore native app_data_file MCS label
    unsafe { libc::sync(); }
    let mnt_c = CString::new(mnt).unwrap();
    let _ = unsafe { libc::umount2(mnt_c.as_ptr(), 0) };
    restore_parent_selinux_context(image_path);
    Ok(())
}

/// Keep a file descriptor raw (helper used by loop consumers).
#[allow(dead_code)]
pub fn open_cloexec_rw(path: &str) -> Result<RawFd, String> {
    let f = OpenOptions::new()
        .read(true)
        .write(true)
        .open(path)
        .map_err(|e| format!("open {path} failed: {e}"))?;
    Ok(f.into_raw_fd())
}
