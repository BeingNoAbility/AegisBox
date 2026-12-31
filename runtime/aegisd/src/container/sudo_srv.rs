//! Non-SUID `aegis-sudo` socket server (`/run/aegis/sudo.sock`):
//! blocking `poll(-1)` + wake pipe (zero idle CPU wakeups), `SO_PEERCRED` + cgroup membership check,
//! constant-time optional token check, server-side env allowlist, and bounded concurrency slot guard.
//! Interactive foreground PTY execution is delegated to `sudo_pty`.

use aegis_proto::{SudoPolicy, SudoProxyRequest, SudoProxyResponse};
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::net::{UnixListener, UnixStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::sys::{kill, lock_or_recover, read_fd, waitpid_status};
use crate::trust::sanitize_sudo_env;
use crate::unix_util::{constant_time_eq, get_peer_cred, recv_3_fds};

use super::sudo_pty::serve_sudo_pty_session;
use super::{ContainerRuntime, SpawnHandle, MAX_CONCURRENT_SUDO, MAX_SUDO_REQ_BYTES};

pub(super) struct SlotGuard(Arc<AtomicUsize>);
impl Drop for SlotGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

pub(super) fn try_acquire_limited_slot(
    counter: &Arc<AtomicUsize>,
    max: usize,
) -> Option<SlotGuard> {
    let mut cur = counter.load(Ordering::Acquire);
    loop {
        if cur >= max {
            return None;
        }
        match counter.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(SlotGuard(Arc::clone(counter))),
            Err(v) => cur = v,
        }
    }
}

/// Serve container-internal `/run/aegis/sudo.sock` using blocking `poll(-1)` + wake pipe.
pub(super) fn serve_sudo_socket(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    expected_uid: u32,
    listener: UnixListener,
    stop: Arc<AtomicBool>,
    wake_rd: Option<fs::File>,
) {
    let inflight_counter = {
        let guard = lock_or_recover(&rt.instances);
        guard
            .get(&inst_id)
            .map(|i| Arc::clone(&i.sudo_inflight))
            .unwrap_or_else(|| Arc::new(AtomicUsize::new(0)))
    };

    let lfd = listener.as_raw_fd();
    let wfd = wake_rd.as_ref().map(|f| f.as_raw_fd()).unwrap_or(-1);

    while !stop.load(Ordering::Relaxed) {
        if wfd >= 0 {
            let mut pfds = [
                libc::pollfd {
                    fd: lfd,
                    events: libc::POLLIN,
                    revents: 0,
                },
                libc::pollfd {
                    fd: wfd,
                    events: libc::POLLIN,
                    revents: 0,
                },
            ];
            // SAFETY: `pfds` is a valid 2-element stack array of initialized `libc::pollfd` structs
            // watching the live listener and wake-pipe read FDs.
            let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, -1) };
            if stop.load(Ordering::Relaxed) || rc < 0 {
                if rc < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                break;
            }
            if (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                break;
            }
            if (pfds[0].revents & libc::POLLIN) == 0 {
                continue;
            }
        }
        match listener.accept() {
            Ok((mut stream, _)) => {
                let _ = stream.set_nonblocking(false);
                let Some(slot) = try_acquire_limited_slot(&inflight_counter, MAX_CONCURRENT_SUDO)
                else {
                    let _ = stream.set_write_timeout(Some(Duration::from_millis(200)));
                    send_sudo_resp(
                        &mut stream,
                        &SudoProxyResponse {
                            ok: false,
                            exit_code: 1,
                            error: Some("too many concurrent sudo requests".into()),
                        },
                    );
                    continue;
                };
                let rt_c = Arc::clone(&rt);
                let _ = thread::Builder::new()
                    .name(format!("sudo-w-{inst_id}"))
                    .spawn(move || handle_sudo_client(rt_c, inst_id, expected_uid, stream, slot));
            }
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                if wfd < 0 {
                    thread::sleep(Duration::from_millis(50));
                }
            }
            Err(_) => {
                if stop.load(Ordering::Relaxed) {
                    break;
                }
                thread::sleep(Duration::from_millis(50));
            }
        }
    }
    drop(wake_rd);
}

pub(super) fn send_sudo_resp(stream: &mut UnixStream, resp: &SudoProxyResponse) {
    if let Ok(mut s) = serde_json::to_string(resp) {
        s.push('\n');
        let _ = stream.write_all(s.as_bytes());
        let _ = stream.flush();
    }
    let _ = stream.shutdown(std::net::Shutdown::Write);
}

fn own_received_fds(fds: [RawFd; 3]) -> [OwnedFd; 3] {
    // SAFETY: `recv_3_fds` verifies all 3 returned descriptors are `>= 0` and freshly installed
    // distinct FDs owned exclusively by this process via `SCM_RIGHTS` (`MSG_CMSG_CLOEXEC`).
    unsafe {
        [
            OwnedFd::from_raw_fd(fds[0]),
            OwnedFd::from_raw_fd(fds[1]),
            OwnedFd::from_raw_fd(fds[2]),
        ]
    }
}

