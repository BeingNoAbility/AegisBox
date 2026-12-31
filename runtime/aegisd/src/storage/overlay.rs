//! Single-layer OverlayFS `delta.img` preparation, cold-merge into `base.img`,
//! xattr/hardlink/FIFO preservation, and shared filesystem metadata helpers.

use std::collections::HashMap;
use std::ffi::CString;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};

use crate::sys::{chmod_cstr, lchown_cstr, lgetxattr, lsetxattr, pipe2_cloexec, statvfs, umount2};

use super::loop_ext4::{
    attach_and_mount_ext4_loop, finish_forked_child, format_ext4_image,
    isolate_private_staging_mnt, read_child_pipe_result, run_e2fsck, SelinuxRestoreGuard,
};
use super::check_host_data_reserve;

/// Format an App-created sparse `delta.img` (`ext4 -b 4096`) and initialize `upper/` + `work/`
/// inside a private Mount NS so zero mounts leak to Android host.
pub fn prepare_overlay_delta(delta_path: &str, label: &str) -> Result<(), String> {
    format_ext4_image(delta_path, label)?;

    let (rd, wr) = pipe2_cloexec().map_err(|e| format!("pipe2 failed: {e}"))?;
    // SAFETY: Forks an isolated worker child that creates a private mount namespace, initializes
    // OverlayFS directories on `delta_path`, reports its result over `wr`, and exits via `_exit`.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork prepare_overlay_delta failed".into());
    }
    if pid == 0 {
        drop(rd);
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/ov_init";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir ov_init: {e}"))?;
            attach_and_mount_ext4_loop(delta_path, mnt, false)?;
            fs::create_dir_all(format!("{mnt}/upper")).map_err(|e| format!("mkdir upper: {e}"))?;
            fs::create_dir_all(format!("{mnt}/work")).map_err(|e| format!("mkdir work: {e}"))?;
            // SAFETY: `sync(2)` takes no arguments and flushes dirty ext4 buffers before unmount.
            unsafe { libc::sync() };
            let _ = umount2(c"/mnt/ov_init", 0);
            Ok(())
        })();
        finish_forked_child(wr, res);
    }
    let _restore_guard = SelinuxRestoreGuard(delta_path.to_string());
    read_child_pipe_result(pid, rd, wr, None)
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
    let sv = statvfs(&c).ok()?;
    Some((sv.f_bavail as u64).saturating_mul(sv.f_frsize as u64))
}

/// Cold-merge a single-layer OverlayFS `delta.img` (`upper/`) into `base.img` inside a private Mount NS,
/// replaying ext4 journals first via `e2fsck -p`, honoring whiteouts & opaque dirs,
/// and preserving FIFOs, hardlinks, ownership, permissions, timestamps, and xattrs.
pub fn commit_overlay_delta(base_image_path: &str, delta_path: &str) -> Result<(), String> {
    check_host_data_reserve()?;
    if !Path::new(base_image_path).exists() {
        return Err(format!("base image not found: {base_image_path}"));
    }
    if !Path::new(delta_path).exists() {
        return Err(format!("delta image not found: {delta_path}"));
    }

    run_e2fsck(base_image_path)?;
    run_e2fsck(delta_path)?;

    let (rd, wr) = pipe2_cloexec().map_err(|e| format!("pipe2 failed: {e}"))?;
    // SAFETY: Forks an isolated worker child that creates a private mount namespace, cold-merges
    // `delta_path` into `base_image_path`, reports its result over `wr`, and exits via `_exit`.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork commit_overlay_delta failed".into());
    }
    if pid == 0 {
        drop(rd);
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let base_mnt = "/mnt/ov_base";
            let delta_mnt = "/mnt/ov_delta";
            fs::create_dir_all(base_mnt).map_err(|e| format!("mkdir ov_base: {e}"))?;
            fs::create_dir_all(delta_mnt).map_err(|e| format!("mkdir ov_delta: {e}"))?;

            attach_and_mount_ext4_loop(base_image_path, base_mnt, false)?;
            attach_and_mount_ext4_loop(delta_path, delta_mnt, true)?;

            let upper_root = Path::new(delta_mnt).join("upper");
            let mut hardlinks: HashMap<(u64, u64), PathBuf> = HashMap::new();
            let merge_res = if upper_root.is_dir() {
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

            // SAFETY: `sync(2)` takes no arguments and flushes merged ext4 writes before unmount.
            unsafe { libc::sync() };
            let _ = umount2(c"/mnt/ov_delta", 0);
            let _ = umount2(c"/mnt/ov_base", 0);
            merge_res
        })();
        finish_forked_child(wr, res);
    }
    let _guard_base = SelinuxRestoreGuard(base_image_path.to_string());
    let _guard_delta = SelinuxRestoreGuard(delta_path.to_string());
    read_child_pipe_result(pid, rd, wr, None)
}

fn is_opaque_overlay_dir(path: &Path) -> bool {
    let Some(p) = path.to_str().and_then(|s| CString::new(s).ok()) else {
        return false;
    };
    for attr in [c"trusted.overlay.opaque", c"user.overlay.opaque"] {
        if lgetxattr(&p, attr).is_ok_and(|val| val.as_slice() == b"y") {
            return true;
        }
    }
    false
}

