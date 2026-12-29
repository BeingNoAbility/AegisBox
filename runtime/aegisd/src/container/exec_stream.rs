//! Non-blocking reverse-connected streaming command execution (`ControlRequest::ExecStream`).
//! - Unblocks `ctrl.sock` in `< 5ms` so long-running package installs never stall telemetry, PTY, or Stop.
//! - Enforces `SO_PEERCRED` + mutual 256-bit token authentication on an App-owned `0600` socket inside `cache/run/`.
//! - Runs child in an isolated `setsid()` session/PGID; closing the socket from App triggers graceful
//!   `SIGTERM` (4s grace for `dpkg`/`pacman` atomic commits) followed by `SIGKILL` to `-pgid`.

use aegis_proto::{EXEC_STREAM_MSG_EXIT, EXEC_STREAM_MSG_STDERR, EXEC_STREAM_MSG_STDOUT};
use std::collections::HashSet;
use std::ffi::CString;
use std::fs;
use std::io::{Read, Write};
use std::os::unix::io::{AsRawFd, RawFd};
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crate::unix_util::{verify_peer_uid, zeroize_string};

use super::{ContainerRuntime, SpawnHandle};

const CANCEL_GRACE_MS: u64 = 4000;

struct ExclusiveTaskGuard {
    set: Arc<Mutex<HashSet<u32>>>,
    id: u32,
}

impl Drop for ExclusiveTaskGuard {
    fn drop(&mut self) {
        self.set.lock().unwrap().remove(&self.id);
    }
}

fn validate_confined_stream_sock(app_data_dir: &str, raw_path: &str) -> Result<PathBuf, String> {
    let run_root = PathBuf::from(app_data_dir).join("cache/run");
    let run_canon =
        fs::canonicalize(&run_root).map_err(|e| format!("canonicalize cache/run failed: {e}"))?;
    let sock_p = Path::new(raw_path);
    let parent = sock_p
        .parent()
        .ok_or_else(|| "invalid stream_socket_path".to_string())?;
    let parent_canon = fs::canonicalize(parent)
        .map_err(|e| format!("canonicalize stream_socket_path parent failed: {e}"))?;
    if !parent_canon.starts_with(&run_canon) {
        return Err(format!(
            "stream_socket_path {} escapes {}",
            raw_path,
            run_canon.display()
        ));
    }
    let fname = sock_p
        .file_name()
        .and_then(|n| n.to_str())
        .filter(|n| !n.is_empty() && !n.contains('/') && *n != "." && *n != "..")
        .ok_or_else(|| "invalid stream_socket_path filename".to_string())?;
    Ok(parent_canon.join(fname))
}

fn send_frame(sock: &mut UnixStream, msg_type: u8, payload: &[u8]) -> bool {
    let mut hdr = [0u8; 5];
    hdr[0] = msg_type;
    hdr[1..5].copy_from_slice(&(payload.len() as u32).to_be_bytes());
    sock.write_all(&hdr).is_ok() && (payload.is_empty() || sock.write_all(payload).is_ok())
}

fn send_exit_frame(sock: &mut UnixStream, exit_code: i32) {
    let payload = exit_code.to_be_bytes();
    let _ = send_frame(sock, EXEC_STREAM_MSG_EXIT, &payload);
    let _ = sock.flush();
}

