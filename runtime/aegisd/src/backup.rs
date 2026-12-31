//! Streaming `.abox` (standard `tar.zst` + `AGSP` sparse extent stream + SHA-256) Backup & Restore Engine.
//!
//! Architecture & Security Invariants:
//! 1. Zero `/sdcard` permissions & zero extra `/data` temp disk waste: `aegisd` reverse-connects
//!    inward to App's `0600` filesystem-path `backup_<seq>.sock`, verifies `SO_PEERCRED == app_uid`
//!    + constant-time mutual 256-bit token, and streams bytes directly to/from Android SAF!
//! 2. Strict vault path confinement: `image_path` MUST reside strictly under
//!    `<app_data_dir>/files/vault/instances/` (canonical parent + `O_NOFOLLOW` + `S_ISREG`),
//!    preventing arbitrary host file read/overwrite.
//! 3. Cross-4KB <-> 16KB portability: all images are `ext4 -b 4096`. On export, runs `e2fsck -p`
//!    + offline `FITRIM` hole-punching, scans extents with Linux `SEEK_DATA`/`SEEK_HOLE` (skipping
//!    99% of empty sparse holes in milliseconds), and embeds `rootfs.simg` + `manifest.json`
//!    (with exact SHA-256) inside an RFC 8878 `zstd`-compressed `.tar.zst` (`.abox`) archive.
//! 4. On import, writes sparse extents directly into App's pre-allocated `rootfs.img` (preserving
//!    App UID/GID and native `app_data_file` MCS context + F2FS holes!), enforces strict size bounds
//!    and host `/data` reserve guard, verifies SHA-256 + `e2fsck -p`, and fails closed on any mismatch!

use aegis_proto::{BackupManifest, GpuMode, SudoPolicy};
use sha2::{Digest, Sha256};
use std::ffi::CString;
use std::fs::{self, File};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::AsRawFd;
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::storage::{
    check_host_data_reserve, file_allocated_and_logical_bytes, offline_trim_ext4_image, run_e2fsck,
};
use crate::unix_util::{constant_time_eq_bytes, verify_peer_uid};

const AGSP_MAGIC: &[u8; 4] = b"AGSP";
const AGSP_VERSION: u32 = 1;
const AGSP_EOF_SENTINEL: u64 = u64::MAX;
const AGSP_MAX_CHUNK_BYTES: u64 = 4 * 1024 * 1024; // 4 MiB per extent record
const AGSP_MAX_EXTENTS: u64 = 4_000_000;
const MAX_RESTORE_LOGICAL_BYTES: u64 = 256 * 1024 * 1024 * 1024; // 256 GiB hard cap
const MAX_MANIFEST_BYTES: u64 = 64 * 1024;
const BACKUP_IO_TIMEOUT_SECS: u64 = 60;

// Linux lseek whence constants for sparse hole/data scanning
const SEEK_DATA: libc::c_int = 3;
const SEEK_HOLE: libc::c_int = 4;

/// Validate `image_path` is a non-symlink regular file strictly inside `<app_data_dir>/files/vault/instances/`
/// and return its canonical `PathBuf`. Used across ALL image-mutating RPCs (`ipc.rs` + `backup.rs`).
pub fn validate_confined_vault_image_path(app_data_dir: &str, image_path: &str) -> Result<PathBuf, String> {
    let instances_root = PathBuf::from(app_data_dir).join("files/vault/instances");
    let root_canon = fs::canonicalize(&instances_root)
        .map_err(|e| format!("vault instances dir unavailable ({}): {e}", instances_root.display()))?;
    let lmeta = fs::symlink_metadata(image_path)
        .map_err(|e| format!("stat image {image_path}: {e}"))?;
    if lmeta.file_type().is_symlink() {
        return Err("image_path must not be a symlink".into());
    }
    if !lmeta.file_type().is_file() {
        return Err("image_path must be a regular file".into());
    }
    let img_canon = fs::canonicalize(image_path)
        .map_err(|e| format!("canonicalize image {image_path}: {e}"))?;
    if !img_canon.starts_with(&root_canon) {
        return Err(format!(
            "image_path {} escapes vault instances root {}",
            img_canon.display(),
            root_canon.display()
        ));
    }
    Ok(img_canon)
}

