//! Hardened Guest -> Host Exchange operations (`list_exchange_files`, `export_exchange_file`).
//! - NEVER reads guest directories or files as root: always forks into container `mnt` NS and drops
//!   permanently to `lane_a_uid` (`UID 60000+id`).
//! - Strict `O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC` + `fstatat(AT_SYMLINK_NOFOLLOW)` + `S_ISREG` checks.
//! - Zero temp files in `/data`, zero root FDs passed to App: streams 64 KiB chunks directly over
//!   App-owned `0600` reverse-connect `AF_UNIX` with `SO_PEERCRED` + mutual 64-byte token auth.

use aegis_proto::{ExchangeExportResult, ExchangeFileEntry, InstanceState};
use std::ffi::{CStr, CString};
use std::fs;
use std::io::{self, Read, Write};
use std::os::unix::io::{AsRawFd, RawFd};
use std::os::unix::net::UnixStream;
use std::path::{Component, Path, PathBuf};
use std::time::Duration;

use crate::caps::{close_fds_from, drop_to_lane_a};
use crate::unix_util::{
    constant_time_eq_bytes, verify_peer_uid, volatile_zeroize_bytes, write_all_fd, zeroize_string,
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

/// Iterate an already-open `O_DIRECTORY | O_NOFOLLOW` `dir_fd`, returning ONLY regular non-hidden
/// files (`S_ISREG`, `!name.starts_with('.')`), sorted by `modified_epoch_secs` desc then `name` asc,
/// capped at 256 entries. Does NOT close `dir_fd`.
pub(crate) fn list_exchange_dir_fd(dir_fd: RawFd) -> Result<Vec<ExchangeFileEntry>, String> {
    let dup_fd = unsafe { libc::fcntl(dir_fd, libc::F_DUPFD_CLOEXEC, 3) };
    if dup_fd < 0 {
        return Err(format!(
            "dup exchange dir_fd failed: {}",
            io::Error::last_os_error()
        ));
    }
    let dirp = unsafe { libc::fdopendir(dup_fd) };
    if dirp.is_null() {
        let err = io::Error::last_os_error();
        unsafe {
            libc::close(dup_fd);
        }
        return Err(format!("fdopendir failed: {err}"));
    }

    let mut entries = Vec::new();
    let mut scanned = 0usize;
    loop {
        let ent = unsafe { libc::readdir(dirp) };
        if ent.is_null() {
            break;
        }
        scanned += 1;
        if scanned > EXCHANGE_LIST_SCAN_CAP {
            break;
        }
        let c_name = unsafe { CStr::from_ptr((*ent).d_name.as_ptr()) };
        let Ok(name) = c_name.to_str() else {
            continue;
        };
        if name.is_empty() || name.starts_with('.') {
            continue;
        }
        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        if unsafe { libc::fstatat(dir_fd, c_name.as_ptr(), &mut st, libc::AT_SYMLINK_NOFOLLOW) }
            != 0
        {
            continue;
        }
        if (st.st_mode & libc::S_IFMT) != libc::S_IFREG {
            continue;
        }
        entries.push(ExchangeFileEntry {
            name: name.to_string(),
            size_bytes: st.st_size.max(0) as u64,
            modified_epoch_secs: st.st_mtime as i64,
        });
    }
    unsafe {
        libc::closedir(dirp);
    }

    entries.sort_by(|a, b| {
        b.modified_epoch_secs
            .cmp(&a.modified_epoch_secs)
            .then_with(|| a.name.cmp(&b.name))
    });
    entries.truncate(EXCHANGE_LIST_MAX_ENTRIES);
    Ok(entries)
}

/// Open `filename_c` under `ex_dir_fd` with `O_RDONLY | O_NOFOLLOW | O_CLOEXEC`, verify `S_ISREG`,
/// and stream in 64 KiB chunks directly to `sock_fd`. Returns total bytes streamed.
pub(crate) fn stream_exchange_file_from_dir_fd(
    ex_dir_fd: RawFd,
    filename_c: &CStr,
    sock_fd: RawFd,
) -> Result<u64, String> {
    let file_fd = unsafe {
        libc::openat(
            ex_dir_fd,
            filename_c.as_ptr(),
            libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if file_fd < 0 {
        return Err(format!(
            "open Exchange file (O_NOFOLLOW) rejected: {}",
            io::Error::last_os_error()
        ));
    }

    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    if unsafe { libc::fstat(file_fd, &mut st) } != 0 {
        let err = io::Error::last_os_error();
        unsafe {
            libc::close(file_fd);
        }
        return Err(format!("fstat Exchange file failed: {err}"));
    }
    if (st.st_mode & libc::S_IFMT) != libc::S_IFREG {
        unsafe {
            libc::close(file_fd);
        }
        return Err("Exchange target is not a regular file".into());
    }

    let mut buf = [0u8; 65536];
    let mut total: u64 = 0;
    loop {
        let n = unsafe { libc::read(file_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
        if n < 0 {
            let err = io::Error::last_os_error();
            if err.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            unsafe {
                libc::close(file_fd);
            }
            return Err(format!("read Exchange file failed: {err}"));
        }
        if n == 0 {
            break;
        }
        let chunk = &buf[..n as usize];
        if let Err(e) = write_all_fd(sock_fd, chunk) {
            unsafe {
                libc::close(file_fd);
            }
            return Err(format!("stream Exchange file to socket failed: {e}"));
        }
        total = total.saturating_add(n as u64);
    }
    unsafe {
        libc::close(file_fd);
    }
    Ok(total)
}

fn open_exchange_dir_in_guest() -> Result<Option<RawFd>, String> {
    let home_c = CString::new("/home/aegis").unwrap();
    let home_fd = unsafe {
        libc::open(
            home_c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if home_fd < 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::ENOENT) {
            return Ok(None);
        }
        return Err(format!("open /home/aegis failed: {err}"));
    }

    let ex_c = CString::new("Exchange").unwrap();
    let ex_fd = unsafe {
        libc::openat(
            home_fd,
            ex_c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    unsafe {
        libc::close(home_fd);
    }
    if ex_fd < 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::ENOENT) {
            return Ok(None);
        }
        return Err(format!(
            "open /home/aegis/Exchange (O_NOFOLLOW) rejected: {err}"
        ));
    }
    Ok(Some(ex_fd))
}

impl ContainerRuntime {
    /// List regular non-hidden files inside running container's `/home/aegis/Exchange/` as `lane_a_uid`.
    pub fn list_exchange_files(&self, id: u32) -> Result<Vec<ExchangeFileEntry>, String> {
        let (leader_pid, lane_a_uid) = {
            let guard = self.instances.lock().unwrap();
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.state == InstanceState::Frozen {
                return Err(FROZEN_EXCHANGE_ERR.into());
            }
            (inst.leader_pid, inst.lane_a_uid)
        };

        let mut p = [0i32; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return Err("pipe2 failed".into());
        }
        let cpid = unsafe { libc::fork() };
        if cpid < 0 {
            unsafe {
                libc::close(p[0]);
                libc::close(p[1]);
            }
            return Err("fork list_exchange_files failed".into());
        }
        if cpid == 0 {
            let p_tmp = unsafe { libc::fcntl(p[1], libc::F_DUPFD_CLOEXEC, 20) };
            if p_tmp < 0 {
                unsafe {
                    libc::_exit(1);
                }
            }
            unsafe {
                let _ = libc::dup2(p_tmp, 3);
            }
            close_fds_from(4);
            let pipe_wr: RawFd = 3;
            let res = (|| -> Result<Vec<ExchangeFileEntry>, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                drop_to_lane_a(lane_a_uid, &[lane_a_uid])?;
                let Some(ex_fd) = open_exchange_dir_in_guest()? else {
                    return Ok(Vec::new());
                };
                let files = list_exchange_dir_fd(ex_fd);
                unsafe {
                    libc::close(ex_fd);
                }
                files
            })();
            let msg = match res {
                Ok(files) => match serde_json::to_string(&files) {
                    Ok(j) => format!("OK:{j}"),
                    Err(e) => format!("ERR:encode exchange list: {e}"),
                },
                Err(e) => format!("ERR:{e}"),
            };
            let _ = write_all_fd(pipe_wr, msg.as_bytes());
            unsafe {
                libc::close(pipe_wr);
                libc::_exit(0);
            }
        }

        unsafe {
            libc::close(p[1]);
        }
        let mut out = Vec::new();
        let mut buf = [0u8; 4096];
        loop {
            let n = unsafe { libc::read(p[0], buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n > 0 {
                let take = (n as usize).min(EXCHANGE_LIST_PIPE_CAP.saturating_sub(out.len()));
                out.extend_from_slice(&buf[..take]);
                if out.len() >= EXCHANGE_LIST_PIPE_CAP {
                    break;
                }
            } else if n == 0 {
                break;
            } else if io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            } else {
                break;
            }
        }
        unsafe {
            libc::close(p[0]);
            let mut st: libc::c_int = 0;
            while libc::waitpid(cpid, &mut st, 0) < 0 {
                if io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
                    break;
                }
            }
        }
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
            let guard = self.instances.lock().unwrap();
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
        let mut p = [0i32; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return Err("pipe2 failed".into());
        }
        let sock_raw_fd = stream.as_raw_fd();

        let cpid = unsafe { libc::fork() };
        if cpid < 0 {
            unsafe {
                libc::close(p[0]);
                libc::close(p[1]);
            }
            return Err("fork export_exchange_file failed".into());
        }

        if cpid == 0 {
            let s_tmp = unsafe { libc::fcntl(sock_raw_fd, libc::F_DUPFD_CLOEXEC, 20) };
            let p_tmp = unsafe { libc::fcntl(p[1], libc::F_DUPFD_CLOEXEC, 21) };
            if s_tmp < 0 || p_tmp < 0 {
                unsafe {
                    libc::_exit(1);
                }
            }
            unsafe {
                let _ = libc::dup2(s_tmp, 3);
                let _ = libc::dup2(p_tmp, 4);
            }
            close_fds_from(5);
            let sock_fd: RawFd = 3;
            let pipe_wr: RawFd = 4;

            let res = (|| -> Result<u64, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                drop_to_lane_a(lane_a_uid, &[lane_a_uid])?;
                let Some(ex_fd) = open_exchange_dir_in_guest()? else {
                    return Err("Exchange directory does not exist".into());
                };
                let bytes = stream_exchange_file_from_dir_fd(ex_fd, &filename_c, sock_fd);
                unsafe {
                    libc::close(ex_fd);
                }
                bytes
            })();

            unsafe {
                libc::close(sock_fd);
            }
            let msg = match res {
                Ok(n) => format!("OK:{n}"),
                Err(e) => format!("ERR:{e}"),
            };
            let _ = write_all_fd(pipe_wr, msg.as_bytes());
            unsafe {
                libc::close(pipe_wr);
                libc::_exit(0);
            }
        }

        // Parent closes its socket copy immediately so child EOF terminates App's reader cleanly!
        drop(stream);
        unsafe {
            libc::close(p[1]);
        }
        let mut out = Vec::new();
        let mut buf = [0u8; 512];
        loop {
            let n = unsafe { libc::read(p[0], buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n > 0 {
                let take = (n as usize).min(512usize.saturating_sub(out.len()));
                out.extend_from_slice(&buf[..take]);
                if out.len() >= 512 {
                    break;
                }
            } else if n == 0 {
                break;
            } else if io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            } else {
                break;
            }
        }
        unsafe {
            libc::close(p[0]);
            let mut st: libc::c_int = 0;
            while libc::waitpid(cpid, &mut st, 0) < 0 {
                if io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
                    break;
                }
            }
        }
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