fn set_nonblocking(fd: RawFd) {
    unsafe {
        let flags = libc::fcntl(fd, libc::F_GETFL);
        if flags >= 0 {
            let _ = libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
    }
}

fn try_wait_exit_nonblocking(handle: &mut SpawnHandle) -> Option<i32> {
    if let Some(wfd) = handle.wait_fd {
        let mut pfd = libc::pollfd {
            fd: wfd,
            events: libc::POLLIN,
            revents: 0,
        };
        let prc = unsafe { libc::poll(&mut pfd, 1, 0) };
        if prc > 0 && (pfd.revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            let mut buf = [0u8; 4];
            let mut off = 0;
            while off < 4 {
                let n = unsafe {
                    libc::read(
                        wfd,
                        buf[off..].as_mut_ptr() as *mut libc::c_void,
                        4 - off,
                    )
                };
                if n <= 0 {
                    break;
                }
                off += n as usize;
            }
            unsafe {
                libc::close(wfd);
            }
            handle.wait_fd = None;
            return Some(if off == 4 {
                i32::from_ne_bytes(buf)
            } else {
                1
            });
        }
        None
    } else {
        let mut st: libc::c_int = 0;
        let r = unsafe { libc::waitpid(handle.pid, &mut st, libc::WNOHANG) };
        if r == handle.pid {
            let code = if libc::WIFEXITED(st) {
                libc::WEXITSTATUS(st)
            } else if libc::WIFSIGNALED(st) {
                128 + libc::WTERMSIG(st)
            } else {
                1
            };
            Some(code)
        } else if r < 0 {
            Some(1)
        } else {
            None
        }
    }
}

fn pgid_is_empty(pid: i32) -> bool {
    if pid <= 1 {
        return true;
    }
    let r = unsafe { libc::kill(-pid, 0) };
    r == -1 && std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
}

fn cancel_and_reap(mut handle: SpawnHandle) {
    let pid = handle.pid;
    let mut leader_reaped = false;
    if pid > 1 {
        unsafe {
            let _ = libc::kill(-pid, libc::SIGTERM);
            let _ = libc::kill(pid, libc::SIGTERM);
        }
        let deadline = Instant::now() + Duration::from_millis(CANCEL_GRACE_MS);
        while Instant::now() < deadline {
            if !leader_reaped && try_wait_exit_nonblocking(&mut handle).is_some() {
                leader_reaped = true;
            }
            if leader_reaped && pgid_is_empty(pid) {
                return;
            }
            thread::sleep(Duration::from_millis(50));
        }
        // Escalate: notify Tier-2 PID_NS wrapper via SIGUSR1 (-> SIGKILL -target) before killing -pid/pid
        unsafe {
            let _ = libc::kill(pid, libc::SIGUSR1);
        }
        thread::sleep(Duration::from_millis(50));
        unsafe {
            let _ = libc::kill(-pid, libc::SIGKILL);
            let _ = libc::kill(pid, libc::SIGKILL);
        }
        let kill_deadline = Instant::now() + Duration::from_millis(500);
        while Instant::now() < kill_deadline {
            if !leader_reaped && try_wait_exit_nonblocking(&mut handle).is_some() {
                leader_reaped = true;
            }
            if leader_reaped && pgid_is_empty(pid) {
                return;
            }
            thread::sleep(Duration::from_millis(25));
        }
    }
    if !leader_reaped {
        let _ = handle.wait_exit_code();
    }
}

fn pump_exec_stream(
    mut sock: UnixStream,
    mut out_fd: RawFd,
    mut err_fd: RawFd,
    handle: SpawnHandle,
    _exclusive_guard: Option<ExclusiveTaskGuard>,
) {
    let _ = sock.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = sock.set_write_timeout(Some(Duration::from_secs(5)));
    set_nonblocking(out_fd);
    set_nonblocking(err_fd);

    let sock_fd = sock.as_raw_fd();
    let mut buf = [0u8; 4096];
    let mut peer_closed = false;

    while !peer_closed && (out_fd >= 0 || err_fd >= 0) {
        let mut pfds = [
            libc::pollfd {
                fd: sock_fd,
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: out_fd,
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: err_fd,
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 3, 250) };
        if rc < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            peer_closed = true;
            break;
        }
        if rc == 0 {
            continue;
        }

        // Check if App closed stream socket (cancel signal!)
        if (pfds[0].revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
            peer_closed = true;
            break;
        }
        if (pfds[0].revents & libc::POLLIN) != 0 {
            let mut peek_b = [0u8; 16];
            let n = unsafe {
                libc::recv(
                    sock_fd,
                    peek_b.as_mut_ptr() as *mut libc::c_void,
                    peek_b.len(),
                    libc::MSG_DONTWAIT,
                )
            };
            if n == 0 || (n < 0 && std::io::Error::last_os_error().raw_os_error() != Some(libc::EAGAIN)) {
                peer_closed = true;
                break;
            }
        }

        // Drain stdout pipe
        if out_fd >= 0 && (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            loop {
                let n = unsafe { libc::read(out_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
                if n > 0 {
                    if !send_frame(&mut sock, EXEC_STREAM_MSG_STDOUT, &buf[..n as usize]) {
                        peer_closed = true;
                        break;
                    }
                } else if n == 0 {
                    unsafe {
                        libc::close(out_fd);
                    }
                    out_fd = -1;
                    break;
                } else {
                    let err = std::io::Error::last_os_error().raw_os_error();
                    if err == Some(libc::EINTR) {
                        continue;
                    }
                    if err != Some(libc::EAGAIN) && err != Some(libc::EWOULDBLOCK) {
                        unsafe {
                            libc::close(out_fd);
                        }
                        out_fd = -1;
                    }
                    break;
                }
            }
        }

        if peer_closed {
            break;
        }

        // Drain stderr pipe
        if err_fd >= 0 && (pfds[2].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            loop {
                let n = unsafe { libc::read(err_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
                if n > 0 {
                    if !send_frame(&mut sock, EXEC_STREAM_MSG_STDERR, &buf[..n as usize]) {
                        peer_closed = true;
                        break;
                    }
                } else if n == 0 {
                    unsafe {
                        libc::close(err_fd);
                    }
                    err_fd = -1;
                    break;
                } else {
                    let err = std::io::Error::last_os_error().raw_os_error();
                    if err == Some(libc::EINTR) {
                        continue;
                    }
                    if err != Some(libc::EAGAIN) && err != Some(libc::EWOULDBLOCK) {
                        unsafe {
                            libc::close(err_fd);
                        }
                        err_fd = -1;
                    }
                    break;
                }
            }
        }
    }

    if out_fd >= 0 {
        unsafe {
            libc::close(out_fd);
        }
    }
    if err_fd >= 0 {
        unsafe {
            libc::close(err_fd);
        }
    }

    if peer_closed {
        cancel_and_reap(handle);
    } else {
        let code = handle.wait_exit_code();
        send_exit_frame(&mut sock, code);
    }
}

impl ContainerRuntime {
    /// Non-blocking streaming command execution over an App-owned `0600` reverse-connect Unix socket.
    #[allow(clippy::too_many_arguments)]
    pub fn exec_stream(
        self: &Arc<Self>,
        id: u32,
        lane_b: bool,
        argv: Vec<String>,
        cwd: Option<String>,
        stream_socket_path: String,
        mut token: String,
        exclusive: bool,
    ) -> Result<(), String> {
        if argv.is_empty() || argv[0].is_empty() {
            zeroize_string(&mut token);
            return Err("empty argv".into());
        }
        if token.len() != 64 || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
            zeroize_string(&mut token);
            return Err("invalid exec_stream token (must be 64-char hex)".into());
        }
        let safe_sock = match validate_confined_stream_sock(&self.app_data_dir, &stream_socket_path) {
            Ok(p) => p,
            Err(e) => {
                zeroize_string(&mut token);
                return Err(e);
            }
        };

        let exclusive_guard = if exclusive {
            let mut active = self.active_exclusive_tasks.lock().unwrap();
            if active.contains(&id) {
                zeroize_string(&mut token);
                return Err(format!(
                    "TASK_BUSY: another exclusive maintenance task is already running on instance {id}"
                ));
            }
            active.insert(id);
            Some(ExclusiveTaskGuard {
                set: Arc::clone(&self.active_exclusive_tasks),
                id,
            })
        } else {
            None
        };

        // Connect inward to App's 0600 reverse socket and verify SO_PEERCRED + mutual 256-bit token
        let mut sock = match UnixStream::connect(&safe_sock) {
            Ok(s) => s,
            Err(e) => {
                zeroize_string(&mut token);
                return Err(format!(
                    "reverse-connect exec_stream socket {} failed: {e}",
                    safe_sock.display()
                ));
            }
        };
        if let Err(e) = verify_peer_uid(sock.as_raw_fd(), self.expected_app_uid) {
            zeroize_string(&mut token);
            return Err(e);
        }
        let _ = sock.set_read_timeout(Some(Duration::from_secs(3)));
        let _ = sock.set_write_timeout(Some(Duration::from_secs(3)));
        let auth_res = (|| -> Result<(), String> {
            let mut line = Vec::with_capacity(65);
            line.extend_from_slice(token.as_bytes());
            line.push(b'\n');
            let wr = sock
                .write_all(&line)
                .map_err(|e| format!("exec_stream send token failed: {e}"));
            for b in &mut line {
                unsafe {
                    std::ptr::write_volatile(b, 0);
                }
            }
            std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
            wr?;
            let mut ack = [0u8; 3];
            sock.read_exact(&mut ack)
                .map_err(|e| format!("exec_stream read auth ack failed: {e}"))?;
            if &ack != b"OK\n" {
                return Err("exec_stream mutual auth rejected by App".into());
            }
            Ok(())
        })();
        zeroize_string(&mut token);
        auth_res?;

        // Prepare pipes and spawn child in isolated setsid() session/PGID
        let mut out_pipe = [0i32; 2];
        let mut err_pipe = [0i32; 2];
        let devnull_c = CString::new("/dev/null").unwrap();
        let devnull_fd = unsafe { libc::open(devnull_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
        if devnull_fd < 0
            || unsafe { libc::pipe2(out_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
            || unsafe { libc::pipe2(err_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
        {
            if devnull_fd >= 0 {
                unsafe {
                    libc::close(devnull_fd);
                }
            }
            return Err("exec_stream pipe creation failed".into());
        }

        let spawn_res = self.spawn_in_container(
            id,
            lane_b,
            &argv,
            cwd.as_deref().unwrap_or("/"),
            &[],
            [devnull_fd, out_pipe[1], err_pipe[1]],
            false,
        );
        unsafe {
            libc::close(devnull_fd);
            libc::close(out_pipe[1]);
            libc::close(err_pipe[1]);
        }

        let handle = match spawn_res {
            Ok(h) => h,
            Err(e) => {
                unsafe {
                    libc::close(out_pipe[0]);
                    libc::close(err_pipe[0]);
                }
                return Err(e);
            }
        };

        let _ = thread::Builder::new()
            .name(format!("exec-stream-{id}"))
            .spawn(move || {
                pump_exec_stream(sock, out_pipe[0], err_pipe[0], handle, exclusive_guard);
            });

        Ok(())
    }
}