/// Validate and open `image_path` with `O_NOFOLLOW` strictly inside `<app_data_dir>/files/vault/instances/`,
/// returning both the open `File` and canonical `PathBuf` (eliminates TOCTOU re-open on raw paths!).
fn open_confined_vault_image(
    app_data_dir: &str,
    image_path: &str,
    writable: bool,
) -> Result<(File, PathBuf), String> {
    let img_canon = validate_confined_vault_image_path(app_data_dir, image_path)?;
    let cpath = CString::new(img_canon.as_os_str().as_bytes())
        .map_err(|_| "NUL in image_path".to_string())?;
    let flags = if writable {
        libc::O_RDWR | libc::O_NOFOLLOW
    } else {
        libc::O_RDONLY | libc::O_NOFOLLOW
    };
    let owned = crate::sys::open_cloexec(&cpath, flags, 0)
        .map_err(|e| format!("open image {} failed: {e}", img_canon.display()))?;
    let file = File::from(owned);
    let fmeta = file.metadata().map_err(|e| format!("fstat image failed: {e}"))?;
    if !fmeta.is_file() {
        return Err("image_path must be a regular file".into());
    }
    Ok((file, img_canon))
}

/// Connect inward to App's `backup_sock_path`, enforce `SO_PEERCRED == expected_app_uid`,
/// configure 60s read/write deadlines (prevents stalled SAF providers from deadlocking single-threaded IPC!),
/// and perform mutual 256-bit token authentication.
fn connect_and_auth_backup_socket(
    sock_path: &str,
    expected_app_uid: u32,
    token: &str,
) -> Result<UnixStream, String> {
    if token.len() != 64 {
        return Err("invalid backup session token length".into());
    }
    let mut stream = UnixStream::connect(sock_path)
        .map_err(|e| format!("connect backup socket {sock_path} failed: {e}"))?;
    let timeout = Some(Duration::from_secs(BACKUP_IO_TIMEOUT_SECS));
    let _ = stream.set_read_timeout(timeout);
    let _ = stream.set_write_timeout(timeout);
    verify_peer_uid(stream.as_raw_fd(), expected_app_uid)?;

    stream
        .write_all(token.as_bytes())
        .map_err(|e| format!("write backup token failed: {e}"))?;
    stream.flush().map_err(|e| format!("flush backup token failed: {e}"))?;

    let mut peer_tok = [0u8; 64];
    stream
        .read_exact(&mut peer_tok)
        .map_err(|e| format!("read peer backup token failed: {e}"))?;
    if !constant_time_eq_bytes(&peer_tok, token.as_bytes()) {
        return Err("mutual backup session token verification failed".into());
    }
    Ok(stream)
}

/// Scan allocated (non-hole) extents of a file via Linux `SEEK_DATA`/`SEEK_HOLE`.
/// Falls back to a single full-file extent if filesystem does not support `SEEK_DATA`.
fn scan_sparse_extents(file: &File, logical_size: u64) -> Vec<(u64, u64)> {
    let fd = file.as_raw_fd();
    let mut extents = Vec::new();
    let mut pos: u64 = 0;

    while pos < logical_size {
        // SAFETY: `fd` is borrowed from the live `&File` parameter and `lseek64` takes only scalar arguments.
        let data_off = unsafe { libc::lseek64(fd, pos as libc::off64_t, SEEK_DATA) };
        if data_off < 0 {
            let err = io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if err == libc::ENXIO {
                // Only trailing hole remains
                break;
            }
            // Filesystem lacks SEEK_DATA -> fall back to full file chunked
            extents.clear();
            let mut off = 0u64;
            while off < logical_size {
                let len = (logical_size - off).min(AGSP_MAX_CHUNK_BYTES);
                extents.push((off, len));
                off += len;
            }
            return extents;
        }
        let d_start = (data_off as u64).min(logical_size);
        // SAFETY: `fd` is borrowed from the live `&File` parameter and `lseek64` takes only scalar arguments.
        let hole_off = unsafe { libc::lseek64(fd, d_start as libc::off64_t, SEEK_HOLE) };
        let d_end = if hole_off < 0 {
            logical_size
        } else {
            (hole_off as u64).min(logical_size)
        };
        if d_end > d_start {
            let mut cur = d_start;
            while cur < d_end {
                let chunk = (d_end - cur).min(AGSP_MAX_CHUNK_BYTES);
                extents.push((cur, chunk));
                cur += chunk;
            }
        }
        pos = d_end.max(d_start + 1);
    }
    extents
}