pub(super) fn recv_nonblock(fd: BorrowedFd<'_>, buf: &mut [u8]) -> isize {
    // SAFETY: `fd` is a valid borrowed socket FD and `buf` provides `buf.len()` writable bytes.
    unsafe {
        libc::recv(
            fd.as_raw_fd(),
            buf.as_mut_ptr().cast::<libc::c_void>(),
            buf.len(),
            libc::MSG_DONTWAIT,
        )
    }
}

fn drain_unread_client_bytes(stream: &UnixStream) {
    let mut junk = [0u8; 2048];
    for _ in 0..32 {
        let n = recv_nonblock(stream.as_fd(), &mut junk);
        if n <= 0 {
            break;
        }
    }
}

fn handle_sudo_client(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    expected_uid: u32,
    mut stream: UnixStream,
    _slot: SlotGuard,
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    let (sudo_policy, sudo_token, leader_pid) = {
        let guard = lock_or_recover(&rt.instances);
        let Some(inst) = guard.get(&inst_id) else {
            return;
        };
        (inst.sudo_policy, inst.sudo_token.clone(), inst.leader_pid)
    };

    let peer = match get_peer_cred(stream.as_raw_fd()) {
        Ok(c) => c,
        Err(e) => {
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(format!("SO_PEERCRED failed: {e}")),
                },
            );
            return;
        }
    };
    let in_container = rt.cgroups.list_pids(inst_id).contains(&peer.pid);
    if !in_container || (peer.uid != expected_uid && peer.uid != 0) {
        send_sudo_resp(
            &mut stream,
            &SudoProxyResponse {
                ok: false,
                exit_code: 1,
                error: Some(format!(
                    "SO_PEERCRED rejected: pid={} uid={} in_container={}",
                    peer.pid, peer.uid, in_container
                )),
            },
        );
        return;
    }

    if sudo_policy == SudoPolicy::Disabled {
        let _ = stream.set_read_timeout(Some(Duration::from_millis(200)));
        if let Ok(raw_fds) = recv_3_fds(stream.as_raw_fd()) {
            drop(own_received_fds(raw_fds));
        }
        send_sudo_resp(
            &mut stream,
            &SudoProxyResponse {
                ok: false,
                exit_code: 1,
                error: Some(
                    "sudo elevation is disabled for this host. Enable it in AegisBox -> Host Details -> Elevation (sudo)."
                        .into(),
                ),
            },
        );
        drain_unread_client_bytes(&stream);
        return;
    }

    let fds = match recv_3_fds(stream.as_raw_fd()) {
        Ok(raw) => own_received_fds(raw),
        Err(e) => {
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(format!("recv_3_fds failed: {e}")),
                },
            );
            return;
        }
    };

    let reader_sock = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = BufReader::new(reader_sock).take(MAX_SUDO_REQ_BYTES);
    let mut line = String::new();
    match reader.read_line(&mut line) {
        Ok(0) | Err(_) => return,
        Ok(n) if (n as u64) >= MAX_SUDO_REQ_BYTES && !line.ends_with('\n') => {
            drop(fds);
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some("sudo request exceeds 64 KiB limit".into()),
                },
            );
            return;
        }
        Ok(_) => {}
    }
    let pre_buf: Vec<u8> = reader.into_inner().buffer().to_vec();

    let req: SudoProxyRequest = match serde_json::from_str(line.trim()) {
        Ok(r) => r,
        Err(e) => {
            drop(fds);
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(format!("invalid sudo request: {e}")),
                },
            );
            return;
        }
    };

    if req.argv.is_empty() || req.argv.len() > 256 || req.argv[0].is_empty() {
        drop(fds);
        send_sudo_resp(
            &mut stream,
            &SudoProxyResponse {
                ok: false,
                exit_code: 2,
                error: Some("invalid or empty argv".into()),
            },
        );
        return;
    }

    if sudo_policy == SudoPolicy::RequireToken {
        let authorized = match (sudo_token.as_deref(), req.token.as_deref()) {
            (Some(exp), Some(got)) if !exp.is_empty() => constant_time_eq(exp, got),
            _ => false,
        };
        if !authorized {
            drop(fds);
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(
                        "sudo elevation denied: invalid or missing authorization token (usage: AEGIS_SUDO_TOKEN=<token> sudo <cmd>). You can manage this policy in AegisBox -> Host Details -> Elevation (sudo)."
                            .into(),
                    ),
                },
            );
            return;
        }
    }

    let safe_env = sanitize_sudo_env(&req.env);

    if req.use_pty {
        serve_sudo_pty_session(&rt, inst_id, leader_pid, &req, &safe_env, fds, pre_buf, &mut stream);
        return;
    }

    let buffered_sigint = pre_buf.contains(&0x03);
    let raw_fds = [fds[0].as_raw_fd(), fds[1].as_raw_fd(), fds[2].as_raw_fd()];
    let spawn_res = rt.spawn_in_container(
        inst_id,
        true, // Lane B (UID 0)!
        &req.argv,
        &req.cwd,
        &safe_env,
        raw_fds,
        false,
    );
    drop(fds);

    let resp = match spawn_res {
        Ok(handle) => {
            if buffered_sigint {
                send_lane_b_signal(handle.pid, libc::SIGINT);
            }
            let code = wait_sudo_child_with_signals(handle, &stream);
            SudoProxyResponse {
                ok: true,
                exit_code: code,
                error: None,
            }
        }
        Err(e) => SudoProxyResponse {
            ok: false,
            exit_code: 126,
            error: Some(e),
        },
    };

    send_sudo_resp(&mut stream, &resp);
}

