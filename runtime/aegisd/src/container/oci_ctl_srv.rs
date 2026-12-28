//! Strictly opt-in desktop `/run/aegis/host/oci-ctl.sock` CLI server (`aegis-oci`):
//! blocking `poll(-1)` + wake pipe, `SO_PEERCRED` + cgroup check + constant-time token check,
//! and strict action allowlist (`ps`, `inspect`, `health`, `logs`, `stop`, `restart`).

use aegis_proto::{
    InstanceState, InstanceSummary, OciCtlRequest, OciCtlResponse, OciHealthStatus,
    OciPortProtocol,
};
use std::ffi::CString;
use std::fs;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::io::{AsRawFd, FromRawFd};
use std::os::unix::net::{UnixListener, UnixStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::unix_util::{constant_time_eq, get_peer_cred, zeroize_string};

use super::sudo_srv::{try_acquire_limited_slot, SlotGuard};
use super::{
    ContainerRuntime, MAX_CONCURRENT_OCI_CTL, MAX_OCI_CTL_LOG_BYTES, MAX_OCI_CTL_REQ_BYTES,
};

pub(super) fn serve_oci_ctl_socket(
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
            .map(|i| Arc::clone(&i.oci_ctl_inflight))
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
                let Some(slot) = try_acquire_limited_slot(&inflight_counter, MAX_CONCURRENT_OCI_CTL)
                else {
                    send_oci_ctl_resp(
                        &mut stream,
                        &OciCtlResponse {
                            ok: false,
                            output: String::new(),
                            error: Some("too many concurrent oci-ctl requests".into()),
                        },
                    );
                    continue;
                };
                let rt_c = Arc::clone(&rt);
                let _ = thread::Builder::new()
                    .name(format!("ocictl-w-{inst_id}"))
                    .spawn(move || handle_oci_ctl_client(rt_c, inst_id, expected_uid, stream, slot));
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

fn send_oci_ctl_resp(stream: &mut UnixStream, resp: &OciCtlResponse) {
    if let Ok(mut s) = serde_json::to_string(resp) {
        s.push('\n');
        let _ = stream.write_all(s.as_bytes());
    }
}

fn resolve_oci_target_id(rt: &ContainerRuntime, target: &str) -> Result<u32, String> {
    let t = target.trim();
    if t.is_empty() {
        return Err("empty target".into());
    }
    let list = rt.list_instances();
    if let Ok(id) = t.parse::<u32>() {
        if let Some(found) = list.iter().find(|i| i.id == id && i.is_oci) {
            return Ok(found.id);
        }
    }
    if let Some(found) = list
        .iter()
        .find(|i| i.is_oci && i.name.eq_ignore_ascii_case(t))
    {
        return Ok(found.id);
    }
    Err(format!("OCI container '{t}' not found"))
}

fn read_oci_log_tail_nofollow(host_socket_dir: &str, tail_lines: usize) -> Result<String, String> {
    let log_path = format!("{host_socket_dir}/oci.log");
    let cpath = CString::new(log_path.as_str()).map_err(|_| "invalid log path".to_string())?;
    let fd = unsafe {
        libc::open(
            cpath.as_ptr(),
            libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(format!(
            "cannot open oci.log: {}",
            std::io::Error::last_os_error()
        ));
    }
    let mut file = unsafe { fs::File::from_raw_fd(fd) };
    let meta = file
        .metadata()
        .map_err(|e| format!("fstat oci.log failed: {e}"))?;
    if !meta.is_file() {
        return Err("oci.log is not a regular file".into());
    }
    let file_len = meta.len() as usize;
    let start = file_len.saturating_sub(MAX_OCI_CTL_LOG_BYTES);
    if start > 0 {
        let _ = file.seek(SeekFrom::Start(start as u64));
    }
    let mut buf = Vec::with_capacity(file_len.min(MAX_OCI_CTL_LOG_BYTES));
    let _ = file.take(MAX_OCI_CTL_LOG_BYTES as u64).read_to_end(&mut buf);
    let text = String::from_utf8_lossy(&buf);
    let lines: Vec<&str> = text.lines().collect();
    let keep = tail_lines.clamp(1, 500);
    let slice = if lines.len() > keep {
        &lines[lines.len() - keep..]
    } else {
        &lines[..]
    };
    Ok(slice.join("\n"))
}

fn handle_oci_ctl_client(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    expected_uid: u32,
    mut stream: UnixStream,
    _slot: SlotGuard,
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    struct ZeroizeOptString(Option<String>);
    impl Drop for ZeroizeOptString {
        fn drop(&mut self) {
            if let Some(ref mut s) = self.0 {
                zeroize_string(s);
            }
        }
    }

    let expected_token = ZeroizeOptString({
        let guard = rt.instances.lock().unwrap();
        let Some(inst) = guard.get(&inst_id) else {
            return;
        };
        if !inst.oci_ctl_enabled {
            send_oci_ctl_resp(
                &mut stream,
                &OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some("oci-ctl is disabled on this instance".into()),
                },
            );
            return;
        }
        inst.oci_ctl_token.clone()
    });

    let peer = match get_peer_cred(stream.as_raw_fd()) {
        Ok(c) => c,
        Err(e) => {
            send_oci_ctl_resp(
                &mut stream,
                &OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some(format!("SO_PEERCRED failed: {e}")),
                },
            );
            return;
        }
    };
    let in_container = rt.cgroups.list_pids(inst_id).contains(&peer.pid);
    if !in_container || (peer.uid != expected_uid && peer.uid != 0) {
        send_oci_ctl_resp(
            &mut stream,
            &OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some("SO_PEERCRED rejected".into()),
            },
        );
        return;
    }

    let reader_sock = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = BufReader::new(reader_sock).take(MAX_OCI_CTL_REQ_BYTES);
    let mut line = String::new();
    if reader.read_line(&mut line).unwrap_or(0) == 0 {
        return;
    }
    let req_res = serde_json::from_str::<OciCtlRequest>(line.trim());
    zeroize_string(&mut line);
    let mut req = match req_res {
        Ok(r) => r,
        Err(e) => {
            send_oci_ctl_resp(
                &mut stream,
                &OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some(format!("invalid request: {e}")),
                },
            );
            return;
        }
    };

    let auth_ok = match expected_token.0.as_deref() {
        Some(exp) if !exp.is_empty() => constant_time_eq(exp, &req.token),
        _ => false,
    };
    drop(expected_token);
    zeroize_string(&mut req.token);
    if !auth_ok {
        send_oci_ctl_resp(
            &mut stream,
            &OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some("unauthorized: invalid AEGIS_OCI_CTL_TOKEN".into()),
            },
        );
        return;
    }

    let resp = dispatch_oci_ctl_action(&rt, &req);
    send_oci_ctl_resp(&mut stream, &resp);
}