/// Streaming reader that produces an `AGSP` v1 byte stream from `file` + `extents` while computing SHA-256!
struct AgspStreamReader<'a> {
    file: &'a mut File,
    extents: Vec<(u64, u64)>,
    ext_idx: usize,
    ext_sent: u64,
    header_buf: [u8; 16],
    header_pos: usize,
    rec_hdr_buf: [u8; 16],
    rec_hdr_pos: usize,
    eof_buf: [u8; 16],
    eof_pos: usize,
    phase: u8, // 0=file_hdr, 1=rec_hdr, 2=rec_data, 3=eof_sentinel, 4=done
    hasher: Sha256,
}

impl<'a> AgspStreamReader<'a> {
    fn new(file: &'a mut File, logical_size: u64, extents: Vec<(u64, u64)>) -> (Self, u64) {
        let mut header_buf = [0u8; 16];
        header_buf[0..4].copy_from_slice(AGSP_MAGIC);
        header_buf[4..8].copy_from_slice(&AGSP_VERSION.to_le_bytes());
        header_buf[8..16].copy_from_slice(&logical_size.to_le_bytes());

        let mut eof_buf = [0u8; 16];
        eof_buf[0..8].copy_from_slice(&AGSP_EOF_SENTINEL.to_le_bytes());
        eof_buf[8..16].copy_from_slice(&0u64.to_le_bytes());

        let total_stream_bytes: u64 = 16u64
            + extents.iter().map(|(_, len)| 16u64 + *len).sum::<u64>()
            + 16u64;

        (
            Self {
                file,
                extents,
                ext_idx: 0,
                ext_sent: 0,
                header_buf,
                header_pos: 0,
                rec_hdr_buf: [0u8; 16],
                rec_hdr_pos: 0,
                eof_buf,
                eof_pos: 0,
                phase: 0,
                hasher: Sha256::new(),
            },
            total_stream_bytes,
        )
    }

    fn finish_sha256_hex(self) -> String {
        let digest = self.hasher.finalize();
        digest.iter().map(|b| format!("{b:02x}")).collect()
    }
}

impl<'a> Read for AgspStreamReader<'a> {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        match self.phase {
            0 => {
                let rem = 16 - self.header_pos;
                let n = rem.min(out.len());
                out[..n].copy_from_slice(&self.header_buf[self.header_pos..self.header_pos + n]);
                self.hasher.update(&out[..n]);
                self.header_pos += n;
                if self.header_pos == 16 {
                    self.phase = if self.extents.is_empty() { 3 } else { 1 };
                    self.rec_hdr_pos = 0;
                }
                Ok(n)
            }
            1 => {
                if self.rec_hdr_pos == 0 {
                    let (off, len) = self.extents[self.ext_idx];
                    self.rec_hdr_buf[0..8].copy_from_slice(&off.to_le_bytes());
                    self.rec_hdr_buf[8..16].copy_from_slice(&len.to_le_bytes());
                    self.file.seek(SeekFrom::Start(off))?;
                    self.ext_sent = 0;
                }
                let rem = 16 - self.rec_hdr_pos;
                let n = rem.min(out.len());
                out[..n].copy_from_slice(&self.rec_hdr_buf[self.rec_hdr_pos..self.rec_hdr_pos + n]);
                self.hasher.update(&out[..n]);
                self.rec_hdr_pos += n;
                if self.rec_hdr_pos == 16 {
                    self.phase = 2;
                }
                Ok(n)
            }
            2 => {
                let (_, len) = self.extents[self.ext_idx];
                let rem = (len - self.ext_sent) as usize;
                let want = rem.min(out.len());
                let n = self.file.read(&mut out[..want])?;
                if n == 0 {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "sparse source file truncated during export",
                    ));
                }
                self.hasher.update(&out[..n]);
                self.ext_sent += n as u64;
                if self.ext_sent >= len {
                    self.ext_idx += 1;
                    self.rec_hdr_pos = 0;
                    self.phase = if self.ext_idx < self.extents.len() { 1 } else { 3 };
                }
                Ok(n)
            }
            3 => {
                let rem = 16 - self.eof_pos;
                let n = rem.min(out.len());
                out[..n].copy_from_slice(&self.eof_buf[self.eof_pos..self.eof_pos + n]);
                self.hasher.update(&out[..n]);
                self.eof_pos += n;
                if self.eof_pos == 16 {
                    self.phase = 4;
                }
                Ok(n)
            }
            _ => Ok(0),
        }
    }
}

