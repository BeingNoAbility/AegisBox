//! Sparse `ext4 -b 4096` formatting, `e2fsck`, `LO_FLAGS_AUTOCLEAR` loop attachment,
//! `media_rw_data_file` <-> `app_data_file` SELinux MCS transitions, and `FITRIM` hole-punching.

use aegis_proto::StorageOpResult;
use std::ffi::CString;
use std::fs::{self, File, OpenOptions};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{AsRawFd, FromRawFd, RawFd};
use std::path::Path;
use std::process::Command;

use super::{check_host_data_reserve, file_allocated_and_logical_bytes};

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

/// Compute capacity-adaptive bytes-per-inode (`mke2fs -i`) so small sparse ext4 images (e.g. 3 GiB)
/// get 4x inode headroom for `apt`/`npm`/`cargo` while keeping unused inode tables sparse holes!
pub(crate) fn inode_ratio_for_size_mb(size_mb: u64) -> u32 {
    if size_mb <= 8192 {
        8192
    } else if size_mb <= 65536 {
        16384
    } else {
        32768
    }
}

/// Format an ALREADY App-created sparse file as `ext4 -b 4096` with capacity-adaptive `-i` without
/// replacing its inode (preserves App UID/GID & `app_data_file` MCS SELinux context).
/// Prefers `-E assume_storage_prezeroed=1` (`e2fsprogs` 1.47+, zero sparse inflation & zero
/// `ext4lazyinit` wakeup) and automatically falls back to `-E lazy_itable_init=1,lazy_journal_init=1`
/// on older Android 13 `e2fsprogs` (paired with `noinit_itable` at mount time).
pub fn format_ext4_image_with_opts(
    image_path: &str,
    label: &str,
    reserved_blocks_pct: u8,
) -> Result<(), String> {
    let meta = fs::metadata(image_path).map_err(|e| {
        format!(
            "image does not exist (must be created by App first): {image_path} ({e})"
        )
    })?;
    check_host_data_reserve()?;

    let size_mb = meta.len().div_ceil(1024 * 1024);
    let inode_ratio_arg = inode_ratio_for_size_mb(size_mb).to_string();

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
    let reserved_arg = reserved_blocks_pct.min(5).to_string();

    let run_mke2fs = |ext_opts: &str| {
        Command::new(mke2fs)
            .args([
                "-t",
                "ext4",
                "-b",
                "4096",
                "-i",
                &inode_ratio_arg,
                "-m",
                &reserved_arg,
                "-F",
                "-L",
                &label_arg,
                "-O",
                "has_journal,metadata_csum,dir_index",
                "-E",
                ext_opts,
                image_path,
            ])
            .output()
            .map_err(|e| format!("failed to run mke2fs: {e}"))
    };

    let output = run_mke2fs("assume_storage_prezeroed=1")?;
    if output.status.success() {
        return Ok(());
    }
    let stderr_first = String::from_utf8_lossy(&output.stderr);
    // Fallback for Android 13 e2fsprogs (< 1.47) lacking `assume_storage_prezeroed`.
    if stderr_first.contains("assume_storage_prezeroed")
        || stderr_first.contains("Bad options")
        || stderr_first.contains("Invalid")
    {
        let fallback = run_mke2fs("lazy_itable_init=1,lazy_journal_init=1")?;
        if fallback.status.success() {
            return Ok(());
        }
        return Err(format!(
            "mke2fs failed (code={:?}): {}",
            fallback.status.code(),
            String::from_utf8_lossy(&fallback.stderr)
        ));
    }
    Err(format!(
        "mke2fs failed (code={:?}): {stderr_first}",
        output.status.code(),
    ))
}

/// Format an App-created Linux rootfs sparse file (`-m 1`, adaptive `-i`, `-b 4096`).
pub fn format_ext4_image(image_path: &str, label: &str) -> Result<(), String> {
    format_ext4_image_with_opts(image_path, label, 1)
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
    match status.code() {
        Some(0) | Some(1) | Some(2) => Ok(()),
        other => Err(format!("e2fsck reported unrecoverable error code {other:?}")),
    }
}

