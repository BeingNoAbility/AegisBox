//! Hardened Guest -> Host Exchange operations (`list_exchange_files`, `export_exchange_file`).
//! - NEVER reads guest directories or files as root: always forks into container `mnt` NS and drops
//!   permanently to `lane_a_uid` (`UID 8000+id`).
//! - Strict `O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC` + `fstatat(AT_SYMLINK_NOFOLLOW)` + `S_ISREG` checks.
//! - Zero temp files in `/data`, zero root FDs passed to App: streams 64 KiB chunks directly over
//!   App-owned `0600` reverse-connect `AF_UNIX` with `SO_PEERCRED` + mutual 64-byte token auth.

use aegis_proto::{ExchangeExportResult, ExchangeFileEntry, InstanceState};
use std::ffi::{CStr, CString};
use std::fs;
use std::io::{self, Read, Write};
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, IntoRawFd, OwnedFd, RawFd};
use std::os::unix::net::UnixStream;
use std::path::{Component, Path, PathBuf};
use std::time::Duration;

use crate::caps::{close_fds_from, drop_to_lane_a};
use crate::sys::{
    dup2_raw, fstat, fstatat_nofollow, lock_or_recover, open_cloexec, openat_cloexec,
    pipe2_cloexec, read_fd, waitpid_status, write_all_fd,
};
use crate::unix_util::{
    constant_time_eq_bytes, verify_peer_uid, volatile_zeroize_bytes, zeroize_string,
};

use super::mounts::enter_ns;
use super::ContainerRuntime;

const EXCHANGE_LIST_MAX_ENTRIES: usize = 256;
const EXCHANGE_LIST_SCAN_CAP: usize = 8192;
const EXCHANGE_LIST_PIPE_CAP: usize = 512 * 1024;
const EXCHANGE_EXPORT_TIMEOUT_SECS: u64 = 60;
const FROZEN_EXCHANGE_ERR: &str =
    "INSTANCE_FROZEN: instance is paused/frozen; resume before accessing Exchange";

/// Strictly validate a single-segment Exchange guest filename:
/// non-empty, `<= 255` bytes, no `/`, no `\0`, and never `.` or `..`.
pub(crate) fn validate_exchange_guest_filename(name: &str) -> Result<(), String> {
    if name.is_empty() || name.len() > 255 {
        return Err("invalid guest_filename: must be 1..=255 bytes".into());
    }
    if name == "." || name == ".." || name.contains('/') || name.contains('\0') {
        return Err("invalid guest_filename: must be a single path segment without '/' or NUL".into());
    }
    Ok(())
}

const MAX_EXCHANGE_IMPORT_FILENAME_BYTES: usize = 240;
const MAX_EXCHANGE_IMPORT_EXT_BYTES: usize = 32;
const COMPOUND_EXTENSIONS: &[&str] = &[".tar.gz", ".tar.xz", ".tar.bz2", ".tar.zst", ".tar.lz4"];

fn is_disallowed_exchange_char(c: char) -> bool {
    c.is_control()
        || matches!(
            c,
            '\u{200E}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}'
        )
}

