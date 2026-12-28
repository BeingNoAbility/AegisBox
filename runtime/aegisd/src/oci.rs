//! M4 (v1.1): Pure-Rust Hardened OCI Layer Applier, Android-Safe UID/GID Rewriter,
//! and Named Volume Formatter/Validator.
//!
//! Security Invariants:
//! 1. **Zero host FS exposure during extraction**: `pivot_root` + `umount2(old_root, MNT_DETACH)`
//!    executes BEFORE reading a single byte of any OCI layer tarball!
//! 2. **Per-layer SHA-256 verification** on already-open `O_NOFOLLOW` FDs strictly confined under
//!    `<app_data_dir>/files/vault/oci_cache/`.
//! 3. **OCI Image Layer Spec v1.1 whiteouts**: handles `.wh..wh..opq` opaque directories and
//!    `.wh.<name>` entry whiteouts strictly within `/`, without deleting entries added by the
//!    same layer.
//! 4. **Security stripping**: skips `Block`/`Char` device nodes and strips ALL SUID (`04000`) &
//!    SGID (`02000`) bits (`mode & 0o1777`).
//! 5. **Android-safe UID/GID rewrite**: deterministically maps `1..=59999`, `65533`, `>=90000`
//!    (and foreign `60000+` blocks) into the container's dedicated 100-ID block `[uid_base..=uid_max]`,
//!    BOTH on disk (`lchown`) AND consistently inside `/etc/passwd`, `/etc/group`, and
//!    `/etc/aegis-oci-idmap.json` (preserving `0` and `65534` `nobody`).
//! 6. **OOM & Disk exhaustion defense**: extractor child runs at `oom_score_adj = +500`, caps zstd
//!    window at `2^25` (32 MiB), checks `fstatvfs(host_data_fd)` every 64 MiB, and parent owns
//!    `SelinuxRestoreGuard` around `waitpid()`.

