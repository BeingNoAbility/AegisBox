//! Unified OCI/Compose HEALTHCHECK monitor supporting bounded in-container command probes
//! and in-NetNS TCP port dials (NEVER auto-kills unhealthy containers).

use aegis_proto::{InstanceState, OciHealthCheckSpec, OciHealthStatus};
use std::ffi::CString;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use super::ContainerRuntime;

#[allow(clippy::too_many_arguments)]
pub(super) fn spawn_oci_health_monitor(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    inst_gen: u64,
    run_as_root_oci: bool,
    spec: OciHealthCheckSpec,
    status_arc: Arc<Mutex<Option<OciHealthStatus>>>,
    streak_arc: Arc<AtomicU32>,
    cancel: Arc<AtomicBool>,
) {
    let interval_secs = spec.interval_secs.clamp(5, 300) as u64;
    let timeout = Duration::from_secs(spec.timeout_secs.clamp(1, 60) as u64);
    let start_period = Duration::from_secs(spec.start_period_secs.min(600) as u64);
    let retries = spec.retries.clamp(1, 20);
    let started_at = Instant::now();

    let _ = thread::Builder::new()
        .name(format!("health-oci-{inst_id}"))
        .spawn(move || {
            let sleep_cancelable = |dur: Duration| -> bool {
                let deadline = Instant::now() + dur;
                while Instant::now() < deadline {
                    if cancel.load(Ordering::SeqCst) || rt.shutting_down.load(Ordering::SeqCst) {
                        return false;
                    }
                    thread::sleep(Duration::from_millis(200));
                }
                !cancel.load(Ordering::SeqCst) && !rt.shutting_down.load(Ordering::SeqCst)
            };

            if !sleep_cancelable(Duration::from_secs(interval_secs.min(2))) {
                return;
            }

            loop {
                if cancel.load(Ordering::SeqCst) || rt.shutting_down.load(Ordering::SeqCst) {
                    break;
                }
                let bridge_and_state = {
                    let guard = rt.instances.lock().unwrap();
                    guard.get(&inst_id).and_then(|i| {
                        if i.gen == inst_gen {
                            Some((i.state, i.oci_net_bridge.clone()))
                        } else {
                            None
                        }
                    })
                };
                let Some((st, bridge_opt)) = bridge_and_state else {
                    break;
                };
                if st == InstanceState::Frozen {
                    if !sleep_cancelable(Duration::from_secs(interval_secs)) {
                        break;
                    }
                    continue;
                }

                let probe_ok = if !spec.test_cmd.is_empty() {
                    run_bounded_health_cmd(&rt, inst_id, run_as_root_oci, &spec.test_cmd, timeout)
                } else if let Some(port) = spec.tcp_port {
                    if let Some(ref br) = bridge_opt {
                        br.dial_container_tcp(port, timeout).is_ok()
                    } else {
                        let addr: std::net::SocketAddr =
                            format!("127.0.0.1:{port}").parse().unwrap();
                        std::net::TcpStream::connect_timeout(&addr, timeout).is_ok()
                    }
                } else {
                    true
                };

                if cancel.load(Ordering::SeqCst) {
                    break;
                }

                if probe_ok {
                    streak_arc.store(0, Ordering::SeqCst);
                    *status_arc.lock().unwrap() = Some(OciHealthStatus::Healthy);
                } else {
                    let cur_status = *status_arc.lock().unwrap();
                    if cur_status == Some(OciHealthStatus::Starting)
                        && started_at.elapsed() < start_period
                    {
                        // Inside start_period grace window: failures remain Starting
                    } else {
                        let streak = streak_arc.fetch_add(1, Ordering::SeqCst).saturating_add(1);
                        if streak >= retries {
                            *status_arc.lock().unwrap() = Some(OciHealthStatus::Unhealthy);
                        }
                    }
                }

                if !sleep_cancelable(Duration::from_secs(interval_secs)) {
                    break;
                }
            }
        });
}

fn run_bounded_health_cmd(
    rt: &Arc<ContainerRuntime>,
    inst_id: u32,
    lane_b: bool,
    argv: &[String],
    timeout: Duration,
) -> bool {
    let devnull_c = CString::new("/dev/null").unwrap();
    let dn = unsafe { libc::open(devnull_c.as_ptr(), libc::O_RDWR | libc::O_CLOEXEC) };
    if dn < 0 {
        return false;
    }
    let spawn_res = rt.spawn_in_container(inst_id, lane_b, argv, "/", &[], [dn, dn, dn], false);
    unsafe {
        libc::close(dn);
    }
    let Ok(handle) = spawn_res else {
        return false;
    };
    let deadline = Instant::now() + timeout;
    if let Some(wfd) = handle.wait_fd {
        let mut pfd = libc::pollfd {
            fd: wfd,
            events: libc::POLLIN,
            revents: 0,
        };
        let rem_ms = timeout.as_millis().min(60_000) as libc::c_int;
        let rc = unsafe { libc::poll(&mut pfd, 1, rem_ms) };
        if rc > 0 {
            return handle.wait_exit_code() == 0;
        }
        if handle.pid > 1 {
            unsafe {
                let _ = libc::kill(-handle.pid, libc::SIGKILL);
                let _ = libc::kill(handle.pid, libc::SIGKILL);
            }
        }
        unsafe {
            libc::close(wfd);
        }
        return false;
    }
    loop {
        let mut st: libc::c_int = 0;
        let w = unsafe { libc::waitpid(handle.pid, &mut st, libc::WNOHANG) };
        if w == handle.pid {
            return libc::WIFEXITED(st) && libc::WEXITSTATUS(st) == 0;
        }
        if w < 0 {
            return false;
        }
        if Instant::now() >= deadline {
            unsafe {
                let _ = libc::kill(-handle.pid, libc::SIGKILL);
                let _ = libc::kill(handle.pid, libc::SIGKILL);
                let _ = libc::waitpid(handle.pid, &mut st, 0);
            }
            return false;
        }
        thread::sleep(Duration::from_millis(50));
    }
}
