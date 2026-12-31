//! Per-layer SHA-256 verification and hardened OCI Image Layer Spec v1.1 tar unpacking
//! (whiteouts, opaque dirs, SUID/SGID strip, device node skip, multi-hop symlink confinement).

use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::io::RawFd;
use std::path::{Component, Path, PathBuf};

use crate::storage::{
    apply_owner_mode, apply_timestamps, check_host_data_reserve_fd, path_to_cstring,
    remove_existing_target, resolve_confined_dest,
};

use super::idmap::OciIdRemapper;

const MAX_OCI_ENTRIES_PER_IMAGE: usize = 500_000;
const MAX_OCI_TOTAL_BYTES: u64 = 64 * 1024 * 1024 * 1024; // 64 GiB unpacked cap
const RESERVE_CHECK_STEP: u64 = 64 * 1024 * 1024; // 64 MiB

pub(super) fn validate_sha256_digest_spec(digest: &str) -> Result<&str, String> {
    let hex = digest
        .strip_prefix("sha256:")
        .ok_or_else(|| format!("OCI digest must start with 'sha256:': {digest}"))?;
    if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(format!("invalid sha256 hex digest: {digest}"));
    }
    Ok(hex)
}

pub(super) fn verify_file_sha256(file: &mut File, expected_hex: &str) -> Result<(), String> {
    file.seek(SeekFrom::Start(0))
        .map_err(|e| format!("seek layer blob: {e}"))?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 128 * 1024];
    loop {
        let n = file.read(&mut buf).map_err(|e| format!("read layer blob: {e}"))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let got_hex: String = hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    if !got_hex.eq_ignore_ascii_case(expected_hex) {
        return Err(format!(
            "OCI layer SHA-256 mismatch: expected sha256:{expected_hex}, got sha256:{got_hex}"
        ));
    }
    file.seek(SeekFrom::Start(0))
        .map_err(|e| format!("rewind layer blob: {e}"))?;
    Ok(())
}

pub(super) fn sanitize_oci_rel_path(raw: &Path) -> Result<Option<PathBuf>, String> {
    let mut out = PathBuf::new();
    for comp in raw.components() {
        match comp {
            Component::CurDir | Component::RootDir | Component::Prefix(_) => {}
            Component::ParentDir => {
                return Err(format!(
                    "OCI tar-slip rejected: path contains '..': {}",
                    raw.display()
                ));
            }
            Component::Normal(seg) => out.push(seg),
        }
    }
    if out.as_os_str().is_empty() {
        Ok(None)
    } else {
        Ok(Some(out))
    }
}