/// Set SELinux context `u:object_r:media_rw_data_file:s0` on `image_path` before loop attach.
/// Allows both `u:r:kernel:s0` loop kworker I/O AND `u:r:installd:s0` traceless uninstall unlink
/// under stock Enforcing `plat_sepolicy.cil` with zero `sepolicy.rule` patches!
fn set_loop_selinux_context(image_path: &str) {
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
/// loop teardown to detach `image_path` BEFORE restoring `app_data_file` MCS context, trimming, or resizing.
/// Returns `true` once fully detached, or `false` if still attached after ~4 seconds.
pub(crate) fn wait_loop_detached(image_path: &str) -> bool {
    if !image_path.ends_with(".img") {
        return true;
    }
    use std::os::unix::fs::MetadataExt;
    let canon = fs::canonicalize(image_path)
        .map(|p| p.to_string_lossy().into_owned())
        .unwrap_or_else(|_| image_path.to_string());
    let target_dev_ino = fs::symlink_metadata(&canon)
        .ok()
        .map(|m| (m.dev(), m.ino()));

    for _ in 0..160 {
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
            return true;
        }
        std::thread::sleep(std::time::Duration::from_millis(25));
    }
    false
}

/// Restore `image_path`'s SELinux label back to its parent directory's native `app_data_file` MCS context.
pub fn restore_parent_selinux_context(image_path: &str) {
    let _ = wait_loop_detached(image_path);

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

/// Attach `image_path` to a dynamically allocated loop device with `LO_FLAGS_AUTOCLEAR`.
/// NEVER enables `LO_FLAGS_DIRECT_IO` on sparse `fscrypt` images!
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

    for _ in 0..8 {
        let dev_num = unsafe { libc::ioctl(ctrl_fd, LOOP_CTL_GET_FREE as _) };
        if dev_num < 0 {
            let err = std::io::Error::last_os_error();
            unsafe {
                libc::close(ctrl_fd);
            }
            return Err(format!("LOOP_CTL_GET_FREE failed: {err}"));
        }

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
            unsafe {
                libc::close(loop_fd);
            }
            if err == libc::EBUSY {
                continue;
            }
            unsafe {
                libc::close(ctrl_fd);
            }
            return Err(format!("LOOP_SET_FD on {dev_path} failed: errno {err}"));
        }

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

        unsafe {
            libc::close(ctrl_fd);
        }
        drop(img_file);
        return Ok((loop_fd, dev_path));
    }

    unsafe {
        libc::close(ctrl_fd);
    }
    Err("exhausted retries allocating free loop device".into())
}

