//! Storage & sparse ext4 -b 4096 loopback engine.
//! - Enforces host /data free-space safety reserve: max(8 GiB, 10%) on devices >= 32 GiB (max(1 GiB, 10%) on small test AVDs).
//! - Uses LOOP_CTL_GET_FREE + LO_FLAGS_AUTOCLEAR (NEVER LO_FLAGS_DIRECT_IO on sparse fscrypt images!).
//! - Preserves App-owned inode UID/GID and app_data_file MCS SELinux label on vault/*.img.

use aegis_proto::{instance_uid, HOST_DATA_MIN_RESERVE_BYTES, HOST_DATA_MIN_RESERVE_PCT};
use std::collections::{HashMap, VecDeque};
use std::ffi::CString;
use std::fs::{self, File, OpenOptions};
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{AsRawFd, IntoRawFd, RawFd};
use std::path::{Component, Path, PathBuf};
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
    let pct_reserve = (total / 100).saturating_mul(HOST_DATA_MIN_RESERVE_PCT);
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

/// Check host /data reserve using an already-open directory FD (safe even after `pivot_root`!).
pub fn check_host_data_reserve_fd(data_fd: RawFd) -> Result<(), String> {
    if data_fd < 0 {
        return Ok(());
    }
    let mut sv: libc::statvfs = unsafe { std::mem::zeroed() };
    if unsafe { libc::fstatvfs(data_fd, &mut sv) } != 0 {
        return Ok(());
    }
    let frsize = if sv.f_frsize > 0 { sv.f_frsize as u64 } else { sv.f_bsize as u64 };
    let total = (sv.f_blocks as u64).saturating_mul(frsize);
    let avail = (sv.f_bavail as u64).saturating_mul(frsize);
    if total == 0 {
        return Ok(());
    }
    let pct_reserve = (total / 100).saturating_mul(HOST_DATA_MIN_RESERVE_PCT);
    let min_fixed = if total >= 32 * 1024 * 1024 * 1024 {
        HOST_DATA_MIN_RESERVE_BYTES
    } else {
        1024 * 1024 * 1024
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

/// Wait deterministically for the Linux kernel's async `delayed_fput` / `LO_FLAGS_AUTOCLEAR`
/// loop teardown to detach `image_path` (disappearing from `/sys/block/loop*/loop/backing_file`)
/// BEFORE restoring `app_data_file` MCS context, preventing any `kworker` `avc: denied { write }`!
/// Matches strictly by exact `(st_dev, st_ino)` or exact canonical path (NEVER by basename alone,
/// avoiding cross-instance false matches on `rootfs.img` -> `M4-A2-P1-5`).
pub fn wait_loop_detached(image_path: &str) {
    // Only `.img` files can be loop-attached; skip logs/locks/directories immediately!
    if !image_path.ends_with(".img") {
        return;
    }
    use std::os::unix::fs::MetadataExt;
    let canon = fs::canonicalize(image_path)
        .map(|p| p.to_string_lossy().into_owned())
        .unwrap_or_else(|_| image_path.to_string());
    let target_dev_ino = fs::symlink_metadata(&canon)
        .ok()
        .map(|m| (m.dev(), m.ino()));

    for _ in 0..60 {
        let mut still_attached = false;
        if let Ok(entries) = fs::read_dir("/sys/block") {
            for ent in entries.flatten() {
                let name = ent.file_name().to_string_lossy().to_string();
                if !name.starts_with("loop") {
                    continue;
                }
                let bf_path = ent.path().join("loop/backing_file");
                if let Ok(bf) = fs::read_to_string(&bf_path) {
                    let trimmed = bf.trim();
                    let path_match = trimmed == canon
                        || trimmed == image_path
                        || trimmed.strip_suffix(" (deleted)") == Some(canon.as_str())
                        || trimmed.strip_suffix(" (deleted)") == Some(image_path);
                    let ino_match = if !path_match {
                        if let Some((tdev, tino)) = target_dev_ino {
                            fs::symlink_metadata(trimmed)
                                .ok()
                                .map(|m| m.dev() == tdev && m.ino() == tino)
                                .unwrap_or(false)
                        } else {
                            false
                        }
                    } else {
                        false
                    };
                    if path_match || ino_match {
                        still_attached = true;
                        break;
                    }
                }
            }
        }
        if !still_attached {
            return;
        }
        std::thread::sleep(std::time::Duration::from_millis(25));
    }
}

/// Restore `image_path`'s SELinux label back to its parent directory's native `app_data_file` MCS context
/// after clean unmount so even offline App operations have native access.
pub fn restore_parent_selinux_context(image_path: &str) {
    // Wait until any async kworker ext4 superblock flush & loop AUTOCLEAR detach has completed!
    wait_loop_detached(image_path);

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

/// RAII guard ensuring an image's SELinux label is ALWAYS restored to its parent's native
/// `app_data_file` MCS context even when an early `?` error path unwinds!
pub struct SelinuxRestoreGuard(pub String);
impl Drop for SelinuxRestoreGuard {
    fn drop(&mut self) {
        restore_parent_selinux_context(&self.0);
    }
}

/// Mount ext4 image read-only (used for single-layer OverlayFS `base.img` lowerdir).
/// Caller MUST run `run_e2fsck()` beforehand so the journal is clean; mounts without `noload`
/// first and falls back to `noload` only if the kernel rejects a plain RO mount.
pub fn mount_ext4_loop_ro(dev_path: &str, target_dir: &str) -> Result<(), String> {
    let src = CString::new(dev_path).unwrap();
    let dst = CString::new(target_dir).unwrap();
    let fstype = CString::new("ext4").unwrap();

    let rc = unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            fstype.as_ptr(),
            libc::MS_RDONLY | libc::MS_NOATIME,
            std::ptr::null(),
        )
    };
    if rc != 0 {
        let data = CString::new("noload").unwrap();
        let rc2 = unsafe {
            libc::mount(
                src.as_ptr(),
                dst.as_ptr(),
                fstype.as_ptr(),
                libc::MS_RDONLY | libc::MS_NOATIME,
                data.as_ptr() as *const libc::c_void,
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
    // Parent owns SelinuxRestoreGuard around waitpid so child OOM/SIGKILL still restores app_data_file MCS!
    let _restore_guard = SelinuxRestoreGuard(delta_path.to_string());
    read_child_pipe_result(pid, pipe_fds[0], pipe_fds[1])
}

fn estimate_upper_bytes(dir: &Path) -> u64 {
    let mut sum = 0u64;
    if let Ok(entries) = fs::read_dir(dir) {
        for ent in entries.flatten() {
            let p = ent.path();
            if let Ok(m) = fs::symlink_metadata(&p) {
                if m.is_dir() {
                    sum = sum.saturating_add(estimate_upper_bytes(&p));
                } else if m.is_file() {
                    sum = sum.saturating_add(m.len());
                }
            }
        }
    }
    sum
}

fn free_bytes_at_mount(mount_path: &str) -> Option<u64> {
    let c = CString::new(mount_path).ok()?;
    let mut sv: libc::statvfs = unsafe { std::mem::zeroed() };
    if unsafe { libc::statvfs(c.as_ptr(), &mut sv) } != 0 {
        return None;
    }
    Some((sv.f_bavail as u64).saturating_mul(sv.f_frsize as u64))
}

/// Cold-merge a single-layer OverlayFS `delta.img` (`upper/`) into `base.img` inside a private Mount NS,
/// replaying ext4 journals first via `e2fsck -p`, honoring OverlayFS whiteouts & opaque dirs,
/// and preserving FIFOs, hardlinks, ownership, permissions, timestamps (utimensat), and xattrs (`security.capability`).
pub fn commit_overlay_delta(base_image_path: &str, delta_path: &str) -> Result<(), String> {
    check_host_data_reserve()?;
    if !Path::new(base_image_path).exists() {
        return Err(format!("base image not found: {base_image_path}"));
    }
    if !Path::new(delta_path).exists() {
        return Err(format!("delta image not found: {delta_path}"));
    }

    // Replay ext4 journals BEFORE mounting delta RO or merging into base!
    run_e2fsck(base_image_path)?;
    run_e2fsck(delta_path)?;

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
            let mut hardlinks: HashMap<(u64, u64), PathBuf> = HashMap::new();
            let merge_res = if upper_root.is_dir() {
                // Pre-check free space on base.img before mutating it so ENOSPC aborts cleanly!
                let need_bytes = estimate_upper_bytes(&upper_root);
                if let Some(avail_bytes) = free_bytes_at_mount(base_mnt) {
                    if need_bytes > avail_bytes {
                        Err(format!(
                            "base.img has insufficient free space for cold merge (need ~{} MiB, avail {} MiB)",
                            need_bytes / (1024 * 1024),
                            avail_bytes / (1024 * 1024)
                        ))
                    } else {
                        merge_overlay_dir(&upper_root, Path::new(base_mnt), &mut hardlinks)
                    }
                } else {
                    merge_overlay_dir(&upper_root, Path::new(base_mnt), &mut hardlinks)
                }
            } else {
                Ok(())
            };

            unsafe { libc::sync(); }
            let dm_c = CString::new(delta_mnt).unwrap();
            let bm_c = CString::new(base_mnt).unwrap();
            let _ = unsafe { libc::umount2(dm_c.as_ptr(), 0) };
            let _ = unsafe { libc::umount2(bm_c.as_ptr(), 0) };
            merge_res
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
    // Parent owns SelinuxRestoreGuards around waitpid so child OOM/SIGKILL still restores MCS contexts!
    let _guard_base = SelinuxRestoreGuard(base_image_path.to_string());
    let _guard_delta = SelinuxRestoreGuard(delta_path.to_string());
    read_child_pipe_result(pid, pipe_fds[0], pipe_fds[1])
}

pub(crate) fn isolate_private_staging_mnt() -> Result<(), String> {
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

pub(crate) fn read_child_pipe_result(pid: i32, rd: RawFd, wr: RawFd) -> Result<(), String> {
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

pub(crate) fn remove_existing_target(dst: &Path) -> Result<(), String> {
    if let Ok(dm) = fs::symlink_metadata(dst) {
        if dm.is_dir() {
            fs::remove_dir_all(dst).map_err(|e| format!("remove_dir_all {}: {e}", dst.display()))?;
        } else {
            fs::remove_file(dst).map_err(|e| format!("remove_file {}: {e}", dst.display()))?;
        }
    }
    Ok(())
}

pub(crate) fn path_to_cstring(path: &Path) -> Result<CString, String> {
    CString::new(path.as_os_str().as_bytes())
        .map_err(|_| format!("invalid NUL in path {}", path.display()))
}

pub(crate) fn apply_timestamps(path: &Path, atime_sec: i64, atime_nsec: i64, mtime_sec: i64, mtime_nsec: i64) {
    if let Ok(c) = path_to_cstring(path) {
        let times = [
            libc::timespec {
                tv_sec: atime_sec as _,
                tv_nsec: atime_nsec as _,
            },
            libc::timespec {
                tv_sec: mtime_sec as _,
                tv_nsec: mtime_nsec as _,
            },
        ];
        unsafe {
            let _ = libc::utimensat(libc::AT_FDCWD, c.as_ptr(), times.as_ptr(), libc::AT_SYMLINK_NOFOLLOW);
        }
    }
}

fn copy_xattrs(src: &Path, dst: &Path) -> Result<(), String> {
    let src_c = path_to_cstring(src)?;
    let dst_c = path_to_cstring(dst)?;

    let list_len = unsafe { libc::llistxattr(src_c.as_ptr(), std::ptr::null_mut(), 0) };
    if list_len <= 0 {
        return Ok(());
    }
    let mut list_buf = vec![0u8; list_len as usize];
    let actual_len = unsafe {
        libc::llistxattr(
            src_c.as_ptr(),
            list_buf.as_mut_ptr() as *mut libc::c_char,
            list_buf.len(),
        )
    };
    if actual_len <= 0 {
        return Ok(());
    }
    for name_bytes in list_buf[..actual_len as usize].split(|&b| b == 0) {
        if name_bytes.is_empty() {
            continue;
        }
        let name_str = String::from_utf8_lossy(name_bytes);
        // Never copy OverlayFS internal markers or host SELinux labels into ext4 base
        if name_str.starts_with("trusted.overlay.")
            || name_str.starts_with("user.overlay.")
            || name_str == "security.selinux"
        {
            continue;
        }
        let Ok(name_c) = CString::new(name_bytes) else {
            continue;
        };
        let vlen = unsafe {
            libc::lgetxattr(src_c.as_ptr(), name_c.as_ptr(), std::ptr::null_mut(), 0)
        };
        if vlen < 0 {
            continue;
        }
        let mut val_buf = vec![0u8; vlen as usize];
        let got = unsafe {
            libc::lgetxattr(
                src_c.as_ptr(),
                name_c.as_ptr(),
                val_buf.as_mut_ptr() as *mut libc::c_void,
                val_buf.len(),
            )
        };
        if got >= 0 {
            let rc = unsafe {
                libc::lsetxattr(
                    dst_c.as_ptr(),
                    name_c.as_ptr(),
                    val_buf.as_ptr() as *const libc::c_void,
                    got as usize,
                    0,
                )
            };
            if rc != 0 {
                let err = std::io::Error::last_os_error();
                if err.raw_os_error() != Some(libc::ENOTSUP) && err.raw_os_error() != Some(libc::EOPNOTSUPP) {
                    return Err(format!("lsetxattr({name_str}) on {} failed: {err}", dst.display()));
                }
            }
        }
    }
    Ok(())
}

fn merge_overlay_dir(
    upper: &Path,
    base: &Path,
    hardlinks: &mut HashMap<(u64, u64), PathBuf>,
) -> Result<(), String> {
    use std::os::unix::fs::{FileTypeExt, MetadataExt};
    let entries = fs::read_dir(upper).map_err(|e| format!("read_dir {}: {e}", upper.display()))?;
    for ent_res in entries {
        let ent = ent_res.map_err(|e| format!("read_dir entry in {}: {e}", upper.display()))?;
        let name = ent.file_name();
        let src = ent.path();
        let dst = base.join(&name);
        let meta = fs::symlink_metadata(&src)
            .map_err(|e| format!("symlink_metadata {}: {e}", src.display()))?;
        let ft = meta.file_type();

        // Linux OverlayFS whiteout: character device with major=0, minor=0 -> delete target in base!
        if ft.is_char_device() && meta.rdev() == 0 {
            remove_existing_target(&dst)?;
            continue;
        }

        if ft.is_dir() {
            if is_opaque_overlay_dir(&src) && fs::symlink_metadata(&dst).is_ok() {
                remove_existing_target(&dst)?;
            } else if let Ok(dm) = fs::symlink_metadata(&dst) {
                if !dm.is_dir() {
                    fs::remove_file(&dst)
                        .map_err(|e| format!("remove non-dir {}: {e}", dst.display()))?;
                }
            }
            fs::create_dir_all(&dst).map_err(|e| format!("mkdir {}: {e}", dst.display()))?;
            // Recurse BEFORE restoring directory timestamps & read-only mode bits!
            merge_overlay_dir(&src, &dst, hardlinks)?;
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false)?;
            copy_xattrs(&src, &dst)?;
            apply_timestamps(&dst, meta.atime(), meta.atime_nsec(), meta.mtime(), meta.mtime_nsec());
        } else if ft.is_symlink() {
            remove_existing_target(&dst)?;
            let target = fs::read_link(&src)
                .map_err(|e| format!("read_link {}: {e}", src.display()))?;
            std::os::unix::fs::symlink(&target, &dst)
                .map_err(|e| format!("symlink {} -> {}: {e}", dst.display(), target.display()))?;
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), true)?;
            apply_timestamps(&dst, meta.atime(), meta.atime_nsec(), meta.mtime(), meta.mtime_nsec());
        } else if ft.is_fifo() {
            remove_existing_target(&dst)?;
            let dst_c = path_to_cstring(&dst)?;
            if unsafe { libc::mkfifo(dst_c.as_ptr(), (meta.mode() & 0o7777) as _) } != 0 {
                return Err(format!(
                    "mkfifo {} failed: {}",
                    dst.display(),
                    std::io::Error::last_os_error()
                ));
            }
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false)?;
            copy_xattrs(&src, &dst)?;
            apply_timestamps(&dst, meta.atime(), meta.atime_nsec(), meta.mtime(), meta.mtime_nsec());
        } else if ft.is_file() {
            remove_existing_target(&dst)?;
            let ino_key = (meta.dev(), meta.ino());
            if meta.nlink() > 1 {
                if let Some(existing_dst) = hardlinks.get(&ino_key) {
                    fs::hard_link(existing_dst, &dst).map_err(|e| {
                        format!(
                            "hard_link {} -> {}: {e}",
                            existing_dst.display(),
                            dst.display()
                        )
                    })?;
                    continue;
                }
            }
            fs::copy(&src, &dst)
                .map_err(|e| format!("copy {} -> {}: {e}", src.display(), dst.display()))?;
            // Preserve owner first (chown clears setuid/setgid & file capabilities), then mode, then xattrs!
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false)?;
            copy_xattrs(&src, &dst)?;
            apply_timestamps(&dst, meta.atime(), meta.atime_nsec(), meta.mtime(), meta.mtime_nsec());
            if meta.nlink() > 1 {
                hardlinks.insert(ino_key, dst);
            }
        }
    }
    Ok(())
}

pub(crate) fn apply_owner_mode(
    path: &Path,
    uid: u32,
    gid: u32,
    mode: u32,
    is_symlink: bool,
) -> Result<(), String> {
    let c = path_to_cstring(path)?;
    unsafe {
        if libc::lchown(c.as_ptr(), uid, gid) != 0 {
            return Err(format!(
                "lchown {} failed: {}",
                path.display(),
                std::io::Error::last_os_error()
            ));
        }
        if !is_symlink && libc::chmod(c.as_ptr(), (mode & 0o7777) as _) != 0 {
            return Err(format!(
                "chmod {} failed: {}",
                path.display(),
                std::io::Error::last_os_error()
            ));
        }
    }
    Ok(())
}

/// Issue FITRIM ioctl directly on an open directory FD belonging to a mounted ext4 filesystem.
pub fn fstrim_fd(fd: RawFd) -> Result<u64, String> {
    let mut range = FstrimRange {
        start: 0,
        len: u64::MAX,
        minlen: 0,
    };
    let rc = unsafe { libc::ioctl(fd, FITRIM as _, &mut range) };
    if rc != 0 {
        return Err(format!("FITRIM ioctl failed: {}", std::io::Error::last_os_error()));
    }
    Ok(range.len)
}

/// Issue FITRIM ioctl on a mounted ext4 filesystem to punch holes back to host F2FS.
pub fn fstrim_path(mount_path: &str) -> Result<u64, String> {
    let f = OpenOptions::new()
        .read(true)
        .open(mount_path)
        .map_err(|e| format!("open {mount_path} for FITRIM failed: {e}"))?;
    fstrim_fd(f.as_raw_fd())
}

/// Offline FITRIM of an unmounted ext4 image inside a private Mount NS (punches free holes back
/// to host F2FS before `.abox` backup export without exposing any mount to Android!).
pub fn offline_trim_ext4_image(image_path: &str) -> Result<u64, String> {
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
        return Err("fork offline_trim_ext4_image failed".into());
    }
    if pid == 0 {
        unsafe { libc::close(pipe_fds[0]); }
        let res = (|| -> Result<u64, String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/trim_mnt";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir trim_mnt: {e}"))?;
            let (loop_fd, dev_path) = attach_loop_autoclear(image_path)?;
            mount_ext4_loop(&dev_path, mnt)?;
            unsafe { libc::close(loop_fd); }
            let trimmed = fstrim_path(mnt).unwrap_or(0);
            unsafe { libc::sync(); }
            let mnt_c = CString::new(mnt).unwrap();
            let _ = unsafe { libc::umount2(mnt_c.as_ptr(), 0) };
            Ok(trimmed)
        })();
        let msg = match res {
            Ok(n) => format!("OK:{n}"),
            Err(e) => format!("ERR:{e}"),
        };
        unsafe {
            let _ = libc::write(pipe_fds[1], msg.as_ptr() as *const libc::c_void, msg.len());
            libc::close(pipe_fds[1]);
            libc::_exit(0);
        }
    }
    // Parent owns SelinuxRestoreGuard around waitpid & loops read() until EOF retrying EINTR!
    let _restore_guard = SelinuxRestoreGuard(image_path.to_string());
    unsafe { libc::close(pipe_fds[1]); }
    let mut out = Vec::new();
    let mut tmp = [0u8; 256];
    loop {
        let n = unsafe { libc::read(pipe_fds[0], tmp.as_mut_ptr() as *mut libc::c_void, tmp.len()) };
        if n > 0 {
            out.extend_from_slice(&tmp[..n as usize]);
        } else if n == 0 {
            break;
        } else if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
            continue;
        } else {
            break;
        }
    }
    unsafe {
        libc::close(pipe_fds[0]);
        let mut st: libc::c_int = 0;
        while libc::waitpid(pid, &mut st, 0) < 0 {
            if std::io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
                break;
            }
        }
    }
    let s = String::from_utf8_lossy(&out);
    if let Some(v) = s.strip_prefix("OK:") {
        Ok(v.parse::<u64>().unwrap_or(0))
    } else {
        Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
    }
}

