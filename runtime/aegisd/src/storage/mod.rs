//! Storage & sparse ext4 `-b 4096` loopback engine.
//! - Enforces host `/data` free-space safety reserve: `max(8 GiB, 10%)` on devices `>= 32 GiB` (`max(1 GiB, 10%)` on small test AVDs).
//! - Uses `LOOP_CTL_GET_FREE` + `LO_FLAGS_AUTOCLEAR` (NEVER `LO_FLAGS_DIRECT_IO` on sparse `fscrypt` images!).
//! - Preserves App-owned inode UID/GID and `app_data_file` MCS SELinux label on `vault/*.img`.

mod loop_ext4;
mod overlay;
mod tar_vfs;
#[cfg(test)]
mod tests;

pub use loop_ext4::{
    attach_loop_autoclear, format_ext4_image, fstrim_fd, fstrim_path, mount_ext4_loop,
    mount_ext4_loop_ro, offline_trim_ext4_image, restore_parent_selinux_context, run_e2fsck,
    SelinuxRestoreGuard,
};
pub(crate) use loop_ext4::{isolate_private_staging_mnt, read_child_pipe_result};
pub use overlay::{commit_overlay_delta, prepare_overlay_delta};
pub(crate) use overlay::{
    apply_owner_mode, apply_timestamps, path_to_cstring, remove_existing_target,
};
pub use tar_vfs::extract_rootfs_into_image;
pub(crate) use tar_vfs::{ensure_real_dir, resolve_confined_dest, write_file_no_symlink};

use aegis_proto::{HOST_DATA_MIN_RESERVE_BYTES, HOST_DATA_MIN_RESERVE_PCT};
use std::os::unix::io::RawFd;

use crate::probe::statvfs_data;

fn evaluate_reserve(total: u64, avail: u64) -> Result<(), String> {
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
