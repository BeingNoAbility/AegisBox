//! OCI container startup validation (`prepare_oci_start`), `CLONE_NEWNET` / Pod bridge wiring
//! (`wire_oci_net_bridge`), and background exit reaper + `--restart` exponential backoff
//! with 5-crash/60s CrashLoopBackOff circuit breaker (`spawn_oci_reaper`).

use aegis_proto::{
    is_valid_oci_uid_block, OciHealthCheckSpec, OciNetworkMode, OciRestartPolicy,
    StartInstanceParams, OCI_UID_BLOCK_SIZE,
};
use std::ffi::CString;
use std::fs;
use std::os::unix::io::{FromRawFd, RawFd};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::oci_net::{extract_proxy_port, validate_port_slice, OciNetBridge};
use crate::seccomp::serve_seccomp_notif;
use crate::storage::restore_parent_selinux_context;
use crate::trust::{validate_pod_id, validate_service_name};
use crate::unix_util::{recv_single_fd, zeroize_string};

use super::volume_lock::OciVolumeRollbackGuard;
use super::{
    sanitize_oci_env, zeroize_start_params, ContainerRuntime, ExitedOciRecord, OciRestartTracker,
    PodState, OCI_CRASH_LOOP_MAX_CRASHES, OCI_CRASH_LOOP_WINDOW_SECS, OCI_SHORT_RUN_SECS,
};

pub(super) struct PreparedOciStart {
    pub(super) uid_range: (u32, u32),
    pub(super) isolated_net: bool,
    pub(super) vol_specs: Vec<(String, String, bool)>,
    pub(super) cmd_argv: Vec<String>,
    pub(super) pod_state: Option<Arc<PodState>>,
    pub(super) pod_net_file: Option<fs::File>,
    pub(super) service_name: Option<String>,
    pub(super) healthcheck: Option<OciHealthCheckSpec>,
}