/// Apply a single OCI layer `tar::Archive` stream into `dest_root` (already `pivot_root`'d to `/` in
/// production or a temp dir in unit tests), enforcing whiteouts, SUID/SGID strip, device skip,
/// multi-hop symlink confinement, and Android-safe UID/GID rewrite!
pub(crate) fn apply_single_oci_tar_stream<R: Read>(
    reader: R,
    dest_root: &Path,
    host_data_fd: RawFd,
    remapper: &mut OciIdRemapper,
    total_entries: &mut usize,
    total_bytes: &mut u64,
    bytes_since_check: &mut u64,
) -> Result<(), String> {
    let mut archive = tar::Archive::new(reader);
    let mut created_in_layer: HashSet<PathBuf> = HashSet::new();
    let mut deferred_dir_modes: Vec<(PathBuf, u32, u32, u32, i64)> = Vec::new();
    let mut copy_buf = vec![0u8; 64 * 1024];

    for entry_res in archive
        .entries()
        .map_err(|e| format!("read OCI tar entries failed: {e}"))?
    {
        *total_entries += 1;
        if *total_entries > MAX_OCI_ENTRIES_PER_IMAGE {
            return Err(format!(
                "OCI image exceeds max {MAX_OCI_ENTRIES_PER_IMAGE} entries"
            ));
        }
        let mut entry = entry_res.map_err(|e| format!("read OCI tar entry failed: {e}"))?;
        let etype = entry.header().entry_type();

        // Skip device nodes (Red Line #1) and tar extended metadata headers
        if matches!(
            etype,
            tar::EntryType::Block
                | tar::EntryType::Char
                | tar::EntryType::GNULongName
                | tar::EntryType::GNULongLink
                | tar::EntryType::XHeader
                | tar::EntryType::XGlobalHeader
        ) {
            continue;
        }

        let raw_path = entry
            .path()
            .map_err(|e| format!("invalid OCI tar entry path: {e}"))?
            .into_owned();
        let Some(rel) = sanitize_oci_rel_path(&raw_path)? else {
            continue;
        };

        let leaf_name = rel.file_name().and_then(|s| s.to_str()).unwrap_or("");

        // 1. OCI Whiteout Handling (`.wh..wh..opq` opaque dir & `.wh.<name>` single entry)
        if leaf_name == ".wh..wh..opq" {
            let parent_dir = match rel.parent() {
                Some(p) if !p.as_os_str().is_empty() => resolve_confined_dest(dest_root, p)?,
                _ => dest_root.to_path_buf(),
            };
            if fs::symlink_metadata(&parent_dir)
                .map(|m| m.is_dir())
                .unwrap_or(false)
            {
                if let Ok(entries) = fs::read_dir(&parent_dir) {
                    for child in entries.flatten() {
                        let cp = child.path();
                        if !created_in_layer.contains(&cp) {
                            remove_existing_target(&cp)?;
                        }
                    }
                }
            }
            continue;
        }
        if let Some(target_leaf) = leaf_name.strip_prefix(".wh.") {
            if !target_leaf.is_empty()
                && target_leaf != "."
                && target_leaf != ".."
                && !target_leaf.contains('/')
            {
                let target_rel = match rel.parent() {
                    Some(p) if !p.as_os_str().is_empty() => p.join(target_leaf),
                    _ => PathBuf::from(target_leaf),
                };
                let target_dst = resolve_confined_dest(dest_root, &target_rel)?;
                if !created_in_layer.contains(&target_dst) {
                    remove_existing_target(&target_dst)?;
                }
            }
            continue;
        }

        let dst = resolve_confined_dest(dest_root, &rel)?;
        let raw_uid = entry.header().uid().unwrap_or(0) as u32;
        let raw_gid = entry.header().gid().unwrap_or(0) as u32;
        let uid = remapper.remap_uid(raw_uid);
        let gid = remapper.remap_gid(raw_gid);
        // Strip ALL SUID (0o4000) and SGID (0o2000) bits; preserve sticky bit (0o1000) + rwx (0o0777)!
        let mode = entry.header().mode().unwrap_or(0o644) & 0o1777;
        let mtime = entry.header().mtime().unwrap_or(0) as i64;

        if let Some(parent) = dst.parent() {
            if !parent.exists() {
                fs::create_dir_all(parent)
                    .map_err(|e| format!("mkdir parent {}: {e}", parent.display()))?;
            }
            let mut anc = parent.to_path_buf();
            while anc.starts_with(dest_root) && anc != dest_root {
                if !created_in_layer.insert(anc.clone()) {
                    break;
                }
                if !anc.pop() {
                    break;
                }
            }
        }

        match etype {
            tar::EntryType::Directory => {
                if let Ok(m) = fs::symlink_metadata(&dst) {
                    if !m.is_dir() {
                        fs::remove_file(&dst)
                            .map_err(|e| format!("remove non-dir at {}: {e}", dst.display()))?;
                    }
                }
                if fs::symlink_metadata(&dst).is_err() {
                    fs::create_dir_all(&dst)
                        .map_err(|e| format!("mkdir {}: {e}", dst.display()))?;
                }
                created_in_layer.insert(dst.clone());
                deferred_dir_modes.push((dst, uid, gid, mode, mtime));
            }
            tar::EntryType::Regular | tar::EntryType::Continuous | tar::EntryType::GNUSparse => {
                remove_existing_target(&dst)?;
                let mut out = File::create(&dst)
                    .map_err(|e| format!("create file {}: {e}", dst.display()))?;
                loop {
                    let n = entry
                        .read(&mut copy_buf)
                        .map_err(|e| format!("read file {}: {e}", dst.display()))?;
                    if n == 0 {
                        break;
                    }
                    out.write_all(&copy_buf[..n])
                        .map_err(|e| format!("write file {}: {e}", dst.display()))?;
                    *total_bytes = total_bytes.saturating_add(n as u64);
                    *bytes_since_check = bytes_since_check.saturating_add(n as u64);
                    if *total_bytes > MAX_OCI_TOTAL_BYTES {
                        return Err("OCI image exceeded 64 GiB unpacked safety limit".into());
                    }
                    if *bytes_since_check >= RESERVE_CHECK_STEP {
                        check_host_data_reserve_fd(host_data_fd)?;
                        *bytes_since_check = 0;
                    }
                }
                drop(out);
                let _ = apply_owner_mode(&dst, uid, gid, mode, false);
                if mtime > 0 {
                    apply_timestamps(&dst, mtime, 0, mtime, 0);
                }
                created_in_layer.insert(dst);
            }
            tar::EntryType::Symlink => {
                let link_target = entry
                    .link_name()
                    .map_err(|e| format!("read symlink target: {e}"))?
                    .ok_or_else(|| format!("missing symlink target for {}", dst.display()))?
                    .into_owned();
                remove_existing_target(&dst)?;
                std::os::unix::fs::symlink(&link_target, &dst).map_err(|e| {
                    format!("symlink {} -> {}: {e}", dst.display(), link_target.display())
                })?;
                let _ = apply_owner_mode(&dst, uid, gid, mode, true);
                if mtime > 0 {
                    apply_timestamps(&dst, mtime, 0, mtime, 0);
                }
                created_in_layer.insert(dst);
            }
            tar::EntryType::Link => {
                let raw_link = entry
                    .link_name()
                    .map_err(|e| format!("read hardlink target: {e}"))?
                    .ok_or_else(|| format!("missing hardlink target for {}", dst.display()))?
                    .into_owned();
                if let Some(link_rel) = sanitize_oci_rel_path(&raw_link)? {
                    let link_dst = resolve_confined_dest(dest_root, &link_rel)?;
                    remove_existing_target(&dst)?;
                    if let Ok(lm) = fs::symlink_metadata(&link_dst) {
                        if lm.file_type().is_symlink() {
                            return Err(format!(
                                "hardlink to symlink rejected: {} -> {}",
                                dst.display(),
                                link_dst.display()
                            ));
                        }
                        fs::hard_link(&link_dst, &dst).map_err(|e| {
                            format!("hard_link {} -> {}: {e}", link_dst.display(), dst.display())
                        })?;
                        created_in_layer.insert(dst);
                    }
                }
            }
            tar::EntryType::Fifo => {
                remove_existing_target(&dst)?;
                let dst_c = path_to_cstring(&dst)?;
                // SAFETY: `dst_c` is a valid NUL-terminated C path string and `mode` is masked to 0o1777.
                if unsafe { libc::mkfifo(dst_c.as_ptr(), mode as _) } == 0 {
                    let _ = apply_owner_mode(&dst, uid, gid, mode, false);
                    created_in_layer.insert(dst);
                }
            }
            _ => {}
        }
    }

    for (dir, uid, gid, mode, mtime) in deferred_dir_modes.into_iter().rev() {
        if let Ok(m) = fs::symlink_metadata(&dir) {
            if m.is_dir() {
                let _ = apply_owner_mode(&dir, uid, gid, mode, false);
                if mtime > 0 {
                    apply_timestamps(&dir, mtime, 0, mtime, 0);
                }
            }
        }
    }
    Ok(())
}