/// Sanitize a tar archive path against tar-slip (`..`, leading `/`) and optional single Arch-bootstrap prefix.
fn sanitize_tar_rel_path(raw: &Path) -> Result<Option<PathBuf>, String> {
    let mut out = PathBuf::new();
    for comp in raw.components() {
        match comp {
            Component::CurDir | Component::RootDir | Component::Prefix(_) => {}
            Component::ParentDir => {
                return Err(format!("tar-slip rejected: path contains '..': {}", raw.display()));
            }
            Component::Normal(seg) => out.push(seg),
        }
    }
    if out.as_os_str().is_empty() {
        return Ok(None);
    }
    // Strip standard Arch bootstrap wrapper directory (`root.x86_64/` or `root.aarch64/`) if present
    let stripped = if let Some(first) = out.components().next() {
        let s = first.as_os_str().to_string_lossy();
        if s == "root.x86_64" || s == "root.aarch64" {
            out.strip_prefix(&*s).ok().map(|p| p.to_path_buf())
        } else {
            None
        }
    } else {
        None
    };
    let final_rel = stripped.unwrap_or(out);
    if final_rel.as_os_str().is_empty() {
        Ok(None)
    } else {
        Ok(Some(final_rel))
    }
}

/// Resolve a relative entry path safely inside `dest_root` using a bounded multi-hop work queue
/// (`SYMLOOP_MAX = 40`), ensuring multi-hop symlinks (`a -> b -> /outside`) NEVER escape `dest_root`
/// while still supporting legitimate merged-usr symlinks (`/bin -> usr/bin`, `/lib64 -> usr/lib`).
pub(crate) fn resolve_confined_dest(dest_root: &Path, rel: &Path) -> Result<PathBuf, String> {
    const MAX_SYMLINK_DEPTH: usize = 40;
    let mut queue: VecDeque<std::ffi::OsString> = rel
        .components()
        .filter_map(|c| match c {
            Component::Normal(s) => Some(s.to_os_string()),
            _ => None,
        })
        .collect();

    let mut cur = dest_root.to_path_buf();
    let mut hops: usize = 0;

    while let Some(seg) = queue.pop_front() {
        if seg == "." {
            continue;
        }
        if seg == ".." {
            if cur == dest_root {
                return Err("symlink escape rejected: '..' above dest_root".into());
            }
            cur.pop();
            continue;
        }

        let is_last = queue.is_empty();
        cur.push(&seg);
        if !cur.starts_with(dest_root) {
            return Err(format!("tar entry escaped dest_root: {}", cur.display()));
        }

        if !is_last {
            if let Ok(meta) = fs::symlink_metadata(&cur) {
                if meta.file_type().is_symlink() {
                    hops += 1;
                    if hops > MAX_SYMLINK_DEPTH {
                        return Err(format!(
                            "symlink loop/depth > {MAX_SYMLINK_DEPTH} rejected at {}",
                            cur.display()
                        ));
                    }
                    let target = fs::read_link(&cur)
                        .map_err(|e| format!("read_link {}: {e}", cur.display()))?;
                    if target.is_absolute() {
                        cur = dest_root.to_path_buf();
                    } else {
                        cur.pop();
                    }
                    let target_segs: Vec<std::ffi::OsString> = target
                        .components()
                        .filter_map(|c| match c {
                            Component::Normal(s) => Some(s.to_os_string()),
                            Component::ParentDir => Some(std::ffi::OsString::from("..")),
                            Component::CurDir | Component::RootDir | Component::Prefix(_) => None,
                        })
                        .collect();
                    for ts in target_segs.into_iter().rev() {
                        queue.push_front(ts);
                    }
                }
            }
        }
    }

    if !cur.starts_with(dest_root) {
        return Err(format!("tar entry escaped dest_root: {}", cur.display()));
    }
    Ok(cur)
}

