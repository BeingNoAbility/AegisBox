//! Non-SUID `aegis-sudo` socket server (`/run/aegis/sudo.sock`):
//! blocking `poll(-1)` + wake pipe (zero idle CPU wakeups), `SO_PEERCRED` + cgroup membership check,
//! constant-time optional token check, server-side env allowlist, and bounded concurrency slot guard.

use aegis_proto::{SudoPolicy, SudoProxyRequest, SudoProxyResponse};
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::os::unix::io::AsRawFd;
use std::os::unix::net::{UnixListener, UnixStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::trust::sanitize_sudo_env;
use crate::unix_util::{constant_time_eq, get_peer_cred, recv_3_fds};

use super::{ContainerRuntime, MAX_CONCURRENT_SUDO, MAX_SUDO_REQ_BYTES};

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
        let guard = rt.instances.lock().unwrap();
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

fn send_sudo_resp(stream: &mut UnixStream, resp: &SudoProxyResponse) {
    if let Ok(mut s) = serde_json::to_string(resp) {
        s.push('\n');
        let _ = stream.write_all(s.as_bytes());
        let _ = stream.flush();
    }
    let _ = stream.shutdown(std::net::Shutdown::Write);
}

fn drain_unread_client_bytes(stream: &UnixStream) {
    let fd = stream.as_raw_fd();
    let mut junk = [0u8; 2048];
    for _ in 0..32 {
        let n = unsafe {
            libc::recv(
                fd,
                junk.as_mut_ptr() as *mut libc::c_void,
                junk.len(),
                libc::MSG_DONTWAIT,
            )
        };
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

    let (sudo_policy, sudo_token) = {
        let guard = rt.instances.lock().unwrap();
        let Some(inst) = guard.get(&inst_id) else {
            return;
        };
        (inst.sudo_policy, inst.sudo_token.clone())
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
        if let Ok(fds) = recv_3_fds(stream.as_raw_fd()) {
            for fd in fds {
                unsafe {
                    libc::close(fd);
                }
            }
        }
        send_sudo_resp(
            &mut stream,
            &SudoProxyResponse {
                ok: false,
                exit_code: 1,
                error: Some("sudo elevation disabled by instance policy".into()),
            },
        );
        drain_unread_client_bytes(&stream);
        return;
    }

    let fds = match recv_3_fds(stream.as_raw_fd()) {
        Ok(f) => f,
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
        Err(_) => {
            for fd in fds {
                unsafe {
                    libc::close(fd);
                }
            }
            return;
        }
    };
    let mut reader = BufReader::new(reader_sock).take(MAX_SUDO_REQ_BYTES);
    let mut line = String::new();
    match reader.read_line(&mut line) {
        Ok(0) | Err(_) => {
            for fd in fds {
                unsafe {
                    libc::close(fd);
                }
            }
            return;
        }
        Ok(n) if (n as u64) >= MAX_SUDO_REQ_BYTES && !line.ends_with('\n') => {
            for fd in fds {
                unsafe {
                    libc::close(fd);
                }
            }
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

    let req: SudoProxyRequest = match serde_json::from_str(line.trim()) {
        Ok(r) => r,
        Err(e) => {
            for fd in fds {
                unsafe {
                    libc::close(fd);
                }
            }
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
        for fd in fds {
            unsafe {
                libc::close(fd);
            }
        }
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
            for fd in fds {
                unsafe {
                    libc::close(fd);
                }
            }
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(
                        "sudo elevation denied: invalid or missing authorization token (usage: AEGIS_SUDO_TOKEN=<token> sudo <cmd>)"
                            .into(),
                    ),
                },
            );
            return;
        }
    }

    let safe_env = sanitize_sudo_env(&req.env);
    let spawn_res = rt.spawn_in_container(
        inst_id,
        true, // Lane B (UID 0)!
        &req.argv,
        &req.cwd,
        &safe_env,
        fds,
        false,
    );
    for fd in fds {
        unsafe {
            libc::close(fd);
        }
    }

    let resp = match spawn_res {
        Ok(handle) => {
            let code = handle.wait_exit_code();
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
