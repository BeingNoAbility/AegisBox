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
use std::os::unix::io::AsRawFd;
use std::path::{Path, PathBuf};

use crate::storage::{
    attach_and_mount_ext4_loop, check_host_data_reserve, ensure_real_dir, finish_forked_child,
    isolate_private_staging_mnt, pivot_into_staging_root, read_child_pipe_result,
    sync_and_remount_root_ro, write_file_no_symlink, SelinuxRestoreGuard,
};
use crate::sys::{chmod_cstr, open_cloexec, pipe2_cloexec};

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

    let (rd, wr) = pipe2_cloexec().map_err(|e| format!("pipe2 failed: {e}"))?;
    // SAFETY: Forks an isolated OCI layer applier child that enters a private mount namespace,
    // `pivot_root`s into the image, applies verified layers, reports status over `wr`, and `_exit`s.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork apply_oci_layers failed".into());
    }

    if pid == 0 {
        drop(rd);
        let res = apply_oci_layers_child(image_path, &validated, oci_uid_base, oci_uid_max);
        finish_forked_child(wr, res);
    }

    // Parent owns SelinuxRestoreGuard around waitpid so child OOM/SIGKILL still restores MCS context!
    let _restore_guard = SelinuxRestoreGuard(image_path.to_string());
    read_child_pipe_result(pid, rd, wr, Some("OCI applier child"))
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
        let fd = open_cloexec(&cpath, libc::O_RDONLY | libc::O_NOFOLLOW, 0)
            .map_err(|e| format!("open OCI layer {} failed: {e}", canon.display()))?;
        let mut f = File::from(fd);
        let meta = f.metadata().map_err(|e| format!("fstat layer: {e}"))?;
        if !meta.is_file() {
            return Err(format!("OCI layer {} is not a regular file", canon.display()));
        }
        verify_file_sha256(&mut f, expected_hex)?;
        opened_layers.push(f);
    }

    let host_data_fd = open_cloexec(c"/data", libc::O_RDONLY | libc::O_DIRECTORY, 0).ok();

    // 2. Private Mount NS + RAM tmpfs staging + ext4 loop mount + HARD pivot_root boundary!
    isolate_private_staging_mnt()?;

    let mnt = "/mnt/oci_rootfs";
    fs::create_dir_all(mnt).map_err(|e| format!("mkdir oci_rootfs: {e}"))?;
    attach_and_mount_ext4_loop(image_path, mnt, false)?;
    pivot_into_staging_root(mnt, "OCI applier")?;

    // 3. Apply all layers in order into "/" with shared Android-safe OciIdRemapper
    let mut remapper = OciIdRemapper::new(oci_uid_base, oci_uid_max)?;
    let mut total_entries = 0usize;
    let mut total_bytes = 0u64;
    let mut bytes_since_check = 0u64;
    let raw_data_fd = host_data_fd.as_ref().map_or(-1, AsRawFd::as_raw_fd);

    let apply_res = (|| -> Result<(), String> {
        for layer_file in opened_layers {
            apply_single_oci_layer_file(
                layer_file,
                Path::new("/"),
                raw_data_fd,
                &mut remapper,
                &mut total_entries,
                &mut total_bytes,
                &mut bytes_since_check,
            )?;
        }
        Ok(())
    })();
    drop(host_data_fd);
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
    let _ = chmod_cstr(c"/tmp", 0o1777);
    write_file_no_symlink(Path::new("/etc/resolv.conf"), b"nameserver 127.0.53.1\n")?;
    if !Path::new("/etc/hosts").exists() {
        let _ = write_file_no_symlink(
            Path::new("/etc/hosts"),
            b"127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n",
        );
    }

    // Synchronously flush ext4 journal & mark superblock clean before Mount NS teardown!
    sync_and_remount_root_ro();
    Ok(())
}