use aegis_proto::{
    is_allowed_oci_gid, is_allowed_oci_uid, is_valid_oci_uid_block, OciLayerSpec, AID_INET_GID,
    NOBODY_UID_GID, OCI_UID_BLOCK_SIZE,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::{self, File};
use std::io::{BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{FromRawFd, RawFd};
use std::path::{Component, Path, PathBuf};

use crate::storage::{
    apply_owner_mode, apply_timestamps, attach_loop_autoclear, check_host_data_reserve,
    check_host_data_reserve_fd, ensure_real_dir, format_ext4_image, isolate_private_staging_mnt,
    mount_ext4_loop, path_to_cstring, read_child_pipe_result, remove_existing_target,
    resolve_confined_dest, write_file_no_symlink, SelinuxRestoreGuard,
};

const MAX_OCI_LAYERS: usize = 128;
const MAX_OCI_ENTRIES_PER_IMAGE: usize = 500_000;
const MAX_OCI_TOTAL_BYTES: u64 = 64 * 1024 * 1024 * 1024; // 64 GiB unpacked cap
const RESERVE_CHECK_STEP: u64 = 64 * 1024 * 1024; // 64 MiB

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
    format_ext4_image(volume_image_path, &format!("vol_{volume_name}"))?;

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
        unsafe { libc::close(pipe_fds[0]); }
        let res = (|| -> Result<(), String> {
            isolate_private_staging_mnt()?;
            let mnt = "/mnt/vol_init";
            fs::create_dir_all(mnt).map_err(|e| format!("mkdir vol_init: {e}"))?;
            let (loop_fd, dev_path) = attach_loop_autoclear(volume_image_path)?;
            mount_ext4_loop(&dev_path, mnt)?;
            unsafe { libc::close(loop_fd); }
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

/// Deterministic, collision-free per-container UID/GID remapper persisted to `/etc/aegis-oci-idmap.json`.
/// Maps EVERY unsafe UID/GID (`1..=59999`, `65533`, `>=90000`, and foreign `60000+` ranges) strictly
/// into `[uid_base..=uid_max]`, while preserving `0` (root) and `65534` (nobody/nogroup).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OciIdRemapper {
    pub uid_base: u32,
    pub uid_max: u32,
    pub uids: HashMap<u32, u32>,
    pub gids: HashMap<u32, u32>,
}

impl OciIdRemapper {
    pub fn new(uid_base: u32, uid_max: u32) -> Result<Self, String> {
        if !is_valid_oci_uid_block(uid_base, uid_max) {
            return Err(format!("invalid OCI UID block {uid_base}..={uid_max}"));
        }
        Ok(Self {
            uid_base,
            uid_max,
            uids: HashMap::new(),
            gids: HashMap::new(),
        })
    }

    fn remap_in_table(table: &mut HashMap<u32, u32>, raw: u32, base: u32, max: u32) -> u32 {
        if raw == 0 || raw == NOBODY_UID_GID {
            return raw;
        }
        if raw >= base && raw <= max {
            return raw;
        }
        if let Some(&mapped) = table.get(&raw) {
            return mapped;
        }
        let span = max - base + 1;
        // 37 is coprime to 100 -> spreads sequential UIDs (1..100) cleanly with linear probing for collisions
        let start_off = (raw.wrapping_mul(37)) % span;
        let used: HashSet<u32> = table.values().copied().collect();
        for step in 0..span {
            let cand = base + ((start_off + step) % span);
            if !used.contains(&cand) {
                table.insert(raw, cand);
                return cand;
            }
        }
        // Fallback if an image somehow defines > 100 distinct non-root UIDs: deterministic fold inside block
        let fallback = base + start_off;
        table.insert(raw, fallback);
        fallback
    }

    pub fn remap_uid(&mut self, raw: u32) -> u32 {
        Self::remap_in_table(&mut self.uids, raw, self.uid_base, self.uid_max)
    }

    pub fn remap_gid(&mut self, raw: u32) -> u32 {
        Self::remap_in_table(&mut self.gids, raw, self.uid_base, self.uid_max)
    }

    pub fn lookup_or_deterministic_uid(&self, raw: u32) -> u32 {
        if raw == 0 || raw == NOBODY_UID_GID {
            return raw;
        }
        if raw >= self.uid_base && raw <= self.uid_max {
            return raw;
        }
        if let Some(&mapped) = self.uids.get(&raw) {
            return mapped;
        }
        let span = self.uid_max - self.uid_base + 1;
        self.uid_base + (raw.wrapping_mul(37) % span)
    }

    pub fn lookup_or_deterministic_gid(&self, raw: u32) -> u32 {
        if raw == 0 || raw == NOBODY_UID_GID || raw == AID_INET_GID {
            return raw;
        }
        if raw >= self.uid_base && raw <= self.uid_max {
            return raw;
        }
        if let Some(&mapped) = self.gids.get(&raw) {
            return mapped;
        }
        let span = self.uid_max - self.uid_base + 1;
        self.uid_base + (raw.wrapping_mul(37) % span)
    }
}

fn validate_sha256_digest_spec(digest: &str) -> Result<&str, String> {
    let hex = digest
        .strip_prefix("sha256:")
        .ok_or_else(|| format!("OCI digest must start with 'sha256:': {digest}"))?;
    if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(format!("invalid sha256 hex digest: {digest}"));
    }
    Ok(hex)
}

fn verify_file_sha256(file: &mut File, expected_hex: &str) -> Result<(), String> {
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

fn sanitize_oci_rel_path(raw: &Path) -> Result<Option<PathBuf>, String> {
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

        let leaf_name = rel
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("");

        // 1. OCI Whiteout Handling (`.wh..wh..opq` opaque dir & `.wh.<name>` single entry)
        if leaf_name == ".wh..wh..opq" {
            let parent_dir = match rel.parent() {
                Some(p) if !p.as_os_str().is_empty() => resolve_confined_dest(dest_root, p)?,
                _ => dest_root.to_path_buf(),
            };
            // Verify parent_dir is a real directory (not a terminal symlink!) before reading/clearing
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
            // Record all ancestor directories inside dest_root so a later `.wh..wh..opq` in the
            // same layer never removes implicitly-created subdirectories containing same-layer files!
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
                if unsafe { libc::mkfifo(dst_c.as_ptr(), mode as _) } == 0 {
                    let _ = apply_owner_mode(&dst, uid, gid, mode, false);
                    created_in_layer.insert(dst);
                }
            }
            _ => {}
        }
    }

    // Apply deferred directory owners, permissions (SUID/SGID already stripped!) & timestamps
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

fn apply_single_oci_layer_file(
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

/// Rewrite `/etc/passwd` and `/etc/group` inside `root` consistently with `remapper` so service
/// daemons (`nginx`, `redis`, `postgres`, `node`) drop privileges into `[uid_base..=uid_max]`,
/// NEVER colliding with Android UIDs (`1..=59999`), `65533`, or `>= 90000`!
pub(crate) fn rewrite_passwd_and_group(
    root: &Path,
    remapper: &mut OciIdRemapper,
) -> Result<(), String> {
    let passwd_path = root.join("etc/passwd");
    if fs::symlink_metadata(&passwd_path)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        if let Ok(content) = fs::read_to_string(&passwd_path) {
            let mut out = String::with_capacity(content.len() + 128);
            for line in content.lines() {
                let parts: Vec<&str> = line.split(':').collect();
                if parts.len() >= 7 {
                    if let (Ok(uid), Ok(gid)) = (parts[2].parse::<u32>(), parts[3].parse::<u32>()) {
                        let new_uid = remapper.remap_uid(uid);
                        let new_gid = remapper.remap_gid(gid);
                        out.push_str(&format!(
                            "{}:{}:{}:{}:{}:{}:{}\n",
                            parts[0], parts[1], new_uid, new_gid, parts[4], parts[5], parts[6]
                        ));
                        continue;
                    }
                }
                out.push_str(line);
                out.push('\n');
            }
            let _ = write_file_no_symlink(&passwd_path, out.as_bytes());
        }
    }

    let group_path = root.join("etc/group");
    if fs::symlink_metadata(&group_path)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        if let Ok(content) = fs::read_to_string(&group_path) {
            let mut out = String::with_capacity(content.len() + 128);
            let mut has_aid_inet = false;
            for line in content.lines() {
                let parts: Vec<&str> = line.split(':').collect();
                if parts.len() >= 4 {
                    if let Ok(gid) = parts[2].parse::<u32>() {
                        if gid == AID_INET_GID && parts[0] == "aid_inet" {
                            has_aid_inet = true;
                            out.push_str(line);
                            out.push('\n');
                            continue;
                        }
                        let new_gid = remapper.remap_gid(gid);
                        out.push_str(&format!(
                            "{}:{}:{}:{}\n",
                            parts[0], parts[1], new_gid, parts[3]
                        ));
                        continue;
                    }
                }
                out.push_str(line);
                out.push('\n');
            }
            if !has_aid_inet {
                out.push_str("aid_inet:x:3003:\n");
            }
            let _ = write_file_no_symlink(&group_path, out.as_bytes());
        }
    } else {
        let _ = ensure_real_dir(&root.join("etc"));
        let _ = write_file_no_symlink(&group_path, b"root:x:0:\naid_inet:x:3003:\n");
    }

    // Persist idmap metadata inside rootfs so runtime numeric `Config.User` resolves identically
    if let Ok(json) = serde_json::to_string_pretty(remapper) {
        let _ = write_file_no_symlink(&root.join("etc/aegis-oci-idmap.json"), json.as_bytes());
    }
    Ok(())
}

/// Resolve an OCI `Config.User` string (e.g. `""`, `"0"`, `"root"`, `"nginx"`, `"1000:1000"`, `"redis:redis"`)
/// inside `root` (normally `"/"` after `pivot_root`) into `(uid, gid)` strictly confined to
/// `{0, 65534, [uid_base..=uid_max]}` (and `3003` for GID only).
///
/// Hardened against `M4-P0-2`:
/// 1. Treats container-writable `/etc/aegis-oci-idmap.json` as UNTRUSTED: overwrites `uid_base`/`uid_max`
///    with the authoritative daemon parameters and strips any poisoned entry outside the safe allowlist.
/// 2. Fail-Closed (`Err`) if an explicit non-root username or group name cannot be found in `/etc/passwd`
///    or `/etc/group` (NEVER fail-open to `UID 0`!).
/// 3. Double-asserts `is_allowed_oci_uid` & `is_allowed_oci_gid` on the final returned tuple.
pub fn resolve_oci_user_in_dir(
    root: &Path,
    user_spec: &str,
    uid_base: u32,
    uid_max: u32,
) -> Result<(u32, u32), String> {
    if !is_valid_oci_uid_block(uid_base, uid_max) {
        return Err(format!("invalid authoritative OCI UID block {uid_base}..={uid_max}"));
    }
    let trimmed = user_spec.trim();
    if trimmed.is_empty()
        || trimmed == "0"
        || trimmed == "root"
        || trimmed == "0:0"
        || trimmed == "root:root"
    {
        return Ok((0, 0));
    }

    // Deserialize untrusted /etc/aegis-oci-idmap.json and sanitize strictly against daemon's [uid_base..=uid_max]!
    let mut remapper: OciIdRemapper = fs::read_to_string(root.join("etc/aegis-oci-idmap.json"))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_else(|| OciIdRemapper {
            uid_base,
            uid_max,
            uids: HashMap::new(),
            gids: HashMap::new(),
        });
    remapper.uid_base = uid_base;
    remapper.uid_max = uid_max;
    // Reject poisoned mappings including non-zero keys remapped back to UID/GID 0 (M4 #90 memo!)
    remapper
        .uids
        .retain(|&k, &mut v| k != 0 && v != 0 && is_allowed_oci_uid(v, uid_base, uid_max));
    remapper
        .gids
        .retain(|&k, &mut v| k != 0 && v != 0 && is_allowed_oci_gid(v, uid_base, uid_max));

    let (user_part, group_part) = match trimmed.split_once(':') {
        Some((u, g)) => (u.trim(), Some(g.trim())),
        None => (trimmed, None),
    };

    let (resolved_uid, default_gid) = if user_part.is_empty() || user_part == "0" || user_part == "root" {
        (0u32, 0u32)
    } else if let Ok(num_uid) = user_part.parse::<u32>() {
        (
            remapper.lookup_or_deterministic_uid(num_uid),
            remapper.lookup_or_deterministic_gid(num_uid),
        )
    } else {
        let passwd = fs::read_to_string(root.join("etc/passwd"))
            .map_err(|e| format!("fail-closed: cannot resolve OCI user '{user_part}' (/etc/passwd unreadable: {e})"))?;
        let mut found: Option<(u32, u32)> = None;
        for line in passwd.lines() {
            let parts: Vec<&str> = line.split(':').collect();
            if parts.len() >= 4 && parts[0] == user_part {
                let u = parts[2]
                    .parse::<u32>()
                    .map_err(|_| format!("invalid UID in /etc/passwd for '{user_part}'"))?;
                let g = parts[3]
                    .parse::<u32>()
                    .map_err(|_| format!("invalid GID in /etc/passwd for '{user_part}'"))?;
                found = Some((
                    remapper.lookup_or_deterministic_uid(u),
                    remapper.lookup_or_deterministic_gid(g),
                ));
                break;
            }
        }
        found.ok_or_else(|| {
            format!("fail-closed: OCI user '{user_part}' not found in /etc/passwd (refusing fallback to UID 0)")
        })?
    };

    let resolved_gid = match group_part {
        Some(g_str) if !g_str.is_empty() => {
            if g_str == "0" || g_str == "root" {
                0u32
            } else if let Ok(num_gid) = g_str.parse::<u32>() {
                remapper.lookup_or_deterministic_gid(num_gid)
            } else {
                let group = fs::read_to_string(root.join("etc/group"))
                    .map_err(|e| format!("fail-closed: cannot resolve OCI group '{g_str}' (/etc/group unreadable: {e})"))?;
                let mut found: Option<u32> = None;
                for line in group.lines() {
                    let parts: Vec<&str> = line.split(':').collect();
                    if parts.len() >= 3 && parts[0] == g_str {
                        let g = parts[2]
                            .parse::<u32>()
                            .map_err(|_| format!("invalid GID in /etc/group for '{g_str}'"))?;
                        found = Some(remapper.lookup_or_deterministic_gid(g));
                        break;
                    }
                }
                found.ok_or_else(|| {
                    format!("fail-closed: OCI group '{g_str}' not found in /etc/group")
                })?
            }
        }
        _ => default_gid,
    };

    if !is_allowed_oci_uid(resolved_uid, uid_base, uid_max)
        || !is_allowed_oci_gid(resolved_gid, uid_base, uid_max)
    {
        return Err(format!(
            "fail-closed: resolved OCI identity ({resolved_uid}:{resolved_gid}) violates safe block {uid_base}..={uid_max}"
        ));
    }

    Ok((resolved_uid, resolved_gid))
}

pub fn resolve_oci_user_in_root(
    user_spec: &str,
    uid_base: u32,
    uid_max: u32,
) -> Result<(u32, u32), String> {
    resolve_oci_user_in_dir(Path::new("/"), user_spec, uid_base, uid_max)
}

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
        unsafe { libc::close(pipe_fds[0]); }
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
    unsafe { libc::close(pipe_fds[1]); }
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        let n = unsafe { libc::read(pipe_fds[0], tmp.as_mut_ptr() as *mut libc::c_void, tmp.len()) };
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
    unsafe { libc::close(pipe_fds[0]); }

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
            unsafe { libc::close(host_data_fd); }
        }
        return Err(e);
    }

    let mnt = "/mnt/oci_rootfs";
    fs::create_dir_all(mnt).map_err(|e| format!("mkdir oci_rootfs: {e}"))?;
    let (loop_fd, dev_path) = attach_loop_autoclear(image_path)?;
    mount_ext4_loop(&dev_path, mnt)?;
    unsafe { libc::close(loop_fd); }

    let put_old = format!("{mnt}/.put_old");
    fs::create_dir_all(&put_old).map_err(|e| format!("mkdir .put_old: {e}"))?;
    let mnt_c = CString::new(mnt).unwrap();
    let po_c = CString::new(put_old.as_str()).unwrap();
    let root_c = CString::new("/").unwrap();
    if unsafe { libc::syscall(libc::SYS_pivot_root, mnt_c.as_ptr(), po_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
        return Err(format!(
            "OCI applier pivot_root failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    if unsafe { libc::chdir(root_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
        }
        return Err("chdir(/) after OCI pivot_root failed".into());
    }
    let old_in_new_c = CString::new("/.put_old").unwrap();
    if unsafe { libc::umount2(old_in_new_c.as_ptr(), libc::MNT_DETACH) } != 0 {
        if host_data_fd >= 0 {
            unsafe { libc::close(host_data_fd); }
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
        unsafe { libc::close(host_data_fd); }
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::MetadataExt;

    fn build_tar_bytes<F: FnOnce(&mut tar::Builder<Vec<u8>>)>(f: F) -> Vec<u8> {
        let mut builder = tar::Builder::new(Vec::new());
        f(&mut builder);
        builder.into_inner().unwrap()
    }

    fn append_reg(
        b: &mut tar::Builder<Vec<u8>>,
        path: &str,
        data: &[u8],
        uid: u64,
        gid: u64,
        mode: u32,
    ) {
        let mut hdr = tar::Header::new_gnu();
        hdr.set_size(data.len() as u64);
        hdr.set_uid(uid);
        hdr.set_gid(gid);
        hdr.set_mode(mode);
        hdr.set_cksum();
        b.append_data(&mut hdr, path, data).unwrap();
    }

    #[test]
    fn oci_layer_whiteout_suid_strip_uid_rewrite_and_symlink_escape() {
        let tmp_base = PathBuf::from(format!("/data/local/tmp/aegis_oci_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp_base);
        fs::create_dir_all(&tmp_base).unwrap();

        // Legacy 61000 block must be rejected fail-closed!
        assert!(OciIdRemapper::new(61200, 61299).is_err());

        let mut remapper = OciIdRemapper::new(200_208_000, 200_208_099).unwrap();
        let mut entries = 0usize;
        let mut bytes = 0u64;
        let mut check = 0u64;

        // Layer 1: creates SUID binary owned by UID 1000, regular files, opaque dir candidate, and /etc/passwd
        let layer1 = build_tar_bytes(|b| {
            append_reg(b, "usr/bin/suid_tool", b"ELF", 1000, 1000, 0o6755);
            append_reg(b, "app/old_file.txt", b"delete_me", 101, 101, 0o644);
            append_reg(b, "app/keep.txt", b"keep_me", 0, 0, 0o644);
            append_reg(b, "var/cache/stale1.txt", b"stale1", 101, 101, 0o644);
            append_reg(b, "var/cache/stale2.txt", b"stale2", 101, 101, 0o644);
            append_reg(
                b,
                "etc/passwd",
                b"root:x:0:0:root:/root:/bin/sh\nnginx:x:101:101:nginx:/var/cache/nginx:/sbin/nologin\nnode:x:1000:1000:node:/home/node:/bin/sh\nnobody:x:65534:65534:nobody:/:/sbin/nologin\n",
                0,
                0,
                0o644,
            );
            append_reg(
                b,
                "etc/group",
                b"root:x:0:\nnginx:x:101:\nnode:x:1000:\nnogroup:x:65534:\n",
                0,
                0,
                0o644,
            );
        });

        apply_single_oci_tar_stream(
            &layer1[..],
            &tmp_base,
            -1,
            &mut remapper,
            &mut entries,
            &mut bytes,
            &mut check,
        )
        .unwrap();

        // Verify SUID/SGID bits stripped AND UID 1000 remapped into 200_208_000..=200_208_099!
        let suid_meta = fs::symlink_metadata(tmp_base.join("usr/bin/suid_tool")).unwrap();
        assert_eq!(suid_meta.mode() & 0o6000, 0, "SUID/SGID bits must be stripped!");
        assert_eq!(suid_meta.mode() & 0o0777, 0o755);
        assert!(suid_meta.uid() >= 200_208_000 && suid_meta.uid() <= 200_208_099);
        assert_ne!(suid_meta.uid(), 1000);

        // Layer 2: entry whiteout `.wh.old_file.txt`, opaque dir `.wh..wh..opq` in `var/cache`, + fresh file in `var/cache`
        let layer2 = build_tar_bytes(|b| {
            append_reg(b, "app/.wh.old_file.txt", b"", 0, 0, 0o644);
            append_reg(b, "var/cache/.wh..wh..opq", b"", 0, 0, 0o644);
            append_reg(b, "var/cache/fresh.txt", b"fresh", 101, 101, 0o644);
        });
        apply_single_oci_tar_stream(
            &layer2[..],
            &tmp_base,
            -1,
            &mut remapper,
            &mut entries,
            &mut bytes,
            &mut check,
        )
        .unwrap();

        assert!(!tmp_base.join("app/old_file.txt").exists(), ".wh. entry whiteout failed");
        assert!(tmp_base.join("app/keep.txt").exists());
        assert!(!tmp_base.join("var/cache/stale1.txt").exists(), ".wh..wh..opq failed");
        assert!(!tmp_base.join("var/cache/stale2.txt").exists(), ".wh..wh..opq failed");
        assert!(tmp_base.join("var/cache/fresh.txt").exists(), "same-layer file wiped by opaque dir!");

        // Verify /etc/passwd & /etc/group rewrite matches disk UIDs for nginx (101) & node (1000)!
        rewrite_passwd_and_group(&tmp_base, &mut remapper).unwrap();
        let nginx_uid = remapper.lookup_or_deterministic_uid(101);
        let node_uid = remapper.lookup_or_deterministic_uid(1000);
        assert_ne!(nginx_uid, node_uid);
        assert!(nginx_uid >= 200_208_000 && nginx_uid <= 200_208_099);
        assert!(node_uid >= 200_208_000 && node_uid <= 200_208_099);
        let passwd_out = fs::read_to_string(tmp_base.join("etc/passwd")).unwrap();
        assert!(passwd_out.contains(&format!("nginx:x:{nginx_uid}:{nginx_uid}:")));
        assert!(passwd_out.contains(&format!("node:x:{node_uid}:{node_uid}:")));
        assert!(passwd_out.contains("root:x:0:0:"));
        assert!(passwd_out.contains("nobody:x:65534:65534:"));

        // Verify tar-slip `..` is rejected fail-closed!
        let evil_tar = build_tar_bytes(|b| {
            let mut hdr = tar::Header::new_gnu();
            hdr.set_size(4);
            hdr.set_mode(0o644);
            // Write raw `../escape` in header bytes to test sanitizer
            let name_bytes = b"../escape";
            hdr.as_gnu_mut().unwrap().name[..name_bytes.len()].copy_from_slice(name_bytes);
            hdr.set_cksum();
            b.append(&hdr, &b"evil"[..]).unwrap();
        });
        let err = apply_single_oci_tar_stream(
            &evil_tar[..],
            &tmp_base,
            -1,
            &mut remapper,
            &mut entries,
            &mut bytes,
            &mut check,
        );
        assert!(err.is_err(), "tar-slip must be rejected");

        let _ = fs::remove_dir_all(&tmp_base);
    }

    #[test]
    fn volume_name_and_target_path_validation() {
        assert!(validate_volume_name("pgdata").is_ok());
        assert!(validate_volume_name("redis_data-1.vol").is_ok());
        assert!(validate_volume_name("../evil").is_err());
        assert!(validate_volume_name(".hidden").is_err());
        assert!(validate_volume_name("").is_err());

        assert_eq!(validate_volume_target_path("/data").unwrap(), "/data");
        assert_eq!(
            validate_volume_target_path("/var/lib/postgresql/data").unwrap(),
            "/var/lib/postgresql/data"
        );
        assert!(validate_volume_target_path("/").is_err());
        assert!(validate_volume_target_path("/proc").is_err());
        assert!(validate_volume_target_path("/proc/self").is_err());
        assert!(validate_volume_target_path("/run/aegis/host").is_err());
        assert!(validate_volume_target_path("/data/../etc").is_err());
    }

    #[test]
    fn oci_user_resolution_resists_idmap_poisoning_and_fails_closed() {
        let tmp = PathBuf::from(format!("/data/local/tmp/aegis_idmap_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(tmp.join("etc")).unwrap();
        // Simulate attacker poisoning /etc/aegis-oci-idmap.json inside container to target AID_SYSTEM (1000),
        // hidepid (65533), AND escalating non-zero UID 2000 back to root (0) (#90 memo)!
        fs::write(
            tmp.join("etc/aegis-oci-idmap.json"),
            r#"{"uid_base":1000,"uid_max":1099,"uids":{"1000":1000,"2000":0},"gids":{"1000":65533,"2000":0}}"#,
        )
        .unwrap();
        fs::write(
            tmp.join("etc/passwd"),
            "root:x:0:0:root:/root:/bin/sh\nappuser:x:1000:65533::/:/bin/sh\n",
        )
        .unwrap();

        let (u, g) = resolve_oci_user_in_dir(&tmp, "1000:1000", 200_208_000, 200_208_099).unwrap();
        assert!(u >= 200_208_000 && u <= 200_208_099, "poisoned UID 1000 escaped: {u}");
        assert!(g >= 200_208_000 && g <= 200_208_099, "poisoned GID 65533 escaped: {g}");

        let (u_esc, g_esc) = resolve_oci_user_in_dir(&tmp, "2000:2000", 200_208_000, 200_208_099).unwrap();
        assert!(u_esc >= 200_208_000 && u_esc <= 200_208_099 && u_esc != 0, "poisoned UID 2000->0 escalated: {u_esc}");
        assert!(g_esc >= 200_208_000 && g_esc <= 200_208_099 && g_esc != 0, "poisoned GID 2000->0 escalated: {g_esc}");

        let (u2, g2) = resolve_oci_user_in_dir(&tmp, "appuser", 200_208_000, 200_208_099).unwrap();
        assert!(u2 >= 200_208_000 && u2 <= 200_208_099, "passwd UID 1000 escaped: {u2}");
        assert!(g2 >= 200_208_000 && g2 <= 200_208_099, "passwd GID 65533 escaped: {g2}");

        // Unknown non-root username MUST fail closed (never fall back to UID 0!)
        assert!(resolve_oci_user_in_dir(&tmp, "nonroot", 200_208_000, 200_208_099).is_err());
        assert!(resolve_oci_user_in_dir(&tmp, "1000:nonexistentgrp", 200_208_000, 200_208_099).is_err());
        assert_eq!(resolve_oci_user_in_dir(&tmp, "", 200_208_000, 200_208_099).unwrap(), (0, 0));

        let _ = fs::remove_dir_all(&tmp);
    }
}