/// Validate OCI spec, Pod membership, healthcheck, ports, acquire exclusive Named Volume locks,
/// and pre-create hardened `O_NOFOLLOW` `oci.log` BEFORE `fork()`.
pub(super) fn prepare_oci_start(
    rt: &ContainerRuntime,
    params: &mut StartInstanceParams,
    inst_gen: u64,
    restart_count: u32,
) -> Result<Option<PreparedOciStart>, String> {
    let Some(ref mut oci) = params.oci else {
        return Ok(None);
    };

    let mut vol_guard = OciVolumeRollbackGuard {
        rt,
        inst_id: params.id,
        inst_gen,
        armed: false,
    };

    let uid_base = oci.oci_uid_base;
    let uid_max = uid_base.saturating_add(OCI_UID_BLOCK_SIZE - 1);
    if !is_valid_oci_uid_block(uid_base, uid_max) {
        return Err(format!("invalid OCI UID block {uid_base}..={uid_max}"));
    }

    oci.env = sanitize_oci_env(&oci.env, false)?;
    let mut cmd_argv = Vec::with_capacity(oci.entrypoint.len() + oci.cmd.len());
    cmd_argv.extend(oci.entrypoint.iter().cloned());
    cmd_argv.extend(oci.cmd.iter().cloned());
    if cmd_argv.is_empty() || cmd_argv[0].is_empty() {
        return Err("OCI container requires a non-empty Entrypoint or Cmd".into());
    }

    let mut pod_state: Option<Arc<PodState>> = None;
    let mut pod_net_file: Option<fs::File> = None;
    let isolated_net = if let Some(ref raw_pod_id) =
        oci.pod_id.clone().filter(|s| !s.trim().is_empty())
    {
        validate_pod_id(raw_pod_id)?;
        if oci.network_mode != OciNetworkMode::IsolatedNetNs {
            return Err(
                "Pod member containers MUST use isolated_net_ns (host network refused)".into(),
            );
        }
        let pod = rt
            .pods
            .lock()
            .unwrap()
            .get(raw_pod_id)
            .cloned()
            .ok_or_else(|| format!("pod '{raw_pod_id}' does not exist"))?;
        if pod.stopping.load(Ordering::SeqCst) {
            return Err(format!("pod '{raw_pod_id}' is stopping"));
        }
        let ns_path = CString::new(format!("/proc/{}/ns/net", pod.holder_pid)).unwrap();
        let nfd = unsafe { libc::open(ns_path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
        if nfd < 0 {
            return Err(format!(
                "open pod '{}' netns failed: {}",
                raw_pod_id,
                std::io::Error::last_os_error()
            ));
        }
        pod_net_file = Some(unsafe { fs::File::from_raw_fd(nfd) });
        pod_state = Some(pod);
        true
    } else if oci.network_mode == OciNetworkMode::IsolatedNetNs {
        if !rt.probe.has_net_ns {
            return Err(
                "kernel does not support CLONE_NEWNET for isolated OCI networking".into(),
            );
        }
        true
    } else {
        false
    };

    let service_name = if let Some(ref sname) =
        oci.service_name.clone().filter(|s| !s.trim().is_empty())
    {
        Some(validate_service_name(sname)?)
    } else {
        None
    };

    let healthcheck = oci.healthcheck.as_ref().and_then(|hc| {
        let is_none = hc
            .test_cmd
            .first()
            .map(|s| s.eq_ignore_ascii_case("NONE"))
            .unwrap_or(false);
        if !is_none && (!hc.test_cmd.is_empty() || hc.tcp_port.is_some()) {
            Some(hc.clone())
        } else {
            None
        }
    });

    validate_port_slice(&oci.ports)?;
    let vol_specs = rt.acquire_oci_volumes(params.id, inst_gen, &oci.volumes)?;
    vol_guard.armed = true;

    // Pre-create hardened App-readable oci.log strictly via O_NOFOLLOW + fstat(S_ISREG) + fchown/fchmod!
    let oci_log_host = format!("{}/oci.log", params.host_socket_dir);
    if let Ok(md) = fs::symlink_metadata(&oci_log_host) {
        if !md.file_type().is_file() {
            let _ = fs::remove_file(&oci_log_host);
        }
    }
    let lc = CString::new(oci_log_host.as_str()).map_err(|_| "invalid oci.log path".to_string())?;
    let log_fd = unsafe {
        libc::open(
            lc.as_ptr(),
            libc::O_RDWR | libc::O_CREAT | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            0o666,
        )
    };
    if log_fd < 0 {
        return Err(format!(
            "open oci.log (O_NOFOLLOW) refused: {}",
            std::io::Error::last_os_error()
        ));
    }
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    let is_reg =
        unsafe { libc::fstat(log_fd, &mut st) } == 0 && (st.st_mode & libc::S_IFMT) == libc::S_IFREG;
    if !is_reg {
        unsafe {
            libc::close(log_fd);
        }
        return Err("oci.log is not a regular file (symlink/special rejected)".into());
    }
    if restart_count == 0 {
        unsafe {
            let _ = libc::ftruncate(log_fd, 0);
        }
    }
    unsafe {
        let _ = libc::fchown(log_fd, rt.expected_app_uid, rt.expected_app_uid);
        let _ = libc::fchmod(log_fd, 0o666);
        libc::close(log_fd);
    }
    restore_parent_selinux_context(&oci_log_host);

    // Caller (`StartRollbackGuard`) takes ownership of acquired volume locks upon Ok return!
    vol_guard.armed = false;
    Ok(Some(PreparedOciStart {
        uid_range: (uid_base, uid_max),
        isolated_net,
        vol_specs,
        cmd_argv,
        pod_state,
        pod_net_file,
        service_name,
        healthcheck,
    }))
}

/// Wire either a shared Pod bridge OR standalone per-container `OciNetBridge` + `aegis0` TUN
/// and unblock the waiting OCI leader via `oci_net_sync_wr`.
#[allow(clippy::too_many_arguments)]
pub(super) fn wire_oci_net_bridge(
    rt: &ContainerRuntime,
    inst_id: u32,
    leader_pid: i32,
    ports: &[aegis_proto::OciPortMapping],
    validated_proxy_url: Option<&str>,
    pod_state: Option<&Arc<PodState>>,
    service_name: Option<&String>,
    sync_wr: RawFd,
) -> Result<(Arc<OciNetBridge>, bool, Option<String>), String> {
    if let Some(pod) = pod_state {
        if pod.stopping.load(Ordering::SeqCst) {
            return Err(format!("Pod '{}' is stopping", pod.pod_id));
        }
        pod.bridge
            .publish_member_ports(inst_id, ports)
            .map_err(|e| format!("Pod '{}' join/port publish failed: {e}", pod.pod_id))?;
        {
            let mut mguard = pod.members.lock().unwrap();
            if pod.stopping.load(Ordering::SeqCst) {
                drop(mguard);
                pod.bridge.unpublish_member_ports(inst_id);
                return Err(format!("Pod '{}' is stopping", pod.pod_id));
            }
            mguard.insert(inst_id, service_name.cloned());
        }
        if let Some(sname) = service_name {
            pod.bridge.register_service_host(sname);
        }
        if let Some(hp) = extract_proxy_port(validated_proxy_url) {
            if hp > 0 {
                pod.bridge.update_host_proxy_port(hp);
            }
        }
        let tun_active = pod.bridge.tun_active;
        let eport_bytes = pod.bridge.egress_port.to_ne_bytes();
        let sync_msg = [eport_bytes[0], eport_bytes[1], if tun_active { 1 } else { 0 }];
        unsafe {
            let _ = libc::write(sync_wr, sync_msg.as_ptr() as *const libc::c_void, 3);
        }
        Ok((Arc::clone(&pod.bridge), tun_active, Some(pod.pod_id.clone())))
    } else {
        let host_proxy_port = extract_proxy_port(validated_proxy_url).unwrap_or(0);
        let has_relay = rt.net_relay_cfg.lock().unwrap().is_some();
        let enable_tun = rt.probe.has_netns_tun && has_relay;
        let bridge = OciNetBridge::start(
            inst_id,
            leader_pid,
            ports,
            Arc::clone(&rt.dns_app_port),
            host_proxy_port,
            enable_tun,
            Arc::clone(&rt.net_relay_cfg),
        )
        .map_err(|e| format!("OCI CLONE_NEWNET bridge setup failed: {e}"))?;
        let tun_active = bridge.tun_active;
        let eport_bytes = bridge.egress_port.to_ne_bytes();
        let sync_msg = [eport_bytes[0], eport_bytes[1], if tun_active { 1 } else { 0 }];
        unsafe {
            let _ = libc::write(sync_wr, sync_msg.as_ptr() as *const libc::c_void, 3);
        }
        Ok((Arc::new(bridge), tun_active, None))
    }
}

/// Spawn asynchronous receiver thread for `LaneBOciService` `SECCOMP_RET_USER_NOTIF` listener FD.
pub(super) fn spawn_oci_seccomp_receiver(
    rt: &ContainerRuntime,
    inst_id: u32,
    nfd_sock: RawFd,
    range: Option<(u32, u32)>,
) {
    let cg = Arc::clone(&rt.cgroups);
    let _ = thread::Builder::new()
        .name(format!("seccomp-oci-{inst_id}"))
        .spawn(move || match recv_single_fd(nfd_sock) {
            Ok(notif_fd) => {
                unsafe {
                    libc::close(nfd_sock);
                }
                serve_seccomp_notif(notif_fd, inst_id, cg, range);
            }
            Err(_) => unsafe {
                libc::close(nfd_sock);
            },
        });
}

/// Prepare sanitized RAM copy of `StartInstanceParams` for OCI `--restart` and `aegis-oci restart`
/// (stripping `net_relay_*` so restarts always read the daemon's current global `net_relay_cfg`).
pub(super) fn build_saved_oci_restart_params(params: &StartInstanceParams) -> Box<StartInstanceParams> {
    let mut saved = params.clone();
    if let Some(ref mut s) = saved.net_relay_sock_path {
        zeroize_string(s);
    }
    if let Some(ref mut s) = saved.net_relay_token {
        zeroize_string(s);
    }
    saved.net_relay_sock_path = None;
    saved.net_relay_token = None;
    Box::new(saved)
}

/// Background reaper/watcher for OCI containers: records exit code, removes stale `leader_pid`,
/// synchronously releases published ports + Named Volume flocks + SELinux MCS context, and runs
/// `--restart` exponential backoff (1s..60s) + 5-crash/60s CrashLoopBackOff circuit breaker.
pub(super) fn spawn_oci_reaper(
    rt_reap: Arc<ContainerRuntime>,
    inst_id: u32,
    inst_gen: u64,
    leader_pid: i32,
    use_pid_ns: bool,
    mut tracker: OciRestartTracker,
) {
    let _ = thread::Builder::new()
        .name(format!("reap-oci-{inst_id}"))
        .spawn(move || {
            let code = if !use_pid_ns {
                let mut st: libc::c_int = 0;
                loop {
                    let w = unsafe { libc::waitpid(leader_pid, &mut st, 0) };
                    if w < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR)
                    {
                        continue;
                    }
                    break;
                }
                if libc::WIFEXITED(st) {
                    libc::WEXITSTATUS(st)
                } else if libc::WIFSIGNALED(st) {
                    128 + libc::WTERMSIG(st)
                } else {
                    1
                }
            } else {
                while Path::new(&format!("/proc/{leader_pid}")).exists() {
                    thread::sleep(Duration::from_millis(400));
                }
                0
            };

            let pending_restart: Option<(u64, Box<StartInstanceParams>, Arc<AtomicBool>)> = {
                let lc = rt_reap.lifecycle_mutex(inst_id);
                let _lc_guard = lc.lock().unwrap();

                let removed = {
                    let mut guard = rt_reap.instances.lock().unwrap();
                    if guard
                        .get(&inst_id)
                        .map(|i| i.gen == inst_gen && i.leader_pid == leader_pid)
                        .unwrap_or(false)
                    {
                        guard.remove(&inst_id)
                    } else {
                        None
                    }
                };

                if let Some(mut inst) = removed {
                    inst.cancel_health.store(true, Ordering::SeqCst);
                    if let Some(br) = inst.oci_net_bridge.take() {
                        if let Some(ref pid_id) = inst.oci_pod_id {
                            br.unpublish_member_ports(inst_id);
                            rt_reap.detach_pod_member(
                                pid_id,
                                inst_id,
                                inst.oci_service_name.as_deref(),
                            );
                        } else {
                            br.stop();
                        }
                    }
                    let _ = rt_reap.cgroups.atomic_kill_and_cleanup(inst_id, 200);
                    rt_reap.release_oci_volumes_for_gen(inst_id, inst_gen);
                    restore_parent_selinux_context(&inst.image_path);

                    let cancelled = inst.cancel_restart.load(Ordering::SeqCst);
                    let policy_wants_restart = match inst.oci_restart_policy {
                        OciRestartPolicy::No => false,
                        OciRestartPolicy::OnFailure => code != 0,
                        OciRestartPolicy::UnlessStopped => true,
                    };

                    let record_exit = |restart_count: u32, crash_loop: bool| {
                        rt_reap.exited_oci_codes.lock().unwrap().insert(
                            inst_id,
                            ExitedOciRecord {
                                name: inst.name.clone(),
                                lane_a_uid: inst.lane_a_uid,
                                oci_uid_base: inst.oci_uid_range.map(|(b, _)| b),
                                oci_network_mode: inst.oci_network_mode,
                                oci_ports: inst.oci_ports.clone(),
                                oci_pod_id: inst.oci_pod_id.clone(),
                                oci_service_name: inst.oci_service_name.clone(),
                                exit_code: code,
                                restart_count,
                                crash_loop,
                            },
                        );
                    };

                    if !cancelled && policy_wants_restart {
                        if let Some(mut saved_params) = inst.oci_restart_params.take() {
                            let now = Instant::now();
                            let uptime = inst.started_at.elapsed();
                            while let Some(&front) = tracker.recent_crashes.front() {
                                if now.duration_since(front)
                                    > Duration::from_secs(OCI_CRASH_LOOP_WINDOW_SECS)
                                {
                                    tracker.recent_crashes.pop_front();
                                } else {
                                    break;
                                }
                            }
                            if uptime >= Duration::from_secs(OCI_CRASH_LOOP_WINDOW_SECS)
                                && code == 0
                            {
                                tracker.backoff_step = 0;
                            }
                            if code != 0 || uptime < Duration::from_secs(OCI_SHORT_RUN_SECS) {
                                tracker.recent_crashes.push_back(now);
                            }
                            if tracker.recent_crashes.len() >= OCI_CRASH_LOOP_MAX_CRASHES {
                                tracker.crash_loop = true;
                                zeroize_start_params(&mut saved_params);
                                record_exit(tracker.restart_count, true);
                                None
                            } else {
                                let delay_secs = (1u64 << tracker.backoff_step.min(6)).min(60);
                                tracker.restart_count = tracker.restart_count.saturating_add(1);
                                tracker.backoff_step = tracker.backoff_step.saturating_add(1);
                                record_exit(tracker.restart_count, false);
                                let cflag = Arc::clone(&inst.cancel_restart);
                                rt_reap
                                    .pending_restarts
                                    .lock()
                                    .unwrap()
                                    .insert(inst_id, Arc::clone(&cflag));
                                Some((delay_secs, saved_params, cflag))
                            }
                        } else {
                            record_exit(tracker.restart_count, false);
                            None
                        }
                    } else {
                        record_exit(tracker.restart_count, false);
                        None
                    }
                } else {
                    None
                }
            };

            if let Some((delay_secs, mut saved_params, cflag)) = pending_restart {
                let ticks = delay_secs * 10;
                for _ in 0..ticks {
                    if cflag.load(Ordering::SeqCst)
                        || rt_reap.shutting_down.load(Ordering::SeqCst)
                    {
                        break;
                    }
                    thread::sleep(Duration::from_millis(100));
                }
                if cflag.load(Ordering::SeqCst) || rt_reap.shutting_down.load(Ordering::SeqCst) {
                    let mut pr = rt_reap.pending_restarts.lock().unwrap();
                    if pr
                        .get(&inst_id)
                        .map(|f| Arc::ptr_eq(f, &cflag))
                        .unwrap_or(false)
                    {
                        pr.remove(&inst_id);
                    }
                    zeroize_start_params(&mut saved_params);
                    return;
                }
                let restart_res = rt_reap.start_instance_with_restart(
                    *saved_params,
                    tracker,
                    Some(Arc::clone(&cflag)),
                );
                if restart_res.is_err()
                    && !cflag.load(Ordering::SeqCst)
                    && !rt_reap.shutting_down.load(Ordering::SeqCst)
                {
                    if let Some(rec) = rt_reap.exited_oci_codes.lock().unwrap().get_mut(&inst_id) {
                        rec.crash_loop = true;
                    }
                }
            }
        });
}