/// Extract a streaming `tar::Archive` into `dest_root` (already `pivot_root`'d to `/`!) with defense-in-depth:
/// - Rejects tar-slip (`..`), multi-hop symlink escapes, and hardlinks to symlinks
/// - Skips `Block` & `Char` device nodes (Red Line #1 defense-in-depth)
/// - Enforces max entries, max unpacked bytes, and periodic `fstatvfs(host_data_fd)` `/data` reserve guard
/// - Preserves ownership (`lchown`), permissions (`chmod` strictly on non-symlinks), symlinks, hardlinks, FIFOs, and mtimes!
fn unpack_tar_stream<R: Read>(
    reader: R,
    dest_root: &Path,
    host_data_fd: RawFd,
) -> Result<(), String> {
    let mut archive = tar::Archive::new(reader);
    let mut entry_count: usize = 0;
    const MAX_ENTRIES: usize = 500_000;
    const MAX_TOTAL_BYTES: u64 = 64 * 1024 * 1024 * 1024; // 64 GiB unpacked cap
    const RESERVE_CHECK_STEP: u64 = 64 * 1024 * 1024; // check host /data every 64 MiB
    let mut total_bytes: u64 = 0;
    let mut bytes_since_check: u64 = 0;
    let mut deferred_dir_modes: Vec<(PathBuf, u32, u32, u32, i64)> = Vec::new();
    let mut copy_buf = vec![0u8; 64 * 1024];

    for entry_res in archive.entries().map_err(|e| format!("read tar entries failed: {e}"))? {
        entry_count += 1;
        if entry_count > MAX_ENTRIES {
            return Err(format!("archive exceeds max {MAX_ENTRIES} entries"));
        }
        let mut entry = entry_res.map_err(|e| format!("read tar entry failed: {e}"))?;
        let etype = entry.header().entry_type();
        // Skip GNU metadata / device nodes (never fabricate block/char devices!)
        if matches!(
            etype,
            tar::EntryType::Block
                | tar::EntryType::Char
                | tar::EntryType::GNULongName
                | tar::EntryType::GNULongLink
                | tar::EntryType::XHeader
                | tar::EntryType::XGlobalHeader
        ) {
            continue;
        }

        let raw_path = entry
            .path()
            .map_err(|e| format!("invalid tar entry path: {e}"))?
            .into_owned();
        let Some(rel) = sanitize_tar_rel_path(&raw_path)? else {
            continue;
        };
        let dst = resolve_confined_dest(dest_root, &rel)?;

        let uid = entry.header().uid().unwrap_or(0) as u32;
        let gid = entry.header().gid().unwrap_or(0) as u32;
        let mode = entry.header().mode().unwrap_or(0o644) & 0o7777;
        let mtime = entry.header().mtime().unwrap_or(0) as i64;

        if let Some(parent) = dst.parent() {
            if !parent.exists() {
                fs::create_dir_all(parent)
                    .map_err(|e| format!("mkdir parent {}: {e}", parent.display()))?;
            }
        }

        match etype {
            tar::EntryType::Directory => {
                // If an existing entry at `dst` is NOT a real directory (including a symlink!),
                // remove it so we NEVER follow a symlink into an unexpected target or chmod it!
                if let Ok(m) = fs::symlink_metadata(&dst) {
                    if !m.is_dir() {
                        fs::remove_file(&dst)
                            .map_err(|e| format!("remove non-dir at {}: {e}", dst.display()))?;
                    }
                }
                if fs::symlink_metadata(&dst).is_err() {
                    fs::create_dir_all(&dst)
                        .map_err(|e| format!("mkdir {}: {e}", dst.display()))?;
                }
                // Defer read-only directory mode & mtime until after all children are extracted!
                deferred_dir_modes.push((dst, uid, gid, mode, mtime));
            }
            tar::EntryType::Regular | tar::EntryType::Continuous | tar::EntryType::GNUSparse => {
                remove_existing_target(&dst)?;
                let mut out = File::create(&dst)
                    .map_err(|e| format!("create file {}: {e}", dst.display()))?;
                loop {
                    let n = entry
                        .read(&mut copy_buf)
                        .map_err(|e| format!("read file {}: {e}", dst.display()))?;
                    if n == 0 {
                        break;
                    }
                    use std::io::Write;
                    out.write_all(&copy_buf[..n])
                        .map_err(|e| format!("write file {}: {e}", dst.display()))?;
                    total_bytes = total_bytes.saturating_add(n as u64);
                    bytes_since_check = bytes_since_check.saturating_add(n as u64);
                    if total_bytes > MAX_TOTAL_BYTES {
                        return Err("archive exceeded 64 GiB unpacked safety limit".into());
                    }
                    if bytes_since_check >= RESERVE_CHECK_STEP {
                        check_host_data_reserve_fd(host_data_fd)?;
                        bytes_since_check = 0;
                    }
                }
                drop(out);
                let _ = apply_owner_mode(&dst, uid, gid, mode, false);
                if mtime > 0 {
                    apply_timestamps(&dst, mtime, 0, mtime, 0);
                }
            }
            tar::EntryType::Symlink => {
                let link_target = entry
                    .link_name()
                    .map_err(|e| format!("read symlink target: {e}"))?
                    .ok_or_else(|| format!("missing symlink target for {}", dst.display()))?
                    .into_owned();
                remove_existing_target(&dst)?;
                std::os::unix::fs::symlink(&link_target, &dst)
                    .map_err(|e| format!("symlink {} -> {}: {e}", dst.display(), link_target.display()))?;
                let _ = apply_owner_mode(&dst, uid, gid, mode, true);
                if mtime > 0 {
                    apply_timestamps(&dst, mtime, 0, mtime, 0);
                }
            }
            tar::EntryType::Link => {
                let raw_link = entry
                    .link_name()
                    .map_err(|e| format!("read hardlink target: {e}"))?
                    .ok_or_else(|| format!("missing hardlink target for {}", dst.display()))?
                    .into_owned();
                if let Some(link_rel) = sanitize_tar_rel_path(&raw_link)? {
                    let link_dst = resolve_confined_dest(dest_root, &link_rel)?;
                    remove_existing_target(&dst)?;
                    // Use symlink_metadata (never follow symlinks!) and reject hardlinking to symlinks
                    if let Ok(lm) = fs::symlink_metadata(&link_dst) {
                        if lm.file_type().is_symlink() {
                            return Err(format!(
                                "hardlink to symlink rejected: {} -> {}",
                                dst.display(),
                                link_dst.display()
                            ));
                        }
                        fs::hard_link(&link_dst, &dst).map_err(|e| {
                            format!("hard_link {} -> {}: {e}", link_dst.display(), dst.display())
                        })?;
                    }
                }
            }
            tar::EntryType::Fifo => {
                remove_existing_target(&dst)?;
                let dst_c = path_to_cstring(&dst)?;
                if unsafe { libc::mkfifo(dst_c.as_ptr(), mode as _) } == 0 {
                    let _ = apply_owner_mode(&dst, uid, gid, mode, false);
                }
            }
            _ => {}
        }
    }

    // Apply deferred directory owners, permissions & timestamps deepest-first,
    // verifying each target is STILL a real directory (NEVER a symlink)!
    for (dir, uid, gid, mode, mtime) in deferred_dir_modes.into_iter().rev() {
        if let Ok(m) = fs::symlink_metadata(&dir) {
            if m.is_dir() {
                let _ = apply_owner_mode(&dir, uid, gid, mode, false);
                if mtime > 0 {
                    apply_timestamps(&dir, mtime, 0, mtime, 0);
                }
            }
        }
    }
    Ok(())
}

