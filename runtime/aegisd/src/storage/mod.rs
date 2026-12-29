//! Storage & sparse ext4 `-b 4096` loopback engine.
//! - Enforces host `/data` free-space safety reserve: `max(8 GiB, 10%)` on devices `>= 32 GiB` (`max(1 GiB, 10%)` on small test AVDs).
//! - Uses `LOOP_CTL_GET_FREE` + `LO_FLAGS_AUTOCLEAR` (NEVER `LO_FLAGS_DIRECT_IO` on sparse `fscrypt` images!).
//! - Preserves App-owned inode UID/GID and `app_data_file` MCS SELinux label on `vault/*.img`.

mod ca_certs;
mod guard;
mod loop_ext4;
mod overlay;
mod resize;
mod tar_vfs;
#[cfg(test)]
mod tests;

pub use guard::spawn_storage_guard;
pub use loop_ext4::{
    attach_loop_autoclear, format_ext4_image_with_opts, fstrim_fd_minlen, fstrim_path_minlen,
    mount_ext4_loop, mount_ext4_loop_ro, offline_trim_ext4_image, offline_trim_ext4_image_minlen,
    restore_parent_selinux_context, run_e2fsck, SelinuxRestoreGuard,
};
pub(crate) use loop_ext4::{isolate_private_staging_mnt, read_child_pipe_result};
pub use overlay::{commit_overlay_delta, prepare_overlay_delta};
pub(crate) use overlay::{
    apply_owner_mode, apply_timestamps, path_to_cstring, remove_existing_target,
};
pub use resize::{has_resize2fs, resize_ext4_image_offline};
pub use tar_vfs::extract_rootfs_into_image;
pub(crate) use tar_vfs::{ensure_real_dir, resolve_confined_dest, write_file_no_symlink};

use aegis_proto::host_data_reserve_bytes;
use std::ffi::CString;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::RawFd;
use std::path::Path;

use crate::probe::statvfs_data;

/// Query real physical allocated bytes (`st_blocks * 512`) and logical size (`st_size`) of a file.
/// Returns `(0, 0)` if the file does not exist or cannot be stat'd.
pub fn file_allocated_and_logical_bytes(path: &str) -> (u64, u64) {
    let Ok(cpath) = CString::new(Path::new(path).as_os_str().as_bytes()) else {
        return (0, 0);
    };
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    if unsafe { libc::lstat(cpath.as_ptr(), &mut st) } != 0 {
        return (0, 0);
    }
    let allocated = (st.st_blocks.max(0) as u64).saturating_mul(512);
    let logical = st.st_size.max(0) as u64;
    (allocated, logical)
}

fn evaluate_reserve(total: u64, avail: u64) -> Result<(), String> {
    if total == 0 {
        return Ok(());
    }
    let required = host_data_reserve_bytes(total);
    if avail < required {
        return Err(format!(
            "host /data low space guard triggered: avail={} MiB < reserve={} MiB",
            avail / (1024 * 1024),
            required / (1024 * 1024)
        ));
    }
    Ok(())
}

/// Ensure host /data keeps at least max(8 GiB, 10%) free on production phones
/// (and max(1 GiB, 10%) on small <= 16 GiB emulator virtual disks).
pub fn check_host_data_reserve() -> Result<(), String> {
    let (total, avail) = statvfs_data();
    evaluate_reserve(total, avail)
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
    let frsize = if sv.f_frsize > 0 {
        sv.f_frsize as u64
    } else {
        sv.f_bsize as u64
    };
    let total = (sv.f_blocks as u64).saturating_mul(frsize);
    let avail = (sv.f_bavail as u64).saturating_mul(frsize);
    evaluate_reserve(total, avail)
}