fn truncate_utf8_bytes(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

fn split_exchange_stem_and_ext(name: &str) -> (&str, &str) {
    for &ce in COMPOUND_EXTENSIONS {
        if name.len() > ce.len() {
            let split = name.len() - ce.len();
            if name.is_char_boundary(split) && name[split..].eq_ignore_ascii_case(ce) {
                return (&name[..split], &name[split..]);
            }
        }
    }
    if let Some(dot) = name.rfind('.') {
        if dot > 0 {
            let ext = &name[dot..];
            if ext.len() >= 2
                && ext.len() <= MAX_EXCHANGE_IMPORT_EXT_BYTES
                && !ext.chars().any(char::is_whitespace)
            {
                return (&name[..dot], ext);
            }
        }
    }
    (name, "")
}

/// Sanitize a host-supplied filename before writing it into `/home/aegis/Exchange/`:
/// - Preserves valid UTF-8 filenames (CJK, spaces, etc.) aligned with `validate_exchange_guest_filename`.
/// - Extracts only the last non-empty segment after splitting on `/` and `\`.
/// - Strips control characters (`char::is_control`) and Unicode BiDi override/isolate controls.
/// - Trims whitespace and leading `.` (blocking `.bashrc`, `.`, `..`).
/// - Enforces a `<= 240`-byte UTF-8 cap (`< Linux NAME_MAX 255`), truncating cleanly on UTF-8
///   char boundaries while preserving valid extensions (`<= 32` UTF-8 bytes).
pub(crate) fn sanitize_exchange_import_filename(raw: &str) -> Result<String, String> {
    let last_segment = raw
        .split(['/', '\\'])
        .rfind(|s| !s.is_empty())
        .ok_or_else(|| "invalid guest filename".to_string())?;

    let filtered: String = last_segment
        .chars()
        .filter(|&c| !is_disallowed_exchange_char(c))
        .collect();

    let cleaned = filtered
        .trim_start_matches(|c: char| c == '.' || c.is_whitespace())
        .trim_end();

    if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
        return Err("invalid guest filename".into());
    }

    let result = if cleaned.len() <= MAX_EXCHANGE_IMPORT_FILENAME_BYTES {
        cleaned.to_string()
    } else {
        let (stem, ext) = split_exchange_stem_and_ext(cleaned);
        let max_stem_bytes = MAX_EXCHANGE_IMPORT_FILENAME_BYTES.saturating_sub(ext.len());
        let raw_trunc = truncate_utf8_bytes(stem, max_stem_bytes);
        let trimmed = raw_trunc.trim_end();
        let trunc_stem = if trimmed.is_empty() { raw_trunc } else { trimmed };
        let combined = format!("{trunc_stem}{ext}");
        let final_clean = combined
            .trim_start_matches(|c: char| c == '.' || c.is_whitespace())
            .trim_end();
        truncate_utf8_bytes(final_clean, MAX_EXCHANGE_IMPORT_FILENAME_BYTES).to_string()
    };

    if result.is_empty()
        || result == "."
        || result == ".."
        || result.len() > MAX_EXCHANGE_IMPORT_FILENAME_BYTES
        || result.contains('/')
        || result.contains('\0')
    {
        return Err("invalid guest filename".into());
    }
    Ok(result)
}

/// Strictly confine `export_sock_path` inside `{app_data_dir}/cache/run/` with zero `..` segments
/// and canonical parent verification (blocks symlink escapes out of `cache/run/`).
pub(crate) fn validate_confined_export_sock_path(
    app_data_dir: &str,
    raw_path: &str,
) -> Result<PathBuf, String> {
    if raw_path.is_empty() || raw_path.contains('\0') {
        return Err("invalid export_sock_path".into());
    }
    let prefix = format!("{}/cache/run/", app_data_dir.trim_end_matches('/'));
    if !raw_path.starts_with(&prefix) {
        return Err(format!(
            "export_sock_path {raw_path} must start with {prefix}"
        ));
    }
    let sock_p = Path::new(raw_path);
    if sock_p
        .components()
        .any(|c| matches!(c, Component::ParentDir))
    {
        return Err("export_sock_path must not contain '..'".into());
    }
    let run_root = PathBuf::from(app_data_dir).join("cache/run");
    let run_canon =
        fs::canonicalize(&run_root).map_err(|e| format!("canonicalize cache/run failed: {e}"))?;
    let parent = sock_p
        .parent()
        .ok_or_else(|| "invalid export_sock_path parent".to_string())?;
    let parent_canon = fs::canonicalize(parent)
        .map_err(|e| format!("canonicalize export_sock_path parent failed: {e}"))?;
    if !parent_canon.starts_with(&run_canon) {
        return Err(format!(
            "export_sock_path {} escapes {}",
            raw_path,
            run_canon.display()
        ));
    }
    let fname = sock_p
        .file_name()
        .and_then(|n| n.to_str())
        .filter(|n| !n.is_empty() && !n.contains('/') && *n != "." && *n != "..")
        .ok_or_else(|| "invalid export_sock_path filename".to_string())?;
    Ok(parent_canon.join(fname))
}

struct DirGuard(*mut libc::DIR);