pub(super) fn apply_single_oci_layer_file(
    mut f: File,
    dest_root: &Path,
    host_data_fd: RawFd,
    remapper: &mut OciIdRemapper,
    total_entries: &mut usize,
    total_bytes: &mut u64,
    bytes_since_check: &mut u64,
) -> Result<(), String> {
    let mut magic = [0u8; 6];
    let n = f
        .read(&mut magic)
        .map_err(|e| format!("read layer magic: {e}"))?;
    f.seek(SeekFrom::Start(0))
        .map_err(|e| format!("rewind layer: {e}"))?;
    let buf = BufReader::with_capacity(128 * 1024, f);

    if n >= 2 && magic[0] == 0x1F && magic[1] == 0x8B {
        let gz = flate2::read::GzDecoder::new(buf);
        apply_single_oci_tar_stream(
            gz,
            dest_root,
            host_data_fd,
            remapper,
            total_entries,
            total_bytes,
            bytes_since_check,
        )
    } else if n >= 6 && magic == [0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00] {
        let xz = lzma_rust2::XzReader::new(buf, true);
        apply_single_oci_tar_stream(
            xz,
            dest_root,
            host_data_fd,
            remapper,
            total_entries,
            total_bytes,
            bytes_since_check,
        )
    } else if n >= 4 && magic[0..4] == [0x28, 0xB5, 0x2F, 0xFD] {
        let mut zst = zstd::stream::read::Decoder::new(buf)
            .map_err(|e| format!("zstd OCI layer decoder init failed: {e}"))?;
        let _ = zst.window_log_max(25);
        apply_single_oci_tar_stream(
            zst,
            dest_root,
            host_data_fd,
            remapper,
            total_entries,
            total_bytes,
            bytes_since_check,
        )
    } else {
        apply_single_oci_tar_stream(
            buf,
            dest_root,
            host_data_fd,
            remapper,
            total_entries,
            total_bytes,
            bytes_since_check,
        )
    }
}
