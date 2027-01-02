//! Sparse `ext4 -b 4096` formatting, `e2fsck`, `LO_FLAGS_AUTOCLEAR` loop attachment,
//! `media_rw_data_file` <-> `app_data_file` SELinux MCS transitions, and `FITRIM` hole-punching.

use aegis_proto::StorageOpResult;
use std::cell::RefCell;
use std::ffi::CString;
use std::fs::{self, File, OpenOptions};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{AsFd, AsRawFd, IntoRawFd, OwnedFd, RawFd};
use std::path::Path;
use std::process::Command;

use crate::sys::{
    chdir, ioctl_u64, lgetxattr, lsetxattr, mount, open_cloexec, pipe2_cloexec, pivot_root,
    read_fd, to_cstr, umount2, unshare, waitpid_status, write_all_fd,
};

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

impl LoopInfo64 {
    const fn zeroed() -> Self {
        Self {
            lo_device: 0,
            lo_inode: 0,
            lo_rdevice: 0,
            lo_offset: 0,
            lo_sizelimit: 0,
            lo_number: 0,
            lo_encrypt_type: 0,
            lo_encrypt_key_size: 0,
            lo_flags: 0,
            lo_file_name: [0; 64],
            lo_crypt_name: [0; 64],
            lo_encrypt_key: [0; 32],
            lo_init: [0; 2],
        }
    }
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

thread_local! {
    static LAST_LOOP_RELABEL_WARN: RefCell<Option<(String, String)>> = const { RefCell::new(None) };
}

fn store_relabel_warn(dev_path: &str, warn: Option<&str>) {
    LAST_LOOP_RELABEL_WARN.with(|slot| {
        *slot.borrow_mut() = warn.map(|w| (dev_path.to_string(), w.to_string()));
    });
}

fn take_relabel_warn(dev_path: &str) -> Option<String> {
    LAST_LOOP_RELABEL_WARN.with(|slot| {
        let mut guard = slot.borrow_mut();
        match guard.as_ref() {
            Some((d, _)) if d == dev_path => guard.take().map(|(_, w)| w),
            _ => None,
        }
    })
}

/// Set SELinux context `u:object_r:media_rw_data_file:s0` on `image_path` before loop attach.
/// Allows both `u:r:kernel:s0` loop kworker I/O AND `u:r:installd:s0` traceless uninstall unlink
/// under stock Enforcing `plat_sepolicy.cil` with zero `sepolicy.rule` patches!
/// Returns `None` on success or `ENOTSUP`/`EOPNOTSUPP`, or a diagnostic warning string on denial.
fn set_loop_selinux_context(image_path: &str) -> Option<String> {
    let Ok(p) = CString::new(image_path) else {
        return Some("relabel to media_rw_data_file failed (invalid path NUL)".into());
    };
    match lsetxattr(
        &p,
        c"security.selinux",
        b"u:object_r:media_rw_data_file:s0\0",
    ) {
        Ok(()) => None,
        Err(e) => {
            let raw = e.raw_os_error();
            if raw == Some(libc::ENOTSUP) || raw == Some(libc::EOPNOTSUPP) {
                return None;
            }
            let cur_label = lgetxattr(&p, c"security.selinux")
                .ok()
                .map(|bytes| {
                    String::from_utf8_lossy(&bytes)
                        .trim_end_matches('\0')
                        .trim()
                        .to_string()
                })
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "unknown".into());
            Some(format!(
                "relabel to media_rw_data_file failed (current={cur_label}, err={e})"
            ))
        }
    }
}