impl Drop for DirGuard {
    fn drop(&mut self) {
        // SAFETY: `self.0` is a valid non-null `DIR*` returned by `fdopendir` and exclusively owned by `DirGuard`.
        unsafe {
            libc::closedir(self.0);
        }
    }
}

fn dup_fd_cloexec_from(fd: RawFd, min_fd: libc::c_int) -> io::Result<OwnedFd> {
    // SAFETY: `F_DUPFD_CLOEXEC` duplicates `fd` to the lowest descriptor `>= min_fd` atomically
    // with `FD_CLOEXEC`; invalid `fd` returns `-1` with `EBADF`.
    let raw = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, min_fd) };
    if raw < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `fcntl(F_DUPFD_CLOEXEC)` succeeded and returned a newly created, exclusively owned FD.
    Ok(unsafe { OwnedFd::from_raw_fd(raw) })
}

fn read_pipe_bounded(fd: BorrowedFd<'_>, cap: usize) -> Vec<u8> {
    let mut out = Vec::new();
    let mut buf = [0u8; 4096];
    while out.len() < cap {
        let to_read = buf.len().min(cap - out.len());
        match read_fd(fd, &mut buf[..to_read]) {
            Ok(0) => break,
            Ok(n) => out.extend_from_slice(&buf[..n]),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    out
}

fn reap_child_eintr(cpid: libc::pid_t) {
    loop {
        match waitpid_status(cpid, 0) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            _ => break,
        }
    }
}

/// Iterate an already-open `O_DIRECTORY | O_NOFOLLOW` `dir_fd`, returning ONLY regular non-hidden
/// files (`S_ISREG`, `!name.starts_with('.')`), sorted by `modified_epoch_secs` desc then `name` asc,
/// capped at 256 entries. Does NOT close `dir_fd`.
pub(crate) fn list_exchange_dir_fd(dir_fd: RawFd) -> Result<Vec<ExchangeFileEntry>, String> {
    if dir_fd < 0 {
        return Err("invalid exchange dir_fd".into());
    }
    // SAFETY: Caller passes a valid open directory FD live for the duration of this call;
    // `dir_fd` is never closed here (`fdopendir` operates on a duplicated FD).
    let dir_bfd = unsafe { BorrowedFd::borrow_raw(dir_fd) };
    let dup_fd =
        dup_fd_cloexec_from(dir_fd, 3).map_err(|e| format!("dup exchange dir_fd failed: {e}"))?;
    // SAFETY: `dup_fd` is a valid open directory FD; `fdopendir` assumes ownership only on a
    // non-null return, so `into_raw_fd()` is deferred until non-null is confirmed.
    let dirp = unsafe { libc::fdopendir(dup_fd.as_raw_fd()) };
    if dirp.is_null() {
        return Err(format!("fdopendir failed: {}", io::Error::last_os_error()));
    }
    let _ = dup_fd.into_raw_fd();
    let dir = DirGuard(dirp);

    let mut entries = Vec::new();
    let mut scanned = 0usize;
    loop {
        // SAFETY: `dir.0` is a valid open `DIR*` accessed exclusively by this thread.
        let ent = unsafe { libc::readdir(dir.0) };
        if ent.is_null() {
            break;
        }
        scanned += 1;
        if scanned > EXCHANGE_LIST_SCAN_CAP {
            break;
        }
        // SAFETY: `ent` is non-null from `readdir` and valid until the next `readdir`/`closedir`;
        // `d_name` is a kernel-provided NUL-terminated C string inside `dirent`.
        let c_name = unsafe { CStr::from_ptr((*ent).d_name.as_ptr()) };
        let Ok(name) = c_name.to_str() else {
            continue;
        };
        if name.is_empty() || name.starts_with('.') {
            continue;
        }
        let Ok(st) = fstatat_nofollow(dir_bfd, c_name) else {
            continue;
        };
        if (st.st_mode & libc::S_IFMT) != libc::S_IFREG {
            continue;
        }
        entries.push(ExchangeFileEntry {
            name: name.to_string(),
            size_bytes: st.st_size.max(0) as u64,
            modified_epoch_secs: st.st_mtime,
        });
    }
    drop(dir);

    entries.sort_by(|a, b| {
        b.modified_epoch_secs
            .cmp(&a.modified_epoch_secs)
            .then_with(|| a.name.cmp(&b.name))
    });
    entries.truncate(EXCHANGE_LIST_MAX_ENTRIES);
    Ok(entries)
}

fn stream_exchange_file(
    ex_dir: BorrowedFd<'_>,
    filename_c: &CStr,
    sock: BorrowedFd<'_>,
) -> Result<u64, String> {
    let file_fd = openat_cloexec(ex_dir, filename_c, libc::O_RDONLY | libc::O_NOFOLLOW, 0)
        .map_err(|e| format!("open Exchange file (O_NOFOLLOW) rejected: {e}"))?;

    let st = fstat(file_fd.as_fd()).map_err(|e| format!("fstat Exchange file failed: {e}"))?;
    if (st.st_mode & libc::S_IFMT) != libc::S_IFREG {
        return Err("Exchange target is not a regular file".into());
    }

    let mut buf = [0u8; 65536];
    let mut total: u64 = 0;
    loop {
        match read_fd(file_fd.as_fd(), &mut buf) {
            Ok(0) => break,
            Ok(n) => {
                write_all_fd(sock, &buf[..n])
                    .map_err(|e| format!("stream Exchange file to socket failed: {e}"))?;
                total = total.saturating_add(n as u64);
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(format!("read Exchange file failed: {e}")),
        }
    }
    Ok(total)
}

/// Open `filename_c` under `ex_dir_fd` with `O_RDONLY | O_NOFOLLOW | O_CLOEXEC`, verify `S_ISREG`,
/// and stream in 64 KiB chunks directly to `sock_fd`. Returns total bytes streamed.
#[cfg(test)]
pub(crate) fn stream_exchange_file_from_dir_fd(
    ex_dir_fd: RawFd,
    filename_c: &CStr,
    sock_fd: RawFd,
) -> Result<u64, String> {
    if ex_dir_fd < 0 || sock_fd < 0 {
        return Err("invalid exchange descriptor".into());
    }
    // SAFETY: Caller guarantees `ex_dir_fd` and `sock_fd` are live open descriptors for the
    // duration of this call; neither descriptor is closed here.
    let (ex_dir, sock) = unsafe {
        (
            BorrowedFd::borrow_raw(ex_dir_fd),
            BorrowedFd::borrow_raw(sock_fd),
        )
    };
    stream_exchange_file(ex_dir, filename_c, sock)
}

fn open_exchange_dir_in_guest() -> Result<Option<OwnedFd>, String> {
    let home_fd = match open_cloexec(
        c"/home/aegis",
        libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
        0,
    ) {
        Ok(fd) => fd,
        Err(e) if e.raw_os_error() == Some(libc::ENOENT) => return Ok(None),
        Err(e) => return Err(format!("open /home/aegis failed: {e}")),
    };

    let ex_fd = match openat_cloexec(
        home_fd.as_fd(),
        c"Exchange",
        libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
        0,
    ) {
        Ok(fd) => fd,
        Err(e) if e.raw_os_error() == Some(libc::ENOENT) => return Ok(None),
        Err(e) => return Err(format!("open /home/aegis/Exchange (O_NOFOLLOW) rejected: {e}")),
    };
    Ok(Some(ex_fd))
}

impl ContainerRuntime {
    /// List regular non-hidden files inside running container's `/home/aegis/Exchange/` as `lane_a_uid`.
    pub fn list_exchange_files(&self, id: u32) -> Result<Vec<ExchangeFileEntry>, String> {
        let (leader_pid, lane_a_uid) = {
            let guard = lock_or_recover(&self.instances);
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.state == InstanceState::Frozen {
                return Err(FROZEN_EXCHANGE_ERR.into());
            }
            (inst.leader_pid, inst.lane_a_uid)
        };

        let (p_rd, p_wr) = pipe2_cloexec().map_err(|_| "pipe2 failed".to_string())?;
        // SAFETY: Short-lived helper fork to enter the container's mount NS and permanently drop
        // privileges to `lane_a_uid`; the child closes inherited FDs and terminates via `_exit`.
        let cpid = unsafe { libc::fork() };
        if cpid < 0 {
            return Err("fork list_exchange_files failed".into());
        }
        if cpid == 0 {
            let p_wr_raw = p_wr.into_raw_fd();
            // Released before `close_fds_from(4)` so child never double-closes the parent's `OwnedFd`.
            let _ = p_rd.into_raw_fd();
            let Ok(p_tmp) = dup_fd_cloexec_from(p_wr_raw, 20) else {
                // SAFETY: Immediate child termination after post-fork FD duplication failure.
                unsafe {
                    libc::_exit(1);
                }
            };
            if dup2_raw(p_tmp.into_raw_fd(), 3).is_err() {
                // SAFETY: Immediate child termination after post-fork `dup2` failure.
                unsafe {
                    libc::_exit(1);
                }
            }
            close_fds_from(4);
            // SAFETY: FD 3 was just populated by `dup2_raw` and all FDs >= 4 were closed;
            // the child exclusively owns FD 3.
            let pipe_wr = unsafe { OwnedFd::from_raw_fd(3) };
            let res = (|| -> Result<Vec<ExchangeFileEntry>, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                drop_to_lane_a(lane_a_uid, &[lane_a_uid])?;
                let Some(ex_fd) = open_exchange_dir_in_guest()? else {
                    return Ok(Vec::new());
                };
                list_exchange_dir_fd(ex_fd.as_raw_fd())
            })();
            let msg = match res {
                Ok(files) => match serde_json::to_string(&files) {
                    Ok(j) => format!("OK:{j}"),
                    Err(e) => format!("ERR:encode exchange list: {e}"),
                },
                Err(e) => format!("ERR:{e}"),
            };
            let _ = write_all_fd(pipe_wr.as_fd(), msg.as_bytes());
            drop(pipe_wr);
            // SAFETY: Post-fork helper child terminates directly via `_exit` without running parent destructors.
            unsafe {
                libc::_exit(0);
            }
        }

        drop(p_wr);
        let out = read_pipe_bounded(p_rd.as_fd(), EXCHANGE_LIST_PIPE_CAP);
        drop(p_rd);
        reap_child_eintr(cpid);
        let s = String::from_utf8_lossy(&out);
        if let Some(json) = s.strip_prefix("OK:") {
            serde_json::from_str::<Vec<ExchangeFileEntry>>(json)
                .map_err(|e| format!("decode exchange list failed: {e}"))
        } else {
            Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
        }
    }

    /// Stream a single file from `/home/aegis/Exchange/<guest_filename>` directly to App's `0600`
    /// reverse-connect `export_sock_path` (matching `export_abox_backup` 64-byte mutual token handshake).
    pub fn export_exchange_file(
        &self,
        id: u32,
        guest_filename: &str,
        export_sock_path: &str,
        mut token: String,
    ) -> Result<ExchangeExportResult, String> {
        let res = self.export_exchange_file_inner(id, guest_filename, export_sock_path, &token);
        zeroize_string(&mut token);
        res
    }

    fn export_exchange_file_inner(
        &self,
        id: u32,
        guest_filename: &str,
        export_sock_path: &str,
        token: &str,
    ) -> Result<ExchangeExportResult, String> {
        validate_exchange_guest_filename(guest_filename)?;
        if token.len() != 64 {
            return Err("invalid exchange export session token length".into());
        }
        let safe_sock = validate_confined_export_sock_path(&self.app_data_dir, export_sock_path)?;

        let (leader_pid, lane_a_uid) = {
            let guard = lock_or_recover(&self.instances);
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.state == InstanceState::Frozen {
                return Err(FROZEN_EXCHANGE_ERR.into());
            }
            (inst.leader_pid, inst.lane_a_uid)
        };

        // Reverse-connect inward + SO_PEERCRED == app_uid + exact 64-byte mutual token handshake
        let mut stream = UnixStream::connect(&safe_sock).map_err(|e| {
            format!(
                "connect exchange export socket {} failed: {e}",
                safe_sock.display()
            )
        })?;
        let timeout = Some(Duration::from_secs(EXCHANGE_EXPORT_TIMEOUT_SECS));
        let _ = stream.set_read_timeout(timeout);
        let _ = stream.set_write_timeout(timeout);
        verify_peer_uid(stream.as_raw_fd(), self.expected_app_uid)?;

        stream
            .write_all(token.as_bytes())
            .map_err(|e| format!("write exchange export token failed: {e}"))?;
        stream
            .flush()
            .map_err(|e| format!("flush exchange export token failed: {e}"))?;

        let mut peer_tok = [0u8; 64];
        let read_res = stream.read_exact(&mut peer_tok);
        let matched = read_res.is_ok() && constant_time_eq_bytes(&peer_tok, token.as_bytes());
        volatile_zeroize_bytes(&mut peer_tok);
        if let Err(e) = read_res {
            return Err(format!("read peer exchange export token failed: {e}"));
        }
        if !matched {
            return Err("mutual exchange export token verification failed".into());
        }

        let filename_c = CString::new(guest_filename)
            .map_err(|_| "invalid NUL in guest_filename".to_string())?;
        let (p_rd, p_wr) = pipe2_cloexec().map_err(|_| "pipe2 failed".to_string())?;
        let sock_raw_fd = stream.as_raw_fd();

        // SAFETY: Short-lived helper fork to enter the container's mount NS and stream the file
        // permanently dropped to `lane_a_uid`; the child closes inherited FDs and exits via `_exit`.
        let cpid = unsafe { libc::fork() };
        if cpid < 0 {
            return Err("fork export_exchange_file failed".into());
        }

        if cpid == 0 {
            let p_wr_raw = p_wr.into_raw_fd();
            // Released before `close_fds_from(5)` so child never double-closes parent's FDs.
            let _ = p_rd.into_raw_fd();
            let Ok(s_tmp) = dup_fd_cloexec_from(sock_raw_fd, 20) else {
                // SAFETY: Immediate child termination after post-fork socket duplication failure.
                unsafe {
                    libc::_exit(1);
                }
            };
            let Ok(p_tmp) = dup_fd_cloexec_from(p_wr_raw, 21) else {
                // SAFETY: Immediate child termination after post-fork pipe duplication failure.
                unsafe {
                    libc::_exit(1);
                }
            };
            if dup2_raw(s_tmp.into_raw_fd(), 3).is_err()
                || dup2_raw(p_tmp.into_raw_fd(), 4).is_err()
            {
                // SAFETY: Immediate child termination after post-fork `dup2` failure.
                unsafe {
                    libc::_exit(1);
                }
            }
            close_fds_from(5);
            // SAFETY: FDs 3 and 4 were just populated by `dup2_raw` and all FDs >= 5 were closed;
            // the child exclusively owns both descriptors.
            let (sock_fd, pipe_wr) = unsafe { (OwnedFd::from_raw_fd(3), OwnedFd::from_raw_fd(4)) };

            let res = (|| -> Result<u64, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                drop_to_lane_a(lane_a_uid, &[lane_a_uid])?;
                let Some(ex_fd) = open_exchange_dir_in_guest()? else {
                    return Err("Exchange directory does not exist".into());
                };
                stream_exchange_file(ex_fd.as_fd(), &filename_c, sock_fd.as_fd())
            })();

            drop(sock_fd);
            let msg = match res {
                Ok(n) => format!("OK:{n}"),
                Err(e) => format!("ERR:{e}"),
            };
            let _ = write_all_fd(pipe_wr.as_fd(), msg.as_bytes());
            drop(pipe_wr);
            // SAFETY: Post-fork helper child terminates directly via `_exit` without running parent destructors.
            unsafe {
                libc::_exit(0);
            }
        }

        // Parent closes its socket copy immediately so child EOF terminates App's reader cleanly!
        drop(stream);
        drop(p_wr);
        let out = read_pipe_bounded(p_rd.as_fd(), 512);
        drop(p_rd);
        reap_child_eintr(cpid);
        let s = String::from_utf8_lossy(&out).to_string();
        if let Some(num_str) = s.strip_prefix("OK:") {
            let bytes_exported = num_str
                .trim()
                .parse::<u64>()
                .map_err(|e| format!("parse bytes_exported failed: {e}"))?;
            Ok(ExchangeExportResult {
                guest_filename: guest_filename.to_string(),
                bytes_exported,
            })
        } else {
            Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
        }
    }
}