/// Export a stopped instance's sparse ext4 `rootfs.img` as a streaming `.abox` (`tar.zst`) archive
/// over App's reverse-connected `backup_sock_path`.
/// Concurrency invariant: `ipc.rs` serializes RPCs on a single thread so `is_image_in_use` + export
/// cannot race with `StartInstance`; if future milestones parallelize backup, add a per-image busy lock.
#[allow(clippy::too_many_arguments)]
pub fn export_abox_backup(
    app_data_dir: &str,
    expected_app_uid: u32,
    arch: &str,
    page_size: u64,
    image_path: &str,
    backup_sock_path: &str,
    token: &str,
    name: &str,
    distro: &str,
    size_gb: u32,
    gpu_mode: GpuMode,
    sudo_policy: SudoPolicy,
) -> Result<BackupManifest, String> {
    // 1. Validate strict path confinement and keep canonical path (no raw-path TOCTOU)
    let (_check, canon_path) = open_confined_vault_image(app_data_dir, image_path, false)?;
    drop(_check);
    let canon_str = canon_path.to_string_lossy().into_owned();

    // Refuse silent data-loss export while an uncommitted OverlayFS delta.img snapshot exists!
    if let Some(parent) = canon_path.parent() {
        let delta = parent.join("delta.img");
        if fs::symlink_metadata(&delta).map(|m| m.len() > 0).unwrap_or(false) {
            return Err(
                "active OverlayFS checkpoint (delta.img) detected: Commit or Rollback snapshot before exporting .abox"
                    .into(),
            );
        }
    }

    // 2. Journal recovery + offline FITRIM hole-punch so empty blocks take 0 bytes in .abox!
    run_e2fsck(&canon_str)?;
    let _ = offline_trim_ext4_image(&canon_str);

    let (mut img_file, _) = open_confined_vault_image(app_data_dir, &canon_str, false)?;
    let logical_bytes = img_file
        .metadata()
        .map_err(|e| format!("stat image size: {e}"))?
        .len();
    let extents = scan_sparse_extents(&img_file, logical_bytes);

    // 3. Connect inward to App's backup socket & perform mutual auth
    let stream = connect_and_auth_backup_socket(backup_sock_path, expected_app_uid, token)?;
    let zstd_enc = zstd::stream::write::Encoder::new(stream, 3)
        .map_err(|e| format!("zstd encoder init failed: {e}"))?;
    let mut tar_builder = tar::Builder::new(zstd_enc);

    // 4. Stream `rootfs.simg` FIRST while computing exact SHA-256 on the fly
    let (mut agsp_reader, simg_size) = AgspStreamReader::new(&mut img_file, logical_bytes, extents);
    let mut simg_hdr = tar::Header::new_gnu();
    simg_hdr.set_size(simg_size);
    simg_hdr.set_mode(0o644);
    simg_hdr.set_cksum();
    tar_builder
        .append_data(&mut simg_hdr, "rootfs.simg", &mut agsp_reader)
        .map_err(|e| format!("stream rootfs.simg failed: {e}"))?;
    let sha256_hex = agsp_reader.finish_sha256_hex();

    // 5. Append finalized `manifest.json` with SHA-256 digest
    let now_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let (allocated_bytes, _) = file_allocated_and_logical_bytes(&canon_str);
    let manifest = BackupManifest {
        format_version: 1,
        aegisbox_version: env!("CARGO_PKG_VERSION").into(),
        name: name.to_string(),
        distro: distro.to_string(),
        arch: arch.to_string(),
        size_gb,
        block_size: 4096,
        source_page_size: page_size,
        gpu_mode,
        sudo_policy,
        rootfs_logical_bytes: logical_bytes,
        rootfs_allocated_bytes: allocated_bytes,
        rootfs_sha256: sha256_hex,
        created_utc: format!("unix:{now_secs}"),
    };
    let manifest_bytes = serde_json::to_vec_pretty(&manifest)
        .map_err(|e| format!("serialize manifest: {e}"))?;
    let mut man_hdr = tar::Header::new_gnu();
    man_hdr.set_size(manifest_bytes.len() as u64);
    man_hdr.set_mode(0o644);
    man_hdr.set_cksum();
    tar_builder
        .append_data(&mut man_hdr, "manifest.json", manifest_bytes.as_slice())
        .map_err(|e| format!("append manifest.json failed: {e}"))?;

    let zstd_enc = tar_builder
        .into_inner()
        .map_err(|e| format!("finish tar stream failed: {e}"))?;
    let mut stream = zstd_enc
        .finish()
        .map_err(|e| format!("finish zstd stream failed: {e}"))?;
    let _ = stream.flush();
    Ok(manifest)
}

/// Wrapper reader that updates a SHA-256 hasher as bytes are read.
struct HashingReader<R: Read> {
    inner: R,
    hasher: Sha256,
}