/// Auto-detect archive compression by magic bytes (`.tar.gz`, `.tar.xz`, `.tar.zst`, plain `.tar`)
/// from an already-open `File` (so it executes cleanly AFTER `pivot_root`!) using hardened pure-Rust decoders.
pub fn extract_archive_hardened_file(
    mut f: File,
    dest_root: &Path,
    host_data_fd: RawFd,
) -> Result<(), String> {
    let mut magic = [0u8; 6];
    let n = f.read(&mut magic).map_err(|e| format!("read archive magic: {e}"))?;
    f.seek(SeekFrom::Start(0))
        .map_err(|e| format!("rewind archive: {e}"))?;
    let buf = BufReader::with_capacity(128 * 1024, f);

    if n >= 2 && magic[0] == 0x1F && magic[1] == 0x8B {
        let gz = flate2::read::GzDecoder::new(buf);
        unpack_tar_stream(gz, dest_root, host_data_fd)
    } else if n >= 6 && magic == [0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00] {
        let xz = lzma_rust2::XzReader::new(buf, true);
        unpack_tar_stream(xz, dest_root, host_data_fd)
    } else if n >= 4 && magic[0..4] == [0x28, 0xB5, 0x2F, 0xFD] {
        let mut zst = zstd::stream::read::Decoder::new(buf)
            .map_err(|e| format!("zstd archive decoder init failed: {e}"))?;
        // Cap decompression window to 32 MiB (2^25) to block zstd window-size OOM bombs
        let _ = zst.window_log_max(25);
        unpack_tar_stream(zst, dest_root, host_data_fd)
    } else {
        unpack_tar_stream(buf, dest_root, host_data_fd)
    }
}

