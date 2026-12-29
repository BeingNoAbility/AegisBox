//! Named Volume validation, vault path confinement, OCI blob confinement, and `ext4 -b 4096` formatting.

use std::ffi::CString;
use std::fs;
use std::path::{Component, Path, PathBuf};

use crate::storage::{
    attach_loop_autoclear, format_ext4_image_with_opts, isolate_private_staging_mnt,
    mount_ext4_loop, read_child_pipe_result, SelinuxRestoreGuard,
};

/// Validate Named Volume identifier (`^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$`).
pub fn validate_volume_name(name: &str) -> Result<(), String> {
    if name.is_empty() || name.len() > 64 {
        return Err("volume name must be 1..64 characters".into());
    }
    let bytes = name.as_bytes();
    if !bytes[0].is_ascii_alphanumeric() {
        return Err("volume name must start with an ASCII letter or digit".into());
    }
    if !bytes
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
    {
        return Err("volume name contains illegal characters".into());
    }
    if name == "." || name == ".." {
        return Err("invalid volume name".into());
    }
    Ok(())
}

/// Validate a Named Volume image path is a non-symlink regular file strictly inside
/// `<app_data_dir>/files/vault/volumes/`.
pub fn validate_confined_volume_image_path(
    app_data_dir: &str,
    volume_image_path: &str,
) -> Result<PathBuf, String> {
    let volumes_root = PathBuf::from(app_data_dir).join("files/vault/volumes");
    let root_canon = fs::canonicalize(&volumes_root).map_err(|e| {
        format!(
            "vault volumes dir unavailable ({}): {e}",
            volumes_root.display()
        )
    })?;
    let lmeta = fs::symlink_metadata(volume_image_path)
        .map_err(|e| format!("stat volume {volume_image_path}: {e}"))?;
    if lmeta.file_type().is_symlink() {
        return Err("volume_image_path must not be a symlink".into());
    }
    if !lmeta.file_type().is_file() {
        return Err("volume_image_path must be a regular file".into());
    }
    let vol_canon = fs::canonicalize(volume_image_path)
        .map_err(|e| format!("canonicalize volume {volume_image_path}: {e}"))?;
    if !vol_canon.starts_with(&root_canon) {
        return Err(format!(
            "volume_image_path {} escapes vault volumes root {}",
            vol_canon.display(),
            root_canon.display()
        ));
    }
    Ok(vol_canon)
}

/// Validate an OCI layer blob path is a non-symlink regular file strictly inside
/// `<app_data_dir>/files/vault/oci_cache/`.
pub fn validate_confined_oci_blob_path(
    app_data_dir: &str,
    blob_path: &str,
) -> Result<PathBuf, String> {
    let cache_root = PathBuf::from(app_data_dir).join("files/vault/oci_cache");
    let root_canon = fs::canonicalize(&cache_root).map_err(|e| {
        format!(
            "vault oci_cache dir unavailable ({}): {e}",
            cache_root.display()
        )
    })?;
    let lmeta = fs::symlink_metadata(blob_path)
        .map_err(|e| format!("stat OCI blob {blob_path}: {e}"))?;
    if lmeta.file_type().is_symlink() {
        return Err("OCI blob_path must not be a symlink".into());
    }
    if !lmeta.file_type().is_file() {
        return Err("OCI blob_path must be a regular file".into());
    }
    let blob_canon = fs::canonicalize(blob_path)
        .map_err(|e| format!("canonicalize OCI blob {blob_path}: {e}"))?;
    if !blob_canon.starts_with(&root_canon) {
        return Err(format!(
            "OCI blob {} escapes vault oci_cache root {}",
            blob_canon.display(),
            root_canon.display()
        ));
    }
    Ok(blob_canon)
}

/// Validate a container volume target mount path (must be absolute, normalized, no `..`,
/// and must NOT shadow critical container system mount points!).
pub fn validate_volume_target_path(target: &str) -> Result<String, String> {
    if !target.starts_with('/') || target.contains('\0') || target.len() > 256 {
        return Err(format!("invalid volume target path: '{target}'"));
    }
    let mut normalized = PathBuf::new();
    for comp in Path::new(target).components() {
        match comp {
            Component::RootDir => normalized.push("/"),
            Component::CurDir => {}
            Component::ParentDir => {
                return Err(format!("volume target path must not contain '..': '{target}'"));
            }
            Component::Normal(s) => normalized.push(s),
            Component::Prefix(_) => return Err("invalid path prefix".into()),
        }
    }
    let norm_str = normalized.to_string_lossy().into_owned();
    let forbidden_exact = [
        "/", "/proc", "/sys", "/dev", "/run", "/etc", "/bin", "/sbin", "/usr", "/lib", "/lib64",
    ];
    if forbidden_exact.contains(&norm_str.as_str())
        || norm_str.starts_with("/proc/")
        || norm_str.starts_with("/sys/")
        || norm_str.starts_with("/dev/")
        || norm_str.starts_with("/run/aegis")
    {
        return Err(format!(
            "refusing to mount volume over protected system path '{norm_str}'"
        ));
    }
    Ok(norm_str)
}

/// Format an App-preallocated Named Volume (`ext4 -b 4096`) and set root directory mode `0777`
/// inside a private Mount NS so both root and non-root mapped OCI services can write cleanly.
pub fn format_volume_image(volume_image_path: &str, volume_name: &str) -> Result<(), String> {
    validate_volume_name(volume_name)?;
    format_ext4_image_with_opts(volume_image_path, &format!("vol_{volume_name}"), 0)?;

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
        return Err("fork format_volume_image failed".into());
    }
    if pid == 0 {
        unsafe {
            libc::close(pipe_fds[0]);
        }
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/vol_init";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir vol_init: {e}"))?;
            let (loop_fd, dev_path) = attach_loop_autoclear(volume_image_path)?;
            mount_ext4_loop(&dev_path, mnt)?;
            unsafe {
                libc::close(loop_fd);
            }
            let mnt_c = CString::new(mnt).unwrap();
            unsafe {
                let _ = libc::chmod(mnt_c.as_ptr(), 0o777);
                libc::sync();
                let _ = libc::umount2(mnt_c.as_ptr(), 0);
            }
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
    let _restore_guard = SelinuxRestoreGuard(volume_image_path.to_string());
    read_child_pipe_result(pid, pipe_fds[0], pipe_fds[1])
}