impl<R: Read> HashingReader<R> {
    fn new(inner: R) -> Self {
        Self {
            inner,
            hasher: Sha256::new(),
        }
    }

    fn finish_hex(self) -> String {
        self.hasher
            .finalize()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect()
    }
}

impl<R: Read> Read for HashingReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        if n > 0 {
            self.hasher.update(&buf[..n]);
        }
        Ok(n)
    }
}

fn read_u32_le(slice: &[u8]) -> Result<u32, String> {
    let arr: [u8; 4] = slice
        .try_into()
        .map_err(|_| "truncated u32 field in AGSP".to_string())?;
    Ok(u32::from_le_bytes(arr))
}

fn read_u64_le(slice: &[u8]) -> Result<u64, String> {
    let arr: [u8; 8] = slice
        .try_into()
        .map_err(|_| "truncated u64 field in AGSP".to_string())?;
    Ok(u64::from_le_bytes(arr))
}

/// Decode an `AGSP` v1 sparse stream into `dst_file` (preserving sparse holes via seek + ftruncate!),
/// returning `(logical_size, sha256_hex)`.
fn decode_agsp_into_file<R: Read>(
    reader: R,
    dst_file: &mut File,
    check_reserve: bool,
) -> Result<(u64, String), String> {
    let mut hr = HashingReader::new(reader);
    let mut hdr = [0u8; 16];
    hr.read_exact(&mut hdr)
        .map_err(|e| format!("read AGSP header failed: {e}"))?;
    if &hdr[0..4] != AGSP_MAGIC {
        return Err("invalid AGSP magic in rootfs.simg".into());
    }
    let ver = read_u32_le(&hdr[4..8])?;
    if ver != AGSP_VERSION {
        return Err(format!("unsupported AGSP version {ver}"));
    }
    let logical_size = read_u64_le(&hdr[8..16])?;
    if logical_size == 0 || logical_size > MAX_RESTORE_LOGICAL_BYTES || (logical_size % 4096) != 0 {
        return Err(format!("invalid AGSP logical_size {logical_size}"));
    }

    // Truncate to 0 first to punch any prior blocks, then set sparse logical length!
    dst_file
        .set_len(0)
        .and_then(|_| dst_file.set_len(logical_size))
        .map_err(|e| format!("resize target sparse image failed: {e}"))?;

    let mut copy_buf = vec![0u8; 128 * 1024];
    let mut written_since_reserve_check: u64 = 0;
    let mut prev_end: u64 = 0;
    let mut total_written: u64 = 0;
    let mut record_count: u64 = 0;

    loop {
        let mut rec = [0u8; 16];
        hr.read_exact(&mut rec)
            .map_err(|e| format!("read AGSP extent header failed: {e}"))?;
        let offset = read_u64_le(&rec[0..8])?;
        let len = read_u64_le(&rec[8..16])?;
        if offset == AGSP_EOF_SENTINEL && len == 0 {
            break;
        }
        record_count += 1;
        if record_count > AGSP_MAX_EXTENTS {
            return Err("AGSP extent count exceeded safety cap".into());
        }
        // Strictly enforce monotonic non-overlapping extents to block infinite-overwrite flash bombs!
        if offset < prev_end {
            return Err(format!(
                "non-monotonic/overlapping AGSP extent rejected: offset={offset} < prev_end={prev_end}"
            ));
        }
        let end = offset
            .checked_add(len)
            .ok_or_else(|| "AGSP extent offset overflow".to_string())?;
        if end > logical_size || len > AGSP_MAX_CHUNK_BYTES * 4 {
            return Err(format!(
                "AGSP extent out of bounds: offset={offset} len={len} logical={logical_size}"
            ));
        }
        total_written = total_written
            .checked_add(len)
            .ok_or_else(|| "AGSP total_written overflow".to_string())?;
        if total_written > logical_size {
            return Err("AGSP total written bytes exceeded logical_size".into());
        }
        prev_end = end;

        dst_file
            .seek(SeekFrom::Start(offset))
            .map_err(|e| format!("seek target image failed: {e}"))?;
        let mut rem = len;
        while rem > 0 {
            let want = (rem as usize).min(copy_buf.len());
            hr.read_exact(&mut copy_buf[..want])
                .map_err(|e| format!("read AGSP extent payload failed: {e}"))?;
            dst_file
                .write_all(&copy_buf[..want])
                .map_err(|e| format!("write target sparse image failed: {e}"))?;
            rem -= want as u64;
            written_since_reserve_check += want as u64;
            if check_reserve && written_since_reserve_check >= 64 * 1024 * 1024 {
                check_host_data_reserve()?;
                written_since_reserve_check = 0;
            }
        }
    }

    // Fail-closed: reject ANY unhashed trailing bytes after AGSP_EOF_SENTINEL!
    let mut trailing = [0u8; 1];
    let extra = hr
        .read(&mut trailing)
        .map_err(|e| format!("verify AGSP EOF failed: {e}"))?;
    if extra != 0 {
        return Err("unexpected trailing bytes after AGSP EOF sentinel".into());
    }

    dst_file
        .sync_all()
        .map_err(|e| format!("fsync restored image failed: {e}"))?;
    Ok((logical_size, hr.finish_hex()))
}