fn format_mount_ext4_error(
    dev_path: &str,
    target_dir: &str,
    read_only: bool,
    err: &std::io::Error,
    relabel_warn: Option<&str>,
) -> String {
    let base = if read_only {
        format!("mount ext4 RO {dev_path} -> {target_dir} failed: {err}")
    } else {
        format!("mount ext4 {dev_path} -> {target_dir} failed: {err}")
    };
    if matches!(
        err.raw_os_error(),
        Some(libc::EIO | libc::EACCES | libc::EPERM)
    ) {
        if let Some(warn) = relabel_warn {
            return format!("SELINUX_LOOP_RELABEL_DENIED: {warn} ({base})");
        }
    }
    base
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

    let Some(parent) = Path::new(image_path).parent().and_then(|p| p.to_str()) else {
        return;
    };
    let (Ok(parent_c), Ok(img_c)) = (CString::new(parent), CString::new(image_path)) else {
        return;
    };
    if let Ok(val) = lgetxattr(&parent_c, c"security.selinux") {
        if !val.is_empty() {
            let _ = lsetxattr(&img_c, c"security.selinux", &val);
        }
    }
}

/// Attach `image_path` to a dynamically allocated loop device with `LO_FLAGS_AUTOCLEAR`,
/// returning an RAII `OwnedFd` for the loop device plus any SELinux relabel warning.
/// NEVER enables `LO_FLAGS_DIRECT_IO`!
fn attach_loop_autoclear_owned(
    image_path: &str,
) -> Result<(OwnedFd, String, Option<String>), String> {
    let relabel_warn = set_loop_selinux_context(image_path);
    if let Some(ref warn) = relabel_warn {
        eprintln!("[aegisd] warning: {warn} ({image_path})");
    }

    let img_file = OpenOptions::new()
        .read(true)
        .write(true)
        .open(image_path)
        .map_err(|e| format!("open image {image_path} failed: {e}"))?;
    let img_fd = img_file.as_raw_fd();

    let ctrl_fd = open_cloexec(c"/dev/loop-control", libc::O_RDWR, 0)
        .map_err(|e| format!("open /dev/loop-control failed: {e}"))?;

    for _ in 0..8 {
        let dev_num = ioctl_u64(ctrl_fd.as_fd(), LOOP_CTL_GET_FREE as libc::c_int, 0)
            .map_err(|e| format!("LOOP_CTL_GET_FREE failed: {e}"))?;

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

        let dev_cstr = to_cstr(&dev_path, "loop device path")?;
        let Ok(loop_fd) = open_cloexec(&dev_cstr, libc::O_RDWR, 0) else {
            std::thread::sleep(std::time::Duration::from_millis(20));
            continue;
        };

        if let Err(err) = ioctl_u64(
            loop_fd.as_fd(),
            LOOP_SET_FD as libc::c_int,
            img_fd as libc::c_ulong,
        ) {
            if err.raw_os_error() == Some(libc::EBUSY) {
                continue;
            }
            return Err(format!(
                "LOOP_SET_FD on {dev_path} failed: errno {}",
                err.raw_os_error().unwrap_or(0)
            ));
        }

        let mut info = LoopInfo64::zeroed();
        info.lo_flags = LO_FLAGS_AUTOCLEAR;
        let name_bytes = image_path.as_bytes();
        let copy_len = name_bytes.len().min(63);
        info.lo_file_name[..copy_len].copy_from_slice(&name_bytes[..copy_len]);

        // SAFETY: `loop_fd` is an open loop block device FD and `info` is an initialized
        // `#[repr(C)] LoopInfo64` matching Linux's `struct loop_info64` layout for `LOOP_SET_STATUS64`.
        if unsafe { libc::ioctl(loop_fd.as_raw_fd(), LOOP_SET_STATUS64 as _, &info) } < 0 {
            let err = std::io::Error::last_os_error();
            let _ = ioctl_u64(loop_fd.as_fd(), LOOP_CLR_FD as libc::c_int, 0);
            return Err(format!("LOOP_SET_STATUS64(AUTOCLEAR) failed: {err}"));
        }

        drop(ctrl_fd);
        drop(img_file);
        store_relabel_warn(&dev_path, relabel_warn.as_deref());
        return Ok((loop_fd, dev_path, relabel_warn));
    }

    Err("exhausted retries allocating free loop device".into())
}