/// Safely ensure a directory inside the `pivot_root`'d rootfs is a real directory (replacing any symlink).
pub(crate) fn ensure_real_dir(path: &Path) -> Result<(), String> {
    if let Ok(m) = fs::symlink_metadata(path) {
        if m.is_dir() {
            return Ok(());
        }
        let _ = fs::remove_file(path);
    }
    fs::create_dir_all(path).map_err(|e| format!("mkdir {}: {e}", path.display()))
}

/// Safely write a regular file inside the `pivot_root`'d rootfs, replacing any symlink at target first.
pub(crate) fn write_file_no_symlink(path: &Path, content: &[u8]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        ensure_real_dir(parent)?;
    }
    if let Ok(m) = fs::symlink_metadata(path) {
        if m.file_type().is_symlink() || !m.is_file() {
            let _ = fs::remove_file(path);
        }
    }
    fs::write(path, content).map_err(|e| format!("write {}: {e}", path.display()))
}

/// Extract a rootfs tarball into an ext4 image inside an isolated child Mount NS
/// (`pivot_root` + detached old root -> host filesystem is 100% unreachable during extraction!)
/// and provision Lane A user `UID 60000+inst_id` + DNS + non-SUID sudo.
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

    // Parent owns SelinuxRestoreGuard around waitpid so child OOM/SIGKILL still restores app_data_file MCS!
    let _restore_guard = SelinuxRestoreGuard(image_path.to_string());
    unsafe { libc::close(pipe_fds[1]); }
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        let n = unsafe { libc::read(pipe_fds[0], tmp.as_mut_ptr() as *mut libc::c_void, tmp.len()) };
        if n > 0 {
            buf.extend_from_slice(&tmp[..n as usize]);
        } else if n == 0 {
            break;
        } else if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
            continue;
        } else {
            break;
        }
    }
    unsafe { libc::close(pipe_fds[0]); }

    let mut status: libc::c_int = 0;
    unsafe {
        while libc::waitpid(pid, &mut status, 0) < 0 {
            if std::io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
                break;
            }
        }
    }
    let msg = String::from_utf8_lossy(&buf).to_string();
    if msg == "OK" {
        Ok(())
    } else if msg.is_empty() && libc::WIFSIGNALED(status) {
        Err(format!(
            "extractor child terminated by signal {} (possible decompression OOM bomb)",
            libc::WTERMSIG(status)
        ))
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
    // Protect aegisd (-500) by marking extractor child OOM-expendable (+500) before decompressing untrusted archives
    let _ = fs::write("/proc/self/oom_score_adj", "500");

    // Open archive & read-only /data statvfs FD BEFORE pivot_root detaches Android host root!
    let tar_file = File::open(tar_path).map_err(|e| format!("open archive {tar_path}: {e}"))?;
    let data_c = CString::new("/data").unwrap();
    let host_data_fd = unsafe {
        libc::open(
            data_c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };

    // Isolate mount namespace completely
    if unsafe { libc::unshare(libc::CLONE_NEWNS) } != 0 {
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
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
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
        return Err("mount MS_PRIVATE failed".into());
    }

    // Mount private RAM tmpfs over /mnt (in private NS only!) as staging point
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
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
        return Err(format!("mount staging tmpfs failed: {}", std::io::Error::last_os_error()));
    }

    let mnt = "/mnt/rootfs";
    fs::create_dir_all(mnt).map_err(|e| format!("mkdir staging rootfs failed: {e}"))?;

    let (loop_fd, dev_path) = attach_loop_autoclear(image_path)?;
    mount_ext4_loop(&dev_path, mnt)?;
    // Close loop_fd immediately: kernel holds ref via mount and AUTOCLEAR cleans up when child NS exits
    unsafe { libc::close(loop_fd); }

    let host_page_size = unsafe { libc::sysconf(libc::_SC_PAGESIZE) }.max(4096) as u64;

    // HARD KERNEL BOUNDARY: pivot_root into ext4 image & detach host root BEFORE unpacking a single byte!
    // Android /data, /system, /data/adb, and /data/media/0 no longer exist in this mount namespace!
    let put_old = format!("{mnt}/.put_old");
    fs::create_dir_all(&put_old).map_err(|e| format!("mkdir extract .put_old: {e}"))?;
    let mnt_c = CString::new(mnt).unwrap();
    let po_c = CString::new(put_old.as_str()).unwrap();
    if unsafe { libc::syscall(libc::SYS_pivot_root, mnt_c.as_ptr(), po_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
        return Err(format!("extract pivot_root failed: {}", std::io::Error::last_os_error()));
    }
    if unsafe { libc::chdir(root_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
        return Err("chdir(/) after extract pivot_root failed".into());
    }
    let old_in_new_c = CString::new("/.put_old").unwrap();
    if unsafe { libc::umount2(old_in_new_c.as_ptr(), libc::MNT_DETACH) } != 0 {
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
        return Err(format!("umount2(/.put_old) failed: {}", std::io::Error::last_os_error()));
    }
    let _ = fs::remove_dir("/.put_old");

    // Extract tarball in-process into "/" using hardened pure-Rust multi-format decoder
    let unpack_res = extract_archive_hardened_file(tar_file, Path::new("/"), host_data_fd);
    if host_data_fd >= 0 {
        unsafe { libc::close(host_data_fd); }
    }
    unpack_res?;

    // Provision essential container directories & files strictly inside pivot_root'd "/"
    for rel in [
        "/dev",
        "/proc",
        "/sys",
        "/tmp",
        "/run/aegis/bin",
        "/run/aegis/host",
        "/etc",
        "/etc/profile.d",
        "/usr/local/bin",
        &format!("/home/{user}"),
        &format!("/home/{user}/Exchange"),
    ] {
        let _ = ensure_real_dir(Path::new(rel));
    }

    // Set 1777 on /tmp (guaranteed real dir after ensure_real_dir)
    let tmp_c = CString::new("/tmp").unwrap();
    unsafe {
        let _ = libc::chmod(tmp_c.as_ptr(), 0o1777);
    }

    // Own /home/<user> and /home/<user>/Exchange by UID/GID 60000+inst_id
    for p in [format!("/home/{user}"), format!("/home/{user}/Exchange")] {
        let c = CString::new(p).unwrap();
        unsafe {
            let _ = libc::lchown(c.as_ptr(), uid, uid);
        }
    }

    // Write /etc/resolv.conf pointing to aegisd's 127.0.53.1 (avoids Clash/AdGuard 127.0.0.1:53!)
    write_file_no_symlink(Path::new("/etc/resolv.conf"), b"nameserver 127.0.53.1\n")?;

    // Write /etc/hosts
    let _ = write_file_no_symlink(
        Path::new("/etc/hosts"),
        b"127.0.0.1 localhost aegisbox\n::1 localhost ip6-localhost ip6-loopback\n",
    );

    // Ensure Lane A user (UID 60000+id) and aid_inet (3003) exist in /etc/passwd, /etc/group, /etc/shadow
    let passwd_path = Path::new("/etc/passwd");
    let passwd = fs::read_to_string(passwd_path).unwrap_or_default();
    if !passwd.lines().any(|l| l.starts_with(&format!("{user}:"))) {
        let shell = if Path::new("/bin/bash").exists() || Path::new("/usr/bin/bash").exists() {
            "/bin/bash"
        } else {
            "/bin/sh"
        };
        let mut updated = passwd;
        if !updated.ends_with('\n') && !updated.is_empty() {
            updated.push('\n');
        }
        updated.push_str(&format!("{user}:x:{uid}:{uid}:AegisBox User:/home/{user}:{shell}\n"));
        let _ = write_file_no_symlink(passwd_path, updated.as_bytes());
    }

    let shadow_path = Path::new("/etc/shadow");
    if fs::symlink_metadata(shadow_path).map(|m| m.is_file()).unwrap_or(false) {
        let shadow = fs::read_to_string(shadow_path).unwrap_or_default();
        if !shadow.lines().any(|l| l.starts_with(&format!("{user}:"))) {
            let mut s_upd = shadow;
            if !s_upd.ends_with('\n') && !s_upd.is_empty() {
                s_upd.push('\n');
            }
            s_upd.push_str(&format!("{user}:*:19900:0:99999:7:::\n"));
            let _ = write_file_no_symlink(shadow_path, s_upd.as_bytes());
        }
    }

    let group_path = Path::new("/etc/group");
    let group = fs::read_to_string(group_path).unwrap_or_default();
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
    let _ = write_file_no_symlink(group_path, g_updated.as_bytes());

    // Multi-distro provisioning: Debian / Ubuntu apt sandbox fix inside Lane B (keeps Release replay check intact!)
    if fs::symlink_metadata("/etc/apt").map(|m| m.is_dir()).unwrap_or(false) {
        let _ = write_file_no_symlink(
            Path::new("/etc/apt/apt.conf.d/99aegisbox"),
            b"APT::Sandbox::User \"root\";\n",
        );
    }

    // Multi-distro provisioning: Arch Linux pacman 7.0+ DisableSandbox (avoids nested alpm Landlock/Seccomp clash)
    let pacman_conf = Path::new("/etc/pacman.conf");
    if fs::symlink_metadata(pacman_conf).map(|m| m.is_file()).unwrap_or(false) {
        if let Ok(conf) = fs::read_to_string(pacman_conf) {
            if !conf.lines().any(|l| l.trim() == "DisableSandbox") {
                let patched = if conf.contains("#DisableSandbox") {
                    conf.replacen("#DisableSandbox", "DisableSandbox", 1)
                } else {
                    conf.replacen("[options]", "[options]\nDisableSandbox", 1)
                };
                let _ = write_file_no_symlink(pacman_conf, patched.as_bytes());
            }
        }
        let locale_gen = Path::new("/etc/locale.gen");
        if fs::symlink_metadata(locale_gen).map(|m| m.is_file()).unwrap_or(false) {
            if let Ok(lg) = fs::read_to_string(locale_gen) {
                if lg.contains("#en_US.UTF-8 UTF-8") {
                    let _ = write_file_no_symlink(
                        locale_gen,
                        lg.replacen("#en_US.UTF-8 UTF-8", "en_US.UTF-8 UTF-8", 1).as_bytes(),
                    );
                }
            }
        }
    }

    // 16KB page-size & OpenCL (Rusticl over Zink) guest profile script
    let profile_16k = format!(
        "# AegisBox host environment profile (page_size={host_page_size})\n\
         export AEGIS_PAGE_SIZE={host_page_size}\n\
         # For OpenCL GPU compute on Adreno Turnip, install distro `mesa-opencl-icd` and run with:\n\
         #   export RUSTICL_ENABLE=zink\n\
         # (Gallium freedreno does not support Android KGSL; Zink routes OpenCL cleanly over Turnip Vulkan.)\n"
    );
    let _ = write_file_no_symlink(Path::new("/etc/profile.d/aegis-host.sh"), profile_16k.as_bytes());

    // Install non-SUID sudo symlink pointing to /run/aegis/bin/aegis-sudo
    let sudo_link = Path::new("/usr/local/bin/sudo");
    let _ = fs::remove_file(sudo_link);
    let _ = std::os::unix::fs::symlink("/run/aegis/bin/aegis-sudo", sudo_link);

    // Sync & synchronously remount RO so ext4 flushes journal and marks superblock clean BEFORE child exits!
    unsafe {
        libc::sync();
        let _ = libc::mount(
            std::ptr::null(),
            root_c.as_ptr(),
            std::ptr::null(),
            libc::MS_REMOUNT | libc::MS_RDONLY,
            std::ptr::null(),
        );
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tar_multi_hop_symlink_and_dir_escape_blocked() {
        let dir = std::env::temp_dir().join(format!("aegis_tar_sec_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let root = dir.join("rootfs");
        let outside = dir.join("outside");
        fs::create_dir_all(&root).unwrap();
        fs::create_dir_all(&outside).unwrap();

        // Build malicious tar: b -> ../../outside, a -> b, a/pwn.sh, plus symlink-then-dir chmod attack
        let mut tar_bytes = Vec::new();
        {
            let mut b = tar::Builder::new(&mut tar_bytes);
            let mut h1 = tar::Header::new_gnu();
            h1.set_entry_type(tar::EntryType::Symlink);
            h1.set_size(0);
            h1.set_mode(0o777);
            b.append_link(&mut h1, "b", "../../outside").unwrap();

            let mut h2 = tar::Header::new_gnu();
            h2.set_entry_type(tar::EntryType::Symlink);
            h2.set_size(0);
            h2.set_mode(0o777);
            b.append_link(&mut h2, "a", "b").unwrap();

            let mut h3 = tar::Header::new_gnu();
            h3.set_entry_type(tar::EntryType::Regular);
            h3.set_size(3);
            h3.set_mode(0o755);
            b.append_data(&mut h3, "a/pwn.sh", &b"pwn"[..]).unwrap();
            b.finish().unwrap();
        }
        // Must reject multi-hop symlink escape AND leave `outside` completely untouched!
        assert!(unpack_tar_stream(tar_bytes.as_slice(), &root, -1).is_err());
        assert!(!outside.join("pwn.sh").exists());

        // Symlink followed by Directory at same path must replace symlink, NEVER chmod outside!
        let mut tar_dir = Vec::new();
        {
            let mut b = tar::Builder::new(&mut tar_dir);
            let mut h1 = tar::Header::new_gnu();
            h1.set_entry_type(tar::EntryType::Symlink);
            h1.set_size(0);
            h1.set_mode(0o777);
            b.append_link(&mut h1, "evil", outside.to_str().unwrap()).unwrap();

            let mut h2 = tar::Header::new_gnu();
            h2.set_entry_type(tar::EntryType::Directory);
            h2.set_size(0);
            h2.set_mode(0o700);
            b.append_data(&mut h2, "evil", &[][..]).unwrap();
            b.finish().unwrap();
        }
        assert!(unpack_tar_stream(tar_dir.as_slice(), &root, -1).is_ok());
        assert!(fs::symlink_metadata(root.join("evil")).unwrap().is_dir());
        assert!(!fs::symlink_metadata(root.join("evil")).unwrap().file_type().is_symlink());

        let _ = fs::remove_dir_all(&dir);
    }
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