pub(super) fn send_lane_b_signal(pid: i32, sig: libc::c_int) {
    if pid <= 1 {
        return;
    }
    if kill(-pid, sig).is_err() {
        let _ = kill(pid, sig);
    }
}

fn status_to_exit_code(status: libc::c_int) -> i32 {
    if libc::WIFEXITED(status) {
        libc::WEXITSTATUS(status)
    } else if libc::WIFSIGNALED(status) {
        128 + libc::WTERMSIG(status)
    } else {
        1
    }
}

pub(super) fn read_wait_fd_exit_code(wfd: RawFd) -> i32 {
    if wfd < 0 {
        return 1;
    }
    // SAFETY: Caller transfers exclusive ownership of the wait-pipe FD from `SpawnHandle`.
    let wfd = unsafe { OwnedFd::from_raw_fd(wfd) };
    let mut buf = [0u8; 4];
    let mut off = 0usize;
    while off < 4 {
        match read_fd(wfd.as_fd(), &mut buf[off..]) {
            Ok(0) => break,
            Ok(n) => off += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    drop(wfd);
    if off == 4 {
        i32::from_ne_bytes(buf)
    } else {
        1
    }
}

pub(super) fn try_reap_child(pid: i32, wait_fd: &mut Option<RawFd>) -> Option<i32> {
    if let Some(wfd) = *wait_fd {
        let mut pfd = libc::pollfd {
            fd: wfd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid 1-element stack `libc::pollfd` polling the live wait-pipe FD.
        let rc = unsafe { libc::poll(&mut pfd, 1, 0) };
        if rc > 0 && (pfd.revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            *wait_fd = None;
            return Some(read_wait_fd_exit_code(wfd));
        }
        None
    } else {
        match waitpid_status(pid, libc::WNOHANG) {
            Ok((wr, st)) if wr == pid => Some(status_to_exit_code(st)),
            Ok(_) => None,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => None,
            Err(_) => Some(1),
        }
    }
}

pub(super) fn wait_bounded_reap(pid: i32, wait_fd: &mut Option<RawFd>, max_ms: u64) -> Option<i32> {
    let deadline = Instant::now() + Duration::from_millis(max_ms);
    loop {
        if let Some(code) = try_reap_child(pid, wait_fd) {
            return Some(code);
        }
        if Instant::now() >= deadline {
            return None;
        }
        thread::sleep(Duration::from_millis(15));
    }
}

fn wait_sudo_child_with_signals(handle: SpawnHandle, stream: &UnixStream) -> i32 {
    let pid = handle.pid;
    let mut wait_fd = handle.wait_fd;
    let sfd = stream.as_raw_fd();
    let mut client_disconnected = false;
    let mut rx = [0u8; 64];

    loop {
        if let Some(code) = try_reap_child(pid, &mut wait_fd) {
            return code;
        }

        let mut pfds = [
            libc::pollfd {
                fd: sfd,
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: wait_fd.unwrap_or(-1),
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        let nfds: libc::nfds_t = if wait_fd.is_some() { 2 } else { 1 };
        // SAFETY: `pfds` has 2 initialized `libc::pollfd` entries and `nfds` is 1 or 2 (`<= pfds.len()`).
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), nfds, 30) };

        if rc > 0 {
            if wait_fd.is_some()
                && (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0
            {
                if let Some(wfd) = wait_fd.take() {
                    return read_wait_fd_exit_code(wfd);
                }
            }

            let rev = pfds[0].revents;
            if (rev & libc::POLLIN) != 0 {
                let n = recv_nonblock(stream.as_fd(), &mut rx);
                if n > 0 {
                    for &b in &rx[..n as usize] {
                        if b == 0x03 {
                            send_lane_b_signal(pid, libc::SIGINT);
                        }
                    }
                } else if n == 0 {
                    client_disconnected = true;
                }
            } else if (rev & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
                client_disconnected = true;
            }
        }

        if client_disconnected {
            send_lane_b_signal(pid, libc::SIGINT);
            if let Some(code) = wait_bounded_reap(pid, &mut wait_fd, 150) {
                return code;
            }
            send_lane_b_signal(pid, libc::SIGTERM);
            if let Some(code) = wait_bounded_reap(pid, &mut wait_fd, 150) {
                return code;
            }
            send_lane_b_signal(pid, libc::SIGKILL);
            return SpawnHandle { pid, wait_fd }.wait_exit_code();
        }
    }
}