/// Attach `image_path` to a dynamically allocated loop device with `LO_FLAGS_AUTOCLEAR`.
/// NEVER enables `LO_FLAGS_DIRECT_IO` on sparse `fscrypt` images!
pub fn attach_loop_autoclear(image_path: &str) -> Result<(RawFd, String), String> {
    let (fd, dev_path, _) = attach_loop_autoclear_owned(image_path)?;
    Ok((fd.into_raw_fd(), dev_path))
}

/// Attach `image_path` with `LO_FLAGS_AUTOCLEAR`, mount it at `target_dir` (RW or RO),
/// and immediately close the loop FD so unmount automatically detaches the loop device.
pub(crate) fn attach_and_mount_ext4_loop(
    image_path: &str,
    target_dir: &str,
    read_only: bool,
) -> Result<(), String> {
    let (loop_fd, dev_path, relabel_warn) = attach_loop_autoclear_owned(image_path)?;
    let _ = take_relabel_warn(&dev_path);
    let res = if read_only {
        mount_ext4_loop_ro_with_warn(&dev_path, target_dir, relabel_warn.as_deref())
    } else {
        mount_ext4_loop_with_warn(&dev_path, target_dir, relabel_warn.as_deref())
    };
    drop(loop_fd);
    res
}

fn mount_ext4_loop_with_warn(
    dev_path: &str,
    target_dir: &str,
    relabel_warn: Option<&str>,
) -> Result<(), String> {
    let src = to_cstr(dev_path, "ext4 dev_path")?;
    let dst = to_cstr(target_dir, "ext4 target_dir")?;

    if mount(
        Some(&src),
        &dst,
        Some(c"ext4"),
        libc::MS_NOATIME,
        Some(c"data=ordered,barrier=1,noinit_itable"),
    )
    .is_err()
    {
        mount(
            Some(&src),
            &dst,
            Some(c"ext4"),
            libc::MS_NOATIME,
            Some(c"data=ordered,barrier=1"),
        )
        .map_err(|e| format_mount_ext4_error(dev_path, target_dir, false, &e, relabel_warn))?;
    }
    Ok(())
}

/// Mount ext4 image with safe buffered I/O + `data=ordered,barrier=1,noinit_itable`.
/// - `noinit_itable` stays active on ALL kernels so neither fresh formatting (A13 fallback)
///   nor offline `resize2fs` (which marks new block groups `EXT2_BG_INODE_UNINIT`) wakes
///   `ext4lazyinit` to inflate sparse backing images!
/// - Inline `-o discard` is intentionally omitted to avoid F2FS fragmentation & sync storms
///   during `apt`/`cargo` deletes; space reclamation uses clean stop/Tier-1/manual `FITRIM`.
pub fn mount_ext4_loop(dev_path: &str, target_dir: &str) -> Result<(), String> {
    let relabel_warn = take_relabel_warn(dev_path);
    mount_ext4_loop_with_warn(dev_path, target_dir, relabel_warn.as_deref())
}

/// RAII guard ensuring an image's SELinux label is ALWAYS restored to its parent's native
/// `app_data_file` MCS context even when an early `?` error path unwinds!
pub struct SelinuxRestoreGuard(pub String);
impl Drop for SelinuxRestoreGuard {
    fn drop(&mut self) {
        restore_parent_selinux_context(&self.0);
    }
}

fn mount_ext4_loop_ro_with_warn(
    dev_path: &str,
    target_dir: &str,
    relabel_warn: Option<&str>,
) -> Result<(), String> {
    let src = to_cstr(dev_path, "ext4 dev_path")?;
    let dst = to_cstr(target_dir, "ext4 target_dir")?;

    if mount(
        Some(&src),
        &dst,
        Some(c"ext4"),
        libc::MS_RDONLY | libc::MS_NOATIME,
        None,
    )
    .is_err()
    {
        mount(
            Some(&src),
            &dst,
            Some(c"ext4"),
            libc::MS_RDONLY | libc::MS_NOATIME,
            Some(c"noload"),
        )
        .map_err(|e| format_mount_ext4_error(dev_path, target_dir, true, &e, relabel_warn))?;
    }
    Ok(())
}

