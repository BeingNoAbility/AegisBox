//! Single-layer OverlayFS `delta.img` preparation, cold-merge into `base.img`,
//! xattr/hardlink/FIFO preservation, and shared filesystem metadata helpers.

use std::collections::HashMap;
use std::ffi::CString;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};

use super::loop_ext4::{
    attach_loop_autoclear, format_ext4_image, isolate_private_staging_mnt, mount_ext4_loop,
    mount_ext4_loop_ro, read_child_pipe_result, run_e2fsck, SelinuxRestoreGuard,
};
use super::check_host_data_reserve;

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
        unsafe {
            libc::close(pipe_fds[0]);
        }
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/ov_init";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir ov_init: {e}"))?;
            let (loop_fd, dev_path) = attach_loop_autoclear(delta_path)?;
            mount_ext4_loop(&dev_path, mnt)?;
            unsafe {
                libc::close(loop_fd);
            }
            fs::create_dir_all(format!("{mnt}/upper")).map_err(|e| format!("mkdir upper: {e}"))?;
            fs::create_dir_all(format!("{mnt}/work")).map_err(|e| format!("mkdir work: {e}"))?;
            unsafe {
                libc::sync();
            }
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
        unsafe {
            libc::close(pipe_fds[0]);
        }
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let base_mnt = "/mnt/ov_base";
            let delta_mnt = "/mnt/ov_delta";
            fs::create_dir_all(base_mnt).map_err(|e| format!("mkdir ov_base: {e}"))?;
            fs::create_dir_all(delta_mnt).map_err(|e| format!("mkdir ov_delta: {e}"))?;

            let (b_fd, b_dev) = attach_loop_autoclear(base_image_path)?;
            mount_ext4_loop(&b_dev, base_mnt)?;
            unsafe {
                libc::close(b_fd);
            }

            let (d_fd, d_dev) = attach_loop_autoclear(delta_path)?;
            mount_ext4_loop_ro(&d_dev, delta_mnt)?;
            unsafe {
                libc::close(d_fd);
            }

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

            unsafe {
                libc::sync();
            }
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
    let _guard_base = SelinuxRestoreGuard(base_image_path.to_string());
    let _guard_delta = SelinuxRestoreGuard(delta_path.to_string());
    read_child_pipe_result(pid, pipe_fds[0], pipe_fds[1])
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
        if name_str.starts_with("trusted.overlay.")
            || name_str.starts_with("user.overlay.")
            || name_str == "security.selinux"
        {
            continue;
        }
        let Ok(name_c) = CString::new(name_bytes) else {
            continue;
        };
        let vlen = unsafe { libc::lgetxattr(src_c.as_ptr(), name_c.as_ptr(), std::ptr::null_mut(), 0) };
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