fn dispatch_oci_ctl_action(rt: &Arc<ContainerRuntime>, req: &OciCtlRequest) -> OciCtlResponse {
    match req.action.as_str() {
        "ps" => {
            let mut rows = vec![format!(
                "{:<6} {:<18} {:<9} {:<12} {:<6} {:<10} {}",
                "ID", "NAME", "STATE", "POD", "TUN0", "HEALTH", "PORTS"
            )];
            let mut ocis: Vec<InstanceSummary> = rt
                .list_instances()
                .into_iter()
                .filter(|i| i.is_oci)
                .collect();
            ocis.sort_by_key(|i| i.id);
            for i in ocis {
                let st = if i.oci_crash_loop {
                    "CRASHLOOP"
                } else {
                    match i.state {
                        InstanceState::Running => "RUNNING",
                        InstanceState::Frozen => "FROZEN",
                        InstanceState::Stopped => "EXITED",
                    }
                };
                let pod = i.oci_pod_id.as_deref().unwrap_or("-");
                let tun = if i.oci_tun_active { "ON" } else { "OFF" };
                let hc = match i.oci_health_status {
                    Some(OciHealthStatus::Starting) => "starting",
                    Some(OciHealthStatus::Healthy) => "healthy",
                    Some(OciHealthStatus::Unhealthy) => "unhealthy",
                    None => "-",
                };
                let ports = i
                    .oci_ports
                    .iter()
                    .map(|p| {
                        let proto = match p.protocol {
                            OciPortProtocol::Tcp => "tcp",
                            OciPortProtocol::Udp => "udp",
                        };
                        format!("{}:{}/{}", p.host_port, p.container_port, proto)
                    })
                    .collect::<Vec<_>>()
                    .join(",");
                rows.push(format!(
                    "{:<6} {:<18} {:<9} {:<12} {:<6} {:<10} {}",
                    i.id,
                    i.name.chars().take(18).collect::<String>(),
                    st,
                    pod.chars().take(12).collect::<String>(),
                    tun,
                    hc,
                    if ports.is_empty() {
                        "-".to_string()
                    } else {
                        ports
                    }
                ));
            }
            OciCtlResponse {
                ok: true,
                output: rows.join("\n"),
                error: None,
            }
        }
        "inspect" => match req
            .target
            .as_deref()
            .ok_or_else(|| "missing target".to_string())
            .and_then(|t| resolve_oci_target_id(rt, t))
        {
            Ok(tid) => {
                if let Some(summary) = rt
                    .list_instances()
                    .into_iter()
                    .find(|i| i.id == tid && i.is_oci)
                {
                    let json = serde_json::json!({
                        "id": summary.id,
                        "name": summary.name,
                        "state": summary.state,
                        "pod_id": summary.oci_pod_id,
                        "service_name": summary.oci_service_name,
                        "network_mode": summary.oci_network_mode,
                        "tun0_active": summary.oci_tun_active,
                        "ports": summary.oci_ports,
                        "health_status": summary.oci_health_status,
                        "health_failing_streak": summary.oci_health_failing_streak,
                        "restart_count": summary.oci_restart_count,
                        "crash_loop": summary.oci_crash_loop,
                        "exit_code": summary.oci_exit_code,
                        "memory_bytes": summary.memory_bytes,
                        "task_count": summary.task_count,
                    });
                    OciCtlResponse {
                        ok: true,
                        output: serde_json::to_string_pretty(&json).unwrap_or_default(),
                        error: None,
                    }
                } else {
                    OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some(format!("OCI container {tid} not found")),
                    }
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e),
            },
        },
        "health" => match req
            .target
            .as_deref()
            .ok_or_else(|| "missing target".to_string())
            .and_then(|t| resolve_oci_target_id(rt, t))
        {
            Ok(tid) => {
                if let Some(s) = rt
                    .list_instances()
                    .into_iter()
                    .find(|i| i.id == tid && i.is_oci)
                {
                    let st = match s.oci_health_status {
                        Some(OciHealthStatus::Starting) => "starting",
                        Some(OciHealthStatus::Healthy) => "healthy",
                        Some(OciHealthStatus::Unhealthy) => "unhealthy",
                        None => "none",
                    };
                    OciCtlResponse {
                        ok: true,
                        output: format!(
                            "id={} name={} health={} failing_streak={}",
                            s.id, s.name, st, s.oci_health_failing_streak
                        ),
                        error: None,
                    }
                } else {
                    OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some(format!("OCI container {tid} not found")),
                    }
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e),
            },
        },
        "logs" => match req
            .target
            .as_deref()
            .ok_or_else(|| "missing target".to_string())
            .and_then(|t| resolve_oci_target_id(rt, t))
        {
            Ok(tid) => {
                let host_dir = {
                    let guard = rt.instances.lock().unwrap();
                    guard
                        .get(&tid)
                        .filter(|i| i.is_oci)
                        .map(|i| i.host_socket_dir.clone())
                }
                .unwrap_or_else(|| format!("{}/cache/run/ct_{tid}", rt.app_data_dir));
                let tail = req.tail_lines.unwrap_or(100) as usize;
                match read_oci_log_tail_nofollow(&host_dir, tail) {
                    Ok(txt) => OciCtlResponse {
                        ok: true,
                        output: txt,
                        error: None,
                    },
                    Err(e) => OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some(e),
                    },
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e),
            },
        },
        "stop" => match req
            .target
            .as_deref()
            .ok_or_else(|| "missing target".to_string())
            .and_then(|t| resolve_oci_target_id(rt, t))
        {
            Ok(tid) => match rt.stop_instance(tid, 2500) {
                Ok(()) => OciCtlResponse {
                    ok: true,
                    output: format!("stopped OCI container {tid}"),
                    error: None,
                },
                Err(e) => OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some(e),
                },
            },
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e),
            },
        },
        "restart" => match req
            .target
            .as_deref()
            .ok_or_else(|| "missing target".to_string())
            .and_then(|t| resolve_oci_target_id(rt, t))
        {
            Ok(tid) => {
                let saved_params = {
                    let guard = rt.instances.lock().unwrap();
                    guard
                        .get(&tid)
                        .filter(|i| i.is_oci)
                        .and_then(|i| i.oci_restart_params.as_deref().cloned())
                };
                match saved_params {
                    Some(p) => {
                        let _ = rt.stop_instance(tid, 2500);
                        match rt.start_instance(p) {
                            Ok(s) => OciCtlResponse {
                                ok: true,
                                output: format!("restarted OCI container {} ({})", s.id, s.name),
                                error: None,
                            },
                            Err(e) => OciCtlResponse {
                                ok: false,
                                output: String::new(),
                                error: Some(e),
                            },
                        }
                    }
                    None => OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some("container is stopped; start it from the AegisBox app".into()),
                    },
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e),
            },
        },
        other => OciCtlResponse {
            ok: false,
            output: String::new(),
            error: Some(format!("action '{other}' is not allowed")),
        },
    }
}