/// Mount ext4 image read-only (used for single-layer OverlayFS `base.img` lowerdir or RO volumes).
pub fn mount_ext4_loop_ro(dev_path: &str, target_dir: &str) -> Result<(), String> {
    let relabel_warn = take_relabel_warn(dev_path);
    mount_ext4_loop_ro_with_warn(dev_path, target_dir, relabel_warn.as_deref())
}

/// Issue `FITRIM` ioctl directly on an open directory FD with configurable `minlen`.
pub fn fstrim_fd_minlen(fd: RawFd, minlen: u64) -> Result<u64, String> {
    let mut range = FstrimRange {
        start: 0,
        len: u64::MAX,
        minlen,
    };
    // SAFETY: `fd` is an open filesystem directory FD (invalid FDs yield `EBADF`) and `range`
    // is an initialized `#[repr(C)] FstrimRange` matching Linux's `struct fstrim_range` for `FITRIM`.
    let rc = unsafe { libc::ioctl(fd, FITRIM as _, &mut range) };
    if rc != 0 {
        return Err(format!(
            "FITRIM ioctl failed: {}",
            std::io::Error::last_os_error()
        ));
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
    let lock_fd = open_cloexec(&cpath, libc::O_RDWR | libc::O_NOFOLLOW, 0)
        .map_err(|e| format!("open {image_path} for offline trim failed: {e}"))?;
    let lock_file = File::from(lock_fd);
    let meta = lock_file
        .metadata()
        .map_err(|e| format!("fstat {image_path} failed: {e}"))?;
    if !meta.is_file() {
        return Err("offline trim target is not a regular file".into());
    }
    // SAFETY: `lock_file` holds an open regular-file descriptor for the duration of `flock(2)`.
    if unsafe { libc::flock(lock_file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return Err("VOLUME_BUSY: image is locked by another active operation".into());
    }

    let (alloc_before, _) = file_allocated_and_logical_bytes(image_path);
    let (rd, wr) = pipe2_cloexec().map_err(|e| format!("pipe2 failed: {e}"))?;
    // SAFETY: Forks an isolated worker child that creates a private mount namespace, trims the
    // image, reports its result over `wr`, and exits via `_exit` without unwinding parent state.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork offline_trim_ext4_image failed".into());
    }
    if pid == 0 {
        drop(lock_file);
        drop(rd);
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/trim_mnt";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir trim_mnt: {e}"))?;
            attach_and_mount_ext4_loop(image_path, mnt, false)?;
            let trim_res = fstrim_path_minlen(mnt, minlen);
            // SAFETY: `sync(2)` takes no arguments and flushes dirty ext4 pages before unmount.
            unsafe { libc::sync() };
            let _ = umount2(c"/mnt/trim_mnt", 0);
            trim_res.map(|_| ())
        })();
        finish_forked_child(wr, res);
    }
    let trim_ok = {
        let _restore_guard = SelinuxRestoreGuard(image_path.to_string());
        read_child_pipe_result(pid, rd, wr, None)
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
    unshare(libc::CLONE_NEWNS).map_err(|e| format!("unshare(CLONE_NEWNS) failed: {e}"))?;
    mount(None, c"/", None, libc::MS_REC | libc::MS_PRIVATE, None)
        .map_err(|_| "mount MS_PRIVATE failed".to_string())?;
    mount(Some(c"tmpfs"), c"/mnt", Some(c"tmpfs"), 0, None)
        .map_err(|e| format!("mount staging tmpfs failed: {e}"))?;
    Ok(())
}

/// Hard kernel boundary: `pivot_root` into `mnt_path` and detach host root BEFORE unpacking!
pub(crate) fn pivot_into_staging_root(mnt_path: &str, label: &str) -> Result<(), String> {
    let put_old = format!("{mnt_path}/.put_old");
    fs::create_dir_all(&put_old).map_err(|e| format!("mkdir {label} .put_old: {e}"))?;
    let mnt_c = to_cstr(mnt_path, "staging root")?;
    let po_c = to_cstr(&put_old, "staging put_old")?;
    pivot_root(&mnt_c, &po_c).map_err(|e| format!("{label} pivot_root failed: {e}"))?;
    chdir(c"/").map_err(|_| format!("chdir(/) after {label} pivot_root failed"))?;
    umount2(c"/.put_old", libc::MNT_DETACH).map_err(|e| format!("umount2(/.put_old) failed: {e}"))?;
    let _ = fs::remove_dir("/.put_old");
    Ok(())
}

