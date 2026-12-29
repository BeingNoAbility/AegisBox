//! Host read-only CA certificate bundle collection & guest rootfs pre-seeding (`P1-4`).
//! Reads Android's public read-only CA store BEFORE `pivot_root` (preferring Conscrypt APEX,
//! falling back to `/system/etc/security/cacerts`), strictly extracts valid PEM certificate
//! blocks up to a 2 MiB safety cap, and writes `/etc/ssl/certs/ca-certificates.crt` inside the
//! extracted rootfs ONLY if the distro archive did not already provide one.

use std::fs::{self, File};
use std::io::Read;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use super::tar_vfs::{ensure_real_dir, write_file_no_symlink};

pub(crate) const MAX_CA_BUNDLE_BYTES: usize = 2 * 1024 * 1024;
const MAX_SINGLE_CERT_FILE_BYTES: u64 = 512 * 1024;
const MAX_SINGLE_PEM_BLOCK_BYTES: usize = 64 * 1024;
const PEM_BEGIN: &str = "-----BEGIN CERTIFICATE-----";
const PEM_END: &str = "-----END CERTIFICATE-----";

/// Strictly extract valid `-----BEGIN CERTIFICATE-----...-----END CERTIFICATE-----` PEM blocks
/// from `raw` into `out`, stopping cleanly if adding a block would exceed `max_bytes`.
pub(crate) fn extract_pem_cert_blocks(raw: &str, out: &mut Vec<u8>, max_bytes: usize) {
    let mut in_block = false;
    let mut block: Vec<u8> = Vec::new();
    let mut body_lines: usize = 0;

    for line in raw.lines() {
        let trimmed = line.trim();
        if !in_block {
            if trimmed == PEM_BEGIN {
                in_block = true;
                block.clear();
                body_lines = 0;
                block.extend_from_slice(PEM_BEGIN.as_bytes());
                block.push(b'\n');
            }
            continue;
        }

        if trimmed == PEM_END {
            in_block = false;
            if body_lines > 0 {
                block.extend_from_slice(PEM_END.as_bytes());
                block.push(b'\n');
                if out.len().saturating_add(block.len()) <= max_bytes {
                    out.extend_from_slice(&block);
                } else {
                    break;
                }
            }
            block.clear();
            continue;
        }

        if trimmed.is_empty() {
            continue;
        }
        let valid_b64 = trimmed
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/' | b'='));
        if !valid_b64 || block.len().saturating_add(trimmed.len() + 1) > MAX_SINGLE_PEM_BLOCK_BYTES {
            // Discard malformed or oversized block and scan for next valid BEGIN marker
            in_block = false;
            block.clear();
            body_lines = 0;
            continue;
        }
        block.extend_from_slice(trimmed.as_bytes());
        block.push(b'\n');
        body_lines += 1;
    }
}

/// Collect strictly extracted PEM certificate blocks from a read-only directory up to `max_bytes`.
pub(crate) fn collect_ca_bundle_from_dir(dir: &Path, max_bytes: usize) -> Vec<u8> {
    let Ok(rd) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut paths: Vec<PathBuf> = rd.flatten().map(|e| e.path()).collect();
    paths.sort();

    let mut out = Vec::new();
    for path in paths {
        if out.len() >= max_bytes {
            break;
        }
        let Ok(meta) = fs::metadata(&path) else {
            continue;
        };
        if !meta.is_file() || meta.len() == 0 {
            continue;
        }
        let Ok(f) = File::open(&path) else {
            continue;
        };
        let mut buf = Vec::new();
        if f.take(MAX_SINGLE_CERT_FILE_BYTES)
            .read_to_end(&mut buf)
            .is_err()
        {
            continue;
        }
        let text = String::from_utf8_lossy(&buf);
        extract_pem_cert_blocks(&text, &mut out, max_bytes);
    }
    out
}

/// Read host Android public read-only CA store BEFORE `pivot_root`.
/// Prefers `/apex/com.android.conscrypt/cacerts`, falls back to `/system/etc/security/cacerts`.
pub(crate) fn collect_host_ca_bundle() -> Vec<u8> {
    for dir in [
        "/apex/com.android.conscrypt/cacerts",
        "/system/etc/security/cacerts",
    ] {
        let bundle = collect_ca_bundle_from_dir(Path::new(dir), MAX_CA_BUNDLE_BYTES);
        if !bundle.is_empty() {
            return bundle;
        }
    }
    Vec::new()
}

/// Pre-seed `/etc/ssl/certs/ca-certificates.crt` inside the `pivot_root`'d rootfs ONLY when it
/// does not already exist (avoids overwriting distro-provided certificates or conflicting with dpkg).
pub(crate) fn seed_guest_ca_bundle(bundle: &[u8]) {
    if bundle.is_empty() {
        return;
    }
    let dst = Path::new("/etc/ssl/certs/ca-certificates.crt");
    if fs::symlink_metadata(dst).is_ok() {
        return;
    }
    let ssl_dir = Path::new("/etc/ssl");
    let certs_dir = Path::new("/etc/ssl/certs");
    if ensure_real_dir(certs_dir).is_err() {
        return;
    }
    let _ = fs::set_permissions(ssl_dir, fs::Permissions::from_mode(0o755));
    let _ = fs::set_permissions(certs_dir, fs::Permissions::from_mode(0o755));
    if write_file_no_symlink(dst, bundle).is_ok() {
        let _ = fs::set_permissions(dst, fs::Permissions::from_mode(0o644));
    }
}
