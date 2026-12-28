//! Pure-Rust Hardened OCI Layer Applier, Android-Safe UID/GID Rewriter,
//! and Named Volume Formatter/Validator.
//!
//! Security Invariants:
//! 1. Zero host FS exposure during extraction: `pivot_root` + `umount2(old_root, MNT_DETACH)`
//!    executes BEFORE reading a single byte of any OCI layer tarball.
//! 2. Per-layer SHA-256 verification on already-open `O_NOFOLLOW` FDs strictly confined under
//!    `<app_data_dir>/files/vault/oci_cache/`.
//! 3. OCI Image Layer Spec v1.1 whiteouts (`.wh..wh..opq` opaque dirs + `.wh.<name>`).
//! 4. Device node skipping & SUID/SGID stripping (`mode & 0o1777`).
//! 5. Android-safe synthetic high-UserId UID/GID rewrite (`200_008_000..=1_999_908_099`) on disk
//!    and inside `/etc/passwd`, `/etc/group`, and `/etc/aegis-oci-idmap.json`.
//! 6. OOM & disk exhaustion defense (`oom_score_adj = +500`, zstd `2^25` cap, 64 MiB `fstatvfs` reserve check).

mod idmap;
mod layer;
mod volume;
#[cfg(test)]
mod tests;

pub use idmap::resolve_oci_user_in_root;
pub use volume::{
    format_volume_image, validate_confined_oci_blob_path, validate_confined_volume_image_path,
    validate_volume_name, validate_volume_target_path,
};

use aegis_proto::{is_valid_oci_uid_block, OciLayerSpec, OCI_UID_BLOCK_SIZE};
use std::ffi::CString;
use std::fs::{self, File};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::FromRawFd;
use std::path::{Path, PathBuf};

use crate::storage::{
    attach_loop_autoclear, check_host_data_reserve, ensure_real_dir, isolate_private_staging_mnt,
    mount_ext4_loop, write_file_no_symlink, SelinuxRestoreGuard,
};

use idmap::{rewrite_passwd_and_group, OciIdRemapper};
use layer::{apply_single_oci_layer_file, validate_sha256_digest_spec, verify_file_sha256};

const MAX_OCI_LAYERS: usize = 128;

/// Apply an ordered list of verified OCI image layers into an ext4 rootfs image inside an isolated
/// `pivot_root`'d Mount NS child process.
pub fn apply_oci_layers_into_image(
    app_data_dir: &str,
    image_path: &str,
    layers: &[OciLayerSpec],
    oci_uid_base: u32,
) -> Result<(), String> {
    check_host_data_reserve()?;
    if layers.is_empty() || layers.len() > MAX_OCI_LAYERS {
        return Err(format!(
            "OCI layer count must be 1..={MAX_OCI_LAYERS} (got {})",
            layers.len()
        ));
    }
    let oci_uid_max = oci_uid_base.saturating_add(OCI_UID_BLOCK_SIZE - 1);
    if !is_valid_oci_uid_block(oci_uid_base, oci_uid_max) {
        return Err(format!(
            "invalid OCI UID block {oci_uid_base}..={oci_uid_max}"
        ));
    }

    // Pre-validate every layer blob path & digest format strictly BEFORE fork
    let mut validated: Vec<(PathBuf, String)> = Vec::with_capacity(layers.len());
    for layer in layers {
        let hex = validate_sha256_digest_spec(&layer.digest)?.to_string();
        let canon = validate_confined_oci_blob_path(app_data_dir, &layer.blob_path)?;
        validated.push((canon, hex));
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
        return Err("fork apply_oci_layers failed".into());
    }

    if pid == 0 {
        unsafe {
            libc::close(pipe_fds[0]);
        }
        let res = apply_oci_layers_child(image_path, &validated, oci_uid_base, oci_uid_max);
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

    // Parent owns SelinuxRestoreGuard around waitpid so child OOM/SIGKILL still restores MCS context!
    let _restore_guard = SelinuxRestoreGuard(image_path.to_string());
    unsafe {
        libc::close(pipe_fds[1]);
    }
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        let n = unsafe {
            libc::read(
                pipe_fds[0],
                tmp.as_mut_ptr() as *mut libc::c_void,
                tmp.len(),
            )
        };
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
    unsafe {
        libc::close(pipe_fds[0]);
    }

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
            "OCI applier child terminated by signal {} (possible decompression OOM bomb)",
            libc::WTERMSIG(status)
        ))
    } else {
        Err(msg.strip_prefix("ERR:").unwrap_or(&msg).to_string())
    }
}