pub(crate) fn remove_existing_target(dst: &Path) -> Result<(), String> {
    if let Ok(dm) = fs::symlink_metadata(dst) {
        if dm.is_dir() {
            fs::remove_dir_all(dst)
                .map_err(|e| format!("remove_dir_all {}: {e}", dst.display()))?;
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

pub(crate) fn apply_timestamps(
    path: &Path,
    atime_sec: i64,
    atime_nsec: i64,
    mtime_sec: i64,
    mtime_nsec: i64,
) {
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
        // SAFETY: `c` is a valid NUL-terminated C path string and `times` is a live 2-element
        // `libc::timespec` array (`[atime, mtime]`) for `utimensat(2)`.
        unsafe {
            let _ = libc::utimensat(
                libc::AT_FDCWD,
                c.as_ptr(),
                times.as_ptr(),
                libc::AT_SYMLINK_NOFOLLOW,
            );
        }
    }
}

pub(crate) fn apply_owner_mode(
    path: &Path,
    uid: u32,
    gid: u32,
    mode: u32,
    is_symlink: bool,
) -> Result<(), String> {
    let c = path_to_cstring(path)?;
    lchown_cstr(&c, uid, gid).map_err(|e| format!("lchown {} failed: {e}", path.display()))?;
    if !is_symlink {
        chmod_cstr(&c, (mode & 0o7777) as _)
            .map_err(|e| format!("chmod {} failed: {e}", path.display()))?;
    }
    Ok(())
}

fn copy_xattrs(src: &Path, dst: &Path) -> Result<(), String> {
    let src_c = path_to_cstring(src)?;
    let dst_c = path_to_cstring(dst)?;

    // SAFETY: Passing NULL list buffer with length 0 queries the required xattr list byte size;
    // `src_c` is a valid NUL-terminated C string.
    let list_len = unsafe { libc::llistxattr(src_c.as_ptr(), std::ptr::null_mut(), 0) };
    if list_len <= 0 {
        return Ok(());
    }
    let mut list_buf = vec![0u8; list_len as usize];
    // SAFETY: `src_c` is a valid NUL-terminated C string and `list_buf` provides `list_buf.len()`
    // writable bytes for `llistxattr(2)`.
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
        if name_str.starts_with("trusted.overlay.")
            || name_str.starts_with("user.overlay.")
            || name_str == "security.selinux"
        {
            continue;
        }
        let Ok(name_c) = CString::new(name_bytes) else {
            continue;
        };
        let Ok(val_buf) = lgetxattr(&src_c, &name_c) else {
            continue;
        };
        if let Err(err) = lsetxattr(&dst_c, &name_c, &val_buf) {
            if err.raw_os_error() != Some(libc::ENOTSUP)
                && err.raw_os_error() != Some(libc::EOPNOTSUPP)
            {
                return Err(format!(
                    "lsetxattr({name_str}) on {} failed: {err}",
                    dst.display()
                ));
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
            merge_overlay_dir(&src, &dst, hardlinks)?;
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false)?;
            copy_xattrs(&src, &dst)?;
            apply_timestamps(
                &dst,
                meta.atime(),
                meta.atime_nsec(),
                meta.mtime(),
                meta.mtime_nsec(),
            );
        } else if ft.is_symlink() {
            remove_existing_target(&dst)?;
            let target =
                fs::read_link(&src).map_err(|e| format!("read_link {}: {e}", src.display()))?;
            std::os::unix::fs::symlink(&target, &dst).map_err(|e| {
                format!("symlink {} -> {}: {e}", dst.display(), target.display())
            })?;
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), true)?;
            apply_timestamps(
                &dst,
                meta.atime(),
                meta.atime_nsec(),
                meta.mtime(),
                meta.mtime_nsec(),
            );
        } else if ft.is_fifo() {
            remove_existing_target(&dst)?;
            let dst_c = path_to_cstring(&dst)?;
            // SAFETY: `dst_c` is a valid NUL-terminated C path string and mode is masked to 0o7777.
            if unsafe { libc::mkfifo(dst_c.as_ptr(), (meta.mode() & 0o7777) as _) } != 0 {
                return Err(format!(
                    "mkfifo {} failed: {}",
                    dst.display(),
                    std::io::Error::last_os_error()
                ));
            }
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false)?;
            copy_xattrs(&src, &dst)?;
            apply_timestamps(
                &dst,
                meta.atime(),
                meta.atime_nsec(),
                meta.mtime(),
                meta.mtime_nsec(),
            );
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
            apply_owner_mode(&dst, meta.uid(), meta.gid(), meta.mode(), false)?;
            copy_xattrs(&src, &dst)?;
            apply_timestamps(
                &dst,
                meta.atime(),
                meta.atime_nsec(),
                meta.mtime(),
                meta.mtime_nsec(),
            );
            if meta.nlink() > 1 {
                hardlinks.insert(ino_key, dst);
            }
        }
    }
    Ok(())
}