/// Stream-restore a `.abox` archive from App's reverse-connected `backup_sock_path` into an
/// App-preallocated sparse `rootfs.img` (preserving native App UID + `app_data_file` MCS label).
/// Concurrency invariant: serialized by single-threaded `ipc.rs`.
pub fn import_abox_backup(
    app_data_dir: &str,
    expected_app_uid: u32,
    host_arch: &str,
    image_path: &str,
    backup_sock_path: &str,
    token: &str,
) -> Result<BackupManifest, String> {
    check_host_data_reserve()?;
    let (mut dst_file, canon_path) = open_confined_vault_image(app_data_dir, image_path, true)?;
    let canon_str = canon_path.to_string_lossy().into_owned();
    let stream = connect_and_auth_backup_socket(backup_sock_path, expected_app_uid, token)?;

    let res = (|| -> Result<BackupManifest, String> {
        let mut zstd_dec = zstd::stream::read::Decoder::new(stream)
            .map_err(|e| format!("zstd decoder init failed: {e}"))?;
        // Cap decompression window to 32 MiB (2^25) to block zstd memory-exhaustion bombs
        let _ = zstd_dec.window_log_max(25);
        let mut archive = tar::Archive::new(zstd_dec);

        let mut got_simg: Option<(u64, String)> = None;
        let mut got_manifest: Option<BackupManifest> = None;
        let mut entry_count = 0usize;

        for entry_res in archive.entries().map_err(|e| format!("read .abox tar entries: {e}"))? {
            entry_count += 1;
            if entry_count > 4 {
                return Err("unexpected entry count in .abox archive".into());
            }
            let entry = entry_res.map_err(|e| format!("read .abox tar entry: {e}"))?;
            let path = entry
                .path()
                .map_err(|e| format!("invalid tar entry path: {e}"))?
                .to_string_lossy()
                .trim_start_matches("./")
                .to_string();

            if path == "rootfs.simg" {
                if got_simg.is_some() {
                    return Err("duplicate rootfs.simg in .abox archive".into());
                }
                let (logical, sha) = decode_agsp_into_file(entry, &mut dst_file, true)?;
                got_simg = Some((logical, sha));
            } else if path == "manifest.json" {
                if got_manifest.is_some() {
                    return Err("duplicate manifest.json in .abox archive".into());
                }
                if entry.size() > MAX_MANIFEST_BYTES {
                    return Err("manifest.json exceeds 64 KiB cap".into());
                }
                let mut raw = Vec::new();
                entry
                    .take(MAX_MANIFEST_BYTES + 1)
                    .read_to_end(&mut raw)
                    .map_err(|e| format!("read manifest.json: {e}"))?;
                if raw.len() as u64 > MAX_MANIFEST_BYTES {
                    return Err("manifest.json exceeded 64 KiB cap".into());
                }
                let m: BackupManifest = serde_json::from_slice(&raw)
                    .map_err(|e| format!("parse manifest.json failed: {e}"))?;
                got_manifest = Some(m);
            } else {
                // Fail-Closed immediately on unknown tar entries (blocks hidden 100 GiB CPU-burn junk entries!)
                return Err(format!("unexpected tar entry '{path}' in .abox archive"));
            }
        }

        // Drain remaining tar zero-padding & verify zstd frame checksum cleanly to EOF (prevents App EPIPE!)
        let mut zstd_dec = archive.into_inner();
        let mut drain_buf = [0u8; 4096];
        let mut drained = 0usize;
        loop {
            let n = zstd_dec
                .read(&mut drain_buf)
                .map_err(|e| format!("zstd frame checksum/EOF verification failed: {e}"))?;
            if n == 0 {
                break;
            }
            drained += n;
            if drained > 64 * 1024 {
                return Err("excessive trailing data after tar EOF in .abox archive".into());
            }
        }

        let (logical_bytes, actual_sha) =
            got_simg.ok_or_else(|| "missing rootfs.simg in .abox archive".to_string())?;
        let manifest =
            got_manifest.ok_or_else(|| "missing manifest.json in .abox archive".to_string())?;

        if manifest.format_version != 1 {
            return Err(format!("unsupported .abox format_version {}", manifest.format_version));
        }
        if manifest.block_size != 4096 {
            return Err(format!("unsupported ext4 block_size {}", manifest.block_size));
        }
        if manifest.rootfs_logical_bytes != logical_bytes {
            return Err(format!(
                "manifest logical size mismatch: expected {}, got {}",
                manifest.rootfs_logical_bytes, logical_bytes
            ));
        }
        if !constant_time_eq_bytes(
            actual_sha.as_bytes(),
            manifest.rootfs_sha256.to_ascii_lowercase().as_bytes(),
        ) {
            return Err(format!(
                "SHA-256 verification FAILED (expected {}, got {actual_sha})",
                manifest.rootfs_sha256
            ));
        }
        if !manifest.arch.is_empty() && manifest.arch != host_arch {
            return Err(format!(
                "architecture mismatch: backup is '{}', device kernel is '{host_arch}'",
                manifest.arch
            ));
        }
        Ok(manifest)
    })();

    match res {
        Ok(manifest) => {
            drop(dst_file);
            if let Err(e) = run_e2fsck(&canon_str) {
                if let Ok((f, _)) = open_confined_vault_image(app_data_dir, &canon_str, true) {
                    let _ = f.set_len(0);
                }
                return Err(format!("restored ext4 failed e2fsck: {e}"));
            }
            Ok(manifest)
        }
        Err(e) => {
            // Fail-closed: truncate via already-open O_NOFOLLOW FD (zero TOCTOU reopen!)
            let _ = dst_file.set_len(0);
            let _ = dst_file.sync_all();
            drop(dst_file);
            Err(e)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs::OpenOptions;

    #[test]
    fn agsp_sparse_roundtrip_and_sha256_verify() {
        let dir = std::env::temp_dir().join(format!("aegis_agsp_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let src_path = dir.join("src.img");
        let dst_path = dir.join("dst.img");
        let logical = 2 * 1024 * 1024u64; // 2 MiB sparse

        let mut src = OpenOptions::new()
            .create(true)
            .truncate(true)
            .read(true)
            .write(true)
            .open(&src_path)
            .unwrap();
        src.set_len(logical).unwrap();
        src.seek(SeekFrom::Start(4096)).unwrap();
        src.write_all(b"AEGIS_SPARSE_CHUNK_1").unwrap();
        src.seek(SeekFrom::Start(1024 * 1024)).unwrap();
        src.write_all(b"AEGIS_SPARSE_CHUNK_2").unwrap();
        src.flush().unwrap();

        let extents = vec![(4096, 4096), (1024 * 1024, 4096)];
        let (mut reader, expected_len) = AgspStreamReader::new(&mut src, logical, extents);
        let mut encoded = Vec::new();
        reader.read_to_end(&mut encoded).unwrap();
        assert_eq!(encoded.len() as u64, expected_len);
        let export_sha = reader.finish_sha256_hex();

        let mut dst = OpenOptions::new()
            .create(true)
            .truncate(true)
            .read(true)
            .write(true)
            .open(&dst_path)
            .unwrap();
        let (restored_logical, import_sha) = decode_agsp_into_file(encoded.as_slice(), &mut dst, false).unwrap();
        assert_eq!(restored_logical, logical);
        assert_eq!(export_sha, import_sha);

        let mut b1 = [0u8; 20];
        dst.seek(SeekFrom::Start(4096)).unwrap();
        dst.read_exact(&mut b1).unwrap();
        assert_eq!(&b1, b"AEGIS_SPARSE_CHUNK_1");

        let mut b2 = [0u8; 20];
        dst.seek(SeekFrom::Start(1024 * 1024)).unwrap();
        dst.read_exact(&mut b2).unwrap();
        assert_eq!(&b2, b"AEGIS_SPARSE_CHUNK_2");

        // Verify zero hole in between
        let mut z = [1u8; 16];
        dst.seek(SeekFrom::Start(512 * 1024)).unwrap();
        dst.read_exact(&mut z).unwrap();
        assert_eq!(z, [0u8; 16]);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn agsp_rejects_corrupt_magic_and_out_of_bounds() {
        let dir = std::env::temp_dir().join(format!("aegis_agsp_bad_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let dst_path = dir.join("bad.img");
        let mut dst = OpenOptions::new()
            .create(true)
            .truncate(true)
            .read(true)
            .write(true)
            .open(&dst_path)
            .unwrap();

        let bad_magic = b"NOPE\x01\x00\x00\x00\x00\x10\x00\x00\x00\x00\x00\x00";
        assert!(decode_agsp_into_file(&bad_magic[..], &mut dst, false).is_err());

        // Out-of-bounds extent
        let mut oob = Vec::new();
        oob.extend_from_slice(b"AGSP");
        oob.extend_from_slice(&1u32.to_le_bytes());
        oob.extend_from_slice(&4096u64.to_le_bytes());
        oob.extend_from_slice(&4096u64.to_le_bytes()); // offset == logical_size
        oob.extend_from_slice(&16u64.to_le_bytes());
        assert!(decode_agsp_into_file(oob.as_slice(), &mut dst, false).is_err());

        // Overlapping / non-monotonic overwrite bomb MUST be rejected!
        let mut overlap = Vec::new();
        overlap.extend_from_slice(b"AGSP");
        overlap.extend_from_slice(&1u32.to_le_bytes());
        overlap.extend_from_slice(&8192u64.to_le_bytes());
        overlap.extend_from_slice(&0u64.to_le_bytes());
        overlap.extend_from_slice(&4u64.to_le_bytes());
        overlap.extend_from_slice(b"AAAA");
        overlap.extend_from_slice(&0u64.to_le_bytes()); // overlaps prev_end=4!
        overlap.extend_from_slice(&4u64.to_le_bytes());
        overlap.extend_from_slice(b"BBBB");
        overlap.extend_from_slice(&AGSP_EOF_SENTINEL.to_le_bytes());
        overlap.extend_from_slice(&0u64.to_le_bytes());
        assert!(decode_agsp_into_file(overlap.as_slice(), &mut dst, false).is_err());

        // Unhashed trailing bytes after AGSP EOF sentinel MUST be rejected!
        let mut trailing = Vec::new();
        trailing.extend_from_slice(b"AGSP");
        trailing.extend_from_slice(&1u32.to_le_bytes());
        trailing.extend_from_slice(&4096u64.to_le_bytes());
        trailing.extend_from_slice(&AGSP_EOF_SENTINEL.to_le_bytes());
        trailing.extend_from_slice(&0u64.to_le_bytes());
        trailing.extend_from_slice(b"TRAILING_JUNK");
        assert!(decode_agsp_into_file(trailing.as_slice(), &mut dst, false).is_err());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn agsp_rejects_unaligned_or_zero_logical_size_and_supports_all_hole_image() {
        let dir = std::env::temp_dir().join(format!("aegis_agsp_hole_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let dst_path = dir.join("hole.img");
        let mut dst = OpenOptions::new()
            .create(true)
            .truncate(true)
            .read(true)
            .write(true)
            .open(&dst_path)
            .unwrap();

        // Zero logical size & unaligned (not multiple of 4096) rejected
        for bad_size in [0u64, 1024, 4097, MAX_RESTORE_LOGICAL_BYTES + 4096] {
            let mut pkt = Vec::new();
            pkt.extend_from_slice(b"AGSP");
            pkt.extend_from_slice(&1u32.to_le_bytes());
            pkt.extend_from_slice(&bad_size.to_le_bytes());
            pkt.extend_from_slice(&AGSP_EOF_SENTINEL.to_le_bytes());
            pkt.extend_from_slice(&0u64.to_le_bytes());
            assert!(decode_agsp_into_file(pkt.as_slice(), &mut dst, false).is_err());
        }

        // Valid all-hole 64 KiB image (0 extents)
        let mut all_hole = Vec::new();
        all_hole.extend_from_slice(b"AGSP");
        all_hole.extend_from_slice(&1u32.to_le_bytes());
        all_hole.extend_from_slice(&(64 * 1024u64).to_le_bytes());
        all_hole.extend_from_slice(&AGSP_EOF_SENTINEL.to_le_bytes());
        all_hole.extend_from_slice(&0u64.to_le_bytes());
        let (sz, sha) = decode_agsp_into_file(all_hole.as_slice(), &mut dst, false).unwrap();
        assert_eq!(sz, 64 * 1024);
        assert_eq!(sha.len(), 64);

        let _ = fs::remove_dir_all(&dir);
    }
}