/// Flush dirty ext4 buffers and remount `/` read-only so the journal/superblock are clean
/// before Mount NS teardown.
pub(crate) fn sync_and_remount_root_ro() {
    // SAFETY: `sync(2)` takes no arguments and flushes dirty filesystem buffers to backing storage.
    unsafe { libc::sync() };
    let _ = mount(None, c"/", None, libc::MS_REMOUNT | libc::MS_RDONLY, None);
}

/// Report a forked storage/OCI child's status over `wr`, close `wr`, and exit via `_exit`.
pub(crate) fn finish_forked_child(wr: OwnedFd, res: Result<(), String>) -> ! {
    let (msg, code) = match res {
        Ok(()) => ("OK".to_string(), 0),
        Err(e) => (format!("ERR:{e}"), 1),
    };
    let _ = write_all_fd(wr.as_fd(), msg.as_bytes());
    drop(wr);
    // SAFETY: Terminates the forked worker child immediately without unwinding or running
    // destructors belonging to parent stack frames.
    unsafe { libc::_exit(code) }
}

pub(crate) fn read_child_pipe_result(
    pid: libc::pid_t,
    rd: OwnedFd,
    wr: OwnedFd,
    oom_signal_label: Option<&str>,
) -> Result<(), String> {
    drop(wr);
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        match read_fd(rd.as_fd(), &mut tmp) {
            Ok(0) => break,
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    drop(rd);
    let mut status: libc::c_int = 0;
    loop {
        match waitpid_status(pid, 0) {
            Ok((_, st)) => {
                status = st;
                break;
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    let msg = String::from_utf8_lossy(&buf).to_string();
    if msg == "OK" || msg.starts_with("OK:") {
        Ok(())
    } else if msg.is_empty() && libc::WIFSIGNALED(status) {
        if let Some(label) = oom_signal_label {
            Err(format!(
                "{label} terminated by signal {} (possible decompression OOM bomb)",
                libc::WTERMSIG(status)
            ))
        } else {
            Err(format!(
                "child terminated by signal {}",
                libc::WTERMSIG(status)
            ))
        }
    } else {
        Err(msg.strip_prefix("ERR:").unwrap_or(&msg).to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mount_ext4_error_enriches_eio_and_eacces_when_relabel_warn_present() {
        let warn = "relabel to media_rw_data_file failed (current=u:object_r:app_data_file:s0:c512,c768, err=Permission denied)";
        for raw_err in [libc::EIO, libc::EACCES, libc::EPERM] {
            let io_err = std::io::Error::from_raw_os_error(raw_err);
            let msg = format_mount_ext4_error("/dev/block/loop0", "/mnt", false, &io_err, Some(warn));
            assert!(
                msg.starts_with("SELINUX_LOOP_RELABEL_DENIED: "),
                "expected SELINUX_LOOP_RELABEL_DENIED prefix for errno {raw_err}, got: {msg}"
            );
            assert!(msg.contains(warn));
        }
        // Unrelated errno or missing relabel warning keeps standard mount error
        let einval = std::io::Error::from_raw_os_error(libc::EINVAL);
        assert!(
            !format_mount_ext4_error("/dev/block/loop0", "/mnt", false, &einval, Some(warn))
                .contains("SELINUX_LOOP_RELABEL_DENIED")
        );
        let eio = std::io::Error::from_raw_os_error(libc::EIO);
        assert!(
            !format_mount_ext4_error("/dev/block/loop0", "/mnt", true, &eio, None)
                .contains("SELINUX_LOOP_RELABEL_DENIED")
        );
    }
}