fn apply_oci_layers_child(
    image_path: &str,
    validated_layers: &[(PathBuf, String)],
    oci_uid_base: u32,
    oci_uid_max: u32,
) -> Result<(), String> {
    // Mark applier child OOM-expendable (+500) to protect aegisd (-500)
    let _ = fs::write("/proc/self/oom_score_adj", "500");

    // 1. Open EVERY layer blob with O_NOFOLLOW + verify SHA-256 BEFORE pivot_root!
    let mut opened_layers: Vec<File> = Vec::with_capacity(validated_layers.len());
    for (canon, expected_hex) in validated_layers {
        let cpath = CString::new(canon.as_os_str().as_bytes())
            .map_err(|_| "NUL in layer path".to_string())?;
        let fd = unsafe {
            libc::open(
                cpath.as_ptr(),
                libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
            )
        };
        if fd < 0 {
            return Err(format!(
                "open OCI layer {} failed: {}",
                canon.display(),
                std::io::Error::last_os_error()
            ));
        }
        let mut f = unsafe { File::from_raw_fd(fd) };
        let meta = f.metadata().map_err(|e| format!("fstat layer: {e}"))?;
        if !meta.is_file() {
            return Err(format!("OCI layer {} is not a regular file", canon.display()));
        }
        verify_file_sha256(&mut f, expected_hex)?;
        opened_layers.push(f);
    }

    let data_c = CString::new("/data").unwrap();
    let host_data_fd = unsafe {
        libc::open(
            data_c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };

    // 2. Private Mount NS + RAM tmpfs staging + ext4 loop mount + HARD pivot_root boundary!
    if let Err(e) = isolate_private_staging_mnt() {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err(e);
    }

    let mnt = "/mnt/oci_rootfs";
    fs::create_dir_all(mnt).map_err(|e| format!("mkdir oci_rootfs: {e}"))?;
    let (loop_fd, dev_path) = attach_loop_autoclear(image_path)?;
    mount_ext4_loop(&dev_path, mnt)?;
    unsafe {
        libc::close(loop_fd);
    }

    let put_old = format!("{mnt}/.put_old");
    fs::create_dir_all(&put_old).map_err(|e| format!("mkdir .put_old: {e}"))?;
    let mnt_c = CString::new(mnt).unwrap();
    let po_c = CString::new(put_old.as_str()).unwrap();
    let root_c = CString::new("/").unwrap();
    if unsafe { libc::syscall(libc::SYS_pivot_root, mnt_c.as_ptr(), po_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err(format!(
            "OCI applier pivot_root failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    if unsafe { libc::chdir(root_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err("chdir(/) after OCI pivot_root failed".into());
    }
    let old_in_new_c = CString::new("/.put_old").unwrap();
    if unsafe { libc::umount2(old_in_new_c.as_ptr(), libc::MNT_DETACH) } != 0 {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err(format!(
            "umount2(/.put_old) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let _ = fs::remove_dir("/.put_old");

    // 3. Apply all layers in order into "/" with shared Android-safe OciIdRemapper
    let mut remapper = OciIdRemapper::new(oci_uid_base, oci_uid_max)?;
    let mut total_entries = 0usize;
    let mut total_bytes = 0u64;
    let mut bytes_since_check = 0u64;

    let apply_res = (|| -> Result<(), String> {
        for layer_file in opened_layers {
            apply_single_oci_layer_file(
                layer_file,
                Path::new("/"),
                host_data_fd,
                &mut remapper,
                &mut total_entries,
                &mut total_bytes,
                &mut bytes_since_check,
            )?;
        }
        Ok(())
    })();
    if host_data_fd >= 0 {
        unsafe {
            libc::close(host_data_fd);
        }
    }
    apply_res?;

    // 4. Rewrite /etc/passwd & /etc/group consistently + persist /etc/aegis-oci-idmap.json
    rewrite_passwd_and_group(Path::new("/"), &mut remapper)?;

    // 5. Provision essential runtime dirs, /tmp 1777, /etc/resolv.conf, /etc/hosts
    for rel in [
        "/dev",
        "/proc",
        "/sys",
        "/tmp",
        "/run/aegis/bin",
        "/run/aegis/host",
        "/etc",
    ] {
        let _ = ensure_real_dir(Path::new(rel));
    }
    let tmp_c = CString::new("/tmp").unwrap();
    unsafe {
        let _ = libc::chmod(tmp_c.as_ptr(), 0o1777);
    }
    write_file_no_symlink(Path::new("/etc/resolv.conf"), b"nameserver 127.0.53.1\n")?;
    if !Path::new("/etc/hosts").exists() {
        let _ = write_file_no_symlink(
            Path::new("/etc/hosts"),
            b"127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n",
        );
    }

    unsafe {
        libc::sync();
        // Synchronously flush ext4 journal & mark superblock clean before Mount NS teardown!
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
