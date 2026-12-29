//! Offline grow-only ext4 expansion via stock `/system/bin/resize2fs`.
//!
//! Security & Consistency Invariants:
//! 1. Strictly Grow-Only (`new_bytes > old_bytes`, 4096-aligned, capped by `safe_max_disk_gb` and category max).
//! 2. Operates directly on the App-owned regular file inode (`O_NOFOLLOW`, `flock(LOCK_EX | LOCK_NB)`):
//!    never loops through `u:r:kernel:s0` kworker, preserving native `app_data_file` MCS with ZERO AVC denials.
//! 3. Pre-resize `e2fsck -p -f` fails closed on corrupt images BEFORE changing file size.
//! 4. NEVER truncates back to `old_bytes` if `resize2fs` fails mid-flight (prevents superblock/EOF mismatch corruption).

use aegis_proto::{compute_safe_max_disk_gb, StorageOpResult};
use std::ffi::CString;
use std::fs::File;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{AsRawFd, FromRawFd};
use std::path::Path;
use std::process::Command;

use crate::probe::statvfs_data;

use super::loop_ext4::{run_e2fsck, wait_loop_detached};
use super::{check_host_data_reserve, file_allocated_and_logical_bytes};

const RESIZE2FS_SYSTEM_BIN: &str = "/system/bin/resize2fs";

/// Dynamically probe whether stock `/system/bin/resize2fs` is installed and executable.
pub fn has_resize2fs() -> bool {
    let Ok(cpath) = CString::new(RESIZE2FS_SYSTEM_BIN) else {
        return false;
    };
    unsafe { libc::access(cpath.as_ptr(), libc::X_OK) == 0 }
}

/// Offline grow-only resize of an unmounted sparse `ext4 -b 4096` image.
/// Caller MUST already hold the appropriate lifecycle lock, verify the image is NOT mounted
/// (`!is_image_in_use` / `!is_volume_in_use`), and pass a canonicalized vault-confined path.
pub fn resize_ext4_image_offline(
    image_path: &str,
    new_size_gb: u32,
    max_cap_gb: u32,
) -> Result<StorageOpResult, String> {
    if !has_resize2fs() {
        return Err("RESIZE2FS_UNAVAILABLE: /system/bin/resize2fs not found on this ROM".into());
    }
    if new_size_gb == 0 || new_size_gb > max_cap_gb {
        return Err(format!(
            "requested size {new_size_gb} GiB exceeds allowed limit ({max_cap_gb} GiB)"
        ));
    }

    check_host_data_reserve()?;
    let (total_bytes, avail_bytes) = statvfs_data();
    let safe_max_gb = compute_safe_max_disk_gb(total_bytes, avail_bytes, max_cap_gb);
    if new_size_gb > safe_max_gb {
        return Err(format!(
            "requested size {new_size_gb} GiB exceeds current host safe capacity ({safe_max_gb} GiB)"
        ));
    }

    if !wait_loop_detached(image_path) {
        return Err(format!(
            "LOOP_STILL_ATTACHED: backing file {image_path} did not detach before resize"
        ));
    }

    let cpath = CString::new(Path::new(image_path).as_os_str().as_bytes())
        .map_err(|_| "invalid NUL byte in image_path".to_string())?;
    let fd = unsafe {
        libc::open(
            cpath.as_ptr(),
            libc::O_RDWR | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if fd < 0 {
        return Err(format!(
            "open {image_path} for resize failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let img_file = unsafe { File::from_raw_fd(fd) };

    let meta = img_file
        .metadata()
        .map_err(|e| format!("fstat {image_path} failed: {e}"))?;
    if !meta.is_file() {
        return Err("resize target is not a regular file".into());
    }
    if unsafe { libc::flock(img_file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return Err("image is currently locked by another active operation".into());
    }

    let old_bytes = meta.len();
    let new_bytes = (new_size_gb as u64)
        .checked_mul(1024 * 1024 * 1024)
        .ok_or_else(|| "new_size_gb overflow".to_string())?;
    if new_bytes <= old_bytes {
        let old_gb = old_bytes / (1024 * 1024 * 1024);
        return Err(format!(
            "grow-only policy: target {new_size_gb} GiB must be strictly larger than current {old_gb} GiB"
        ));
    }
    if (new_bytes % 4096) != 0 {
        return Err("new size must be 4096-byte aligned".into());
    }

    // Fail-closed: verify existing filesystem integrity BEFORE altering file length.
    run_e2fsck(image_path)?;

    // Expand sparse EOF strictly on the existing inode (preserves App UID/GID & app_data_file MCS).
    if unsafe { libc::ftruncate64(img_file.as_raw_fd(), new_bytes as libc::off64_t) } != 0 {
        return Err(format!(
            "ftruncate64 to {new_size_gb} GiB failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let _ = img_file.sync_all();

    // Run stock /system/bin/resize2fs -f (keeps advisory flock held via CLOEXEC FD in parent).
    // SAFETY IRON LAW: if resize2fs fails after touching metadata, NEVER truncate back to old_bytes!
    let output = Command::new(RESIZE2FS_SYSTEM_BIN)
        .args(["-f", image_path])
        .output()
        .map_err(|e| format!("failed to execute {RESIZE2FS_SYSTEM_BIN}: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        let stdout = String::from_utf8_lossy(&output.stdout);
        return Err(format!(
            "resize2fs failed (code={:?}; file length preserved for safety): {} {}",
            output.status.code(),
            stderr.trim(),
            stdout.trim()
        ));
    }

    // Post-resize consistency verification while advisory flock is STILL held on `img_file`.
    run_e2fsck(image_path)?;
    drop(img_file);

    let (allocated_bytes, logical_bytes) = file_allocated_and_logical_bytes(image_path);
    Ok(StorageOpResult {
        logical_bytes,
        allocated_bytes,
        reclaimed_bytes: 0,
    })
}