/// Mount ext4 image with safe buffered I/O + `data=ordered,barrier=1,noinit_itable`.
/// - `noinit_itable` stays active on ALL kernels so neither fresh formatting (A13 fallback)
///   nor offline `resize2fs` (which marks new block groups `EXT2_BG_INODE_UNINIT`) wakes
///   `ext4lazyinit` to inflate sparse backing images!
/// - Inline `-o discard` is intentionally omitted to avoid F2FS fragmentation & sync storms
///   during `apt`/`cargo` deletes; space reclamation uses clean stop/Tier-1/manual `FITRIM`.
pub fn mount_ext4_loop(dev_path: &str, target_dir: &str) -> Result<(), String> {
    let src = CString::new(dev_path).unwrap();
    let dst = CString::new(target_dir).unwrap();
    let fstype = CString::new("ext4").unwrap();
    let data = CString::new("data=ordered,barrier=1,noinit_itable").unwrap();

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

/// Mount ext4 image read-only (used for single-layer OverlayFS `base.img` lowerdir or RO volumes).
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

/// Issue `FITRIM` ioctl directly on an open directory FD with configurable `minlen`.
pub fn fstrim_fd_minlen(fd: RawFd, minlen: u64) -> Result<u64, String> {
    let mut range = FstrimRange {
        start: 0,
        len: u64::MAX,
        minlen,
    };
    let rc = unsafe { libc::ioctl(fd, FITRIM as _, &mut range) };
    if rc != 0 {
        return Err(format!("FITRIM ioctl failed: {}", std::io::Error::last_os_error()));
    }
    Ok(range.len)
}

/// Issue `FITRIM` ioctl on a mounted ext4 filesystem with configurable `minlen`.
pub fn fstrim_path_minlen(mount_path: &str, minlen: u64) -> Result<u64, String> {
    let f = OpenOptions::new()
        .read(true)
        .open(mount_path)
        .map_err(|e| format!("open {mount_path} for FITRIM failed: {e}"))?;
    fstrim_fd_minlen(f.as_raw_fd(), minlen)
}

/// Offline `FITRIM` of an unmounted ext4 image inside a private Mount NS, measuring TRUTHFUL
/// physical host storage reclaimed (`before_st_blocks*512 - after_st_blocks*512`) rather than
/// `FITRIM`'s virtual `range.len` (which over-counts already-sparse holes!).
/// Holds an exclusive non-blocking `flock` across the entire loop attach/FITRIM/restore cycle
/// so concurrent OCI restart backoff (`reap-oci`) or `aegis-oci` cannot double-mount the image.
pub fn offline_trim_ext4_image_minlen(
    image_path: &str,
    minlen: u64,
) -> Result<StorageOpResult, String> {
    if !wait_loop_detached(image_path) {
        return Err(format!(
            "LOOP_STILL_ATTACHED: backing file {image_path} did not detach before offline trim"
        ));
    }
    let cpath = CString::new(Path::new(image_path).as_os_str().as_bytes())
        .map_err(|_| "invalid NUL byte in image_path".to_string())?;
    let lock_fd = unsafe {
        libc::open(
            cpath.as_ptr(),
            libc::O_RDWR | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if lock_fd < 0 {
        return Err(format!(
            "open {image_path} for offline trim failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let lock_file = unsafe { File::from_raw_fd(lock_fd) };
    let meta = lock_file
        .metadata()
        .map_err(|e| format!("fstat {image_path} failed: {e}"))?;
    if !meta.is_file() {
        return Err("offline trim target is not a regular file".into());
    }
    if unsafe { libc::flock(lock_file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return Err("VOLUME_BUSY: image is locked by another active operation".into());
    }

    let (alloc_before, _) = file_allocated_and_logical_bytes(image_path);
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
        unsafe {
            libc::close(lock_fd);
            libc::close(pipe_fds[0]);
        }
        let res = (|| -> Result<u64, String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/trim_mnt";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir trim_mnt: {e}"))?;
            let (loop_fd, dev_path) = attach_loop_autoclear(image_path)?;
            mount_ext4_loop(&dev_path, mnt)?;
            unsafe {
                libc::close(loop_fd);
            }
            let trim_res = fstrim_path_minlen(mnt, minlen);
            unsafe {
                libc::sync();
            }
            let mnt_c = CString::new(mnt).unwrap();
            let _ = unsafe { libc::umount2(mnt_c.as_ptr(), 0) };
            trim_res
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
    let trim_ok = {
        let _restore_guard = SelinuxRestoreGuard(image_path.to_string());
        unsafe {
            libc::close(pipe_fds[1]);
        }
        let mut out = Vec::new();
        let mut tmp = [0u8; 256];
        loop {
            let n = unsafe {
                libc::read(
                    pipe_fds[0],
                    tmp.as_mut_ptr() as *mut libc::c_void,
                    tmp.len(),
                )
            };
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
        let s = String::from_utf8_lossy(&out).to_string();
        if s.starts_with("OK:") {
            Ok(())
        } else {
            Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
        }
    };
    drop(lock_file);
    trim_ok?;
    let (alloc_after, logical_after) = file_allocated_and_logical_bytes(image_path);
    Ok(StorageOpResult {
        logical_bytes: logical_after,
        allocated_bytes: alloc_after,
        reclaimed_bytes: alloc_before.saturating_sub(alloc_after),
    })
}

/// Full offline `FITRIM` (`minlen = 0`) returning real physical host bytes reclaimed.
pub fn offline_trim_ext4_image(image_path: &str) -> Result<u64, String> {
    offline_trim_ext4_image_minlen(image_path, 0).map(|r| r.reclaimed_bytes)
}

pub(crate) fn isolate_private_staging_mnt() -> Result<(), String> {
    if unsafe { libc::unshare(libc::CLONE_NEWNS) } != 0 {
        return Err(format!(
            "unshare(CLONE_NEWNS) failed: {}",
            std::io::Error::last_os_error()
        ));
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
        return Err(format!(
            "mount staging tmpfs failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

pub(crate) fn read_child_pipe_result(pid: i32, rd: RawFd, wr: RawFd) -> Result<(), String> {
    unsafe {
        libc::close(wr);
    }
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        let n = unsafe { libc::read(rd, tmp.as_mut_ptr() as *mut libc::c_void, tmp.len()) };
        if n <= 0 {
            break;
        }
        buf.extend_from_slice(&tmp[..n as usize]);
    }
    unsafe {
        libc::close(rd);
    }
    let mut status: libc::c_int = 0;
    let _ = unsafe { libc::waitpid(pid, &mut status, 0) };
    let msg = String::from_utf8_lossy(&buf).to_string();
    if msg == "OK" {
        Ok(())
    } else {
        Err(msg.strip_prefix("ERR:").unwrap_or(&msg).to_string())
    }
}
