//! OCI container startup validation (`prepare_oci_start`), `CLONE_NEWNET` / Pod bridge wiring
//! (`wire_oci_net_bridge`), and background exit reaper + `--restart` exponential backoff
//! with 5-crash/60s CrashLoopBackOff circuit breaker (`spawn_oci_reaper`).

use aegis_proto::{
    is_valid_oci_uid_block, OciHealthCheckSpec, OciNetworkMode, OciRestartPolicy,
    StartInstanceParams, OCI_UID_BLOCK_SIZE,
};
use std::ffi::CString;
use std::fs;
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd, RawFd};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::oci_net::{extract_proxy_port, validate_port_slice, OciNetBridge, OciNetBridgeOpts};
use crate::seccomp::serve_seccomp_notif;
use crate::storage::restore_parent_selinux_context;
use crate::sys::{
    fchmod, fchown, fstat, lock_or_recover, open_cloexec, to_cstr, waitpid_status, write_fd,
};
use crate::trust::{validate_pod_id, validate_service_name};
use crate::unix_util::{recv_single_fd, zeroize_string, WakePipe};

use super::volume_lock::OciVolumeRollbackGuard;
use super::{
    sanitize_oci_env, zeroize_start_params, ContainerRuntime, ExitedOciRecord, OciRestartTracker,
    PodState, OCI_CRASH_LOOP_MAX_CRASHES, OCI_CRASH_LOOP_WINDOW_SECS, OCI_SHORT_RUN_SECS,
};

pub(super) fn make_wake_pair(enabled: bool) -> (Option<fs::File>, Option<fs::File>) {
    if !enabled {
        return (None, None);
    }
    WakePipe::new()
        .ok()
        .map(|w| {
            let (r, wr) = w.into_parts();
            (Some(r), Some(wr))
        })
        .unwrap_or((None, None))
}

pub(super) fn parse_ready_signal(ready_str: &str, default_uid: u32) -> Result<(u32, u32), String> {
    if ready_str == "OK" {
        Ok((default_uid, default_uid))
    } else if let Some(ug_str) = ready_str.strip_prefix("OK:") {
        let mut parts = ug_str.trim().split(':');
        let u = parts
            .next()
            .and_then(|s| s.parse::<u32>().ok())
            .unwrap_or(default_uid);
        let g = parts.next().and_then(|s| s.parse::<u32>().ok()).unwrap_or(u);
        Ok((u, g))
    } else {
        Err(format!(
            "container start failed: {}",
            ready_str.strip_prefix("ERR:").unwrap_or(ready_str)
        ))
    }
}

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
        let pod = lock_or_recover(&rt.pods)
            .get(raw_pod_id)
            .cloned()
            .ok_or_else(|| format!("pod '{raw_pod_id}' does not exist"))?;
        if pod.stopping.load(Ordering::SeqCst) {
            return Err(format!("pod '{raw_pod_id}' is stopping"));
        }
        let ns_path = to_cstr(&format!("/proc/{}/ns/net", pod.holder_pid), "pod netns path")?;
        let nfd = open_cloexec(&ns_path, libc::O_RDONLY, 0)
            .map_err(|e| format!("open pod '{raw_pod_id}' netns failed: {e}"))?;
        pod_net_file = Some(fs::File::from(nfd));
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
    let log_fd = open_cloexec(
        &lc,
        libc::O_RDWR | libc::O_CREAT | libc::O_NOFOLLOW,
        0o666,
    )
    .map_err(|e| format!("open oci.log (O_NOFOLLOW) refused: {e}"))?;
    let is_reg = fstat(log_fd.as_fd())
        .map(|st| (st.st_mode & libc::S_IFMT) == libc::S_IFREG)
        .unwrap_or(false);
    if !is_reg {
        return Err("oci.log is not a regular file (symlink/special rejected)".into());
    }
    let log_file = fs::File::from(log_fd);
    if restart_count == 0 {
        let _ = log_file.set_len(0);
    }
    let _ = fchown(log_file.as_fd(), rt.expected_app_uid, rt.expected_app_uid);
    let _ = fchmod(log_file.as_fd(), 0o666);
    drop(log_file);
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

/// Wire either a shared Pod bridge OR standalone per-container `OciNetBridge` + unified `TproxyEngine`
/// and unblock the waiting OCI leader via `sync_wr`.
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
    let (bridge, transparent_active, pod_id) = if let Some(pod) = pod_state {
        if pod.stopping.load(Ordering::SeqCst) {
            return Err(format!("Pod '{}' is stopping", pod.pod_id));
        }
        pod.bridge
            .publish_member_ports(inst_id, ports)
            .map_err(|e| format!("Pod '{}' join/port publish failed: {e}", pod.pod_id))?;
        {
            let mut mguard = lock_or_recover(&pod.members);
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
        let transparent_active = pod.bridge.transparent_net_active;
        (Arc::clone(&pod.bridge), transparent_active, Some(pod.pod_id.clone()))
    } else {
        let host_proxy_port = extract_proxy_port(validated_proxy_url).unwrap_or(0);
        let enable_tproxy = rt.probe.has_netns_tproxy && rt.has_net_relay();
        let bridge = OciNetBridge::start(
            OciNetBridgeOpts {
                inst_id,
                leader_pid,
                app_dns_port: Arc::clone(&rt.dns_app_port),
                initial_host_proxy_port: host_proxy_port,
                enable_tproxy,
                allow_ipv6: rt.probe.has_netns_tproxy_v6,
                enable_mirror: false,
                host_net_state: Arc::clone(&rt.host_net_state),
                host_nic_cache: Arc::clone(&rt.host_nic_cache),
                relay_cfg: Arc::clone(&rt.net_relay_cfg),
            },
            ports,
        )
        .map_err(|e| format!("OCI CLONE_NEWNET bridge setup failed: {e}"))?;
        let transparent_active = bridge.transparent_net_active;
        (Arc::new(bridge), transparent_active, None)
    };
    let eport_bytes = bridge.egress_port.to_ne_bytes();
    let sync_msg = [
        eport_bytes[0],
        eport_bytes[1],
        if transparent_active { 1 } else { 0 },
    ];
    if sync_wr >= 0 {
        // SAFETY: `sync_wr` is a live pipe write FD owned by `lifecycle.rs` for the duration of this call.
        let _ = write_fd(unsafe { BorrowedFd::borrow_raw(sync_wr) }, &sync_msg);
    }
    Ok((bridge, transparent_active, pod_id))
}

/// Wire unified `OciNetBridge` + `TproxyEngine` (`enable_mirror = true`) for a Desktop host
/// running in `DesktopNetworkMode::Transparent` and unblock the waiting leader via `sync_wr`.
pub(super) fn wire_desktop_net_bridge(
    rt: &ContainerRuntime,
    inst_id: u32,
    leader_pid: i32,
    published_ports: &[aegis_proto::OciPortMapping],
    validated_proxy_url: Option<&str>,
    sync_wr: RawFd,
) -> Result<(Arc<OciNetBridge>, bool), String> {
    let host_proxy_port = extract_proxy_port(validated_proxy_url).unwrap_or(0);
    let bridge = OciNetBridge::start(
        OciNetBridgeOpts {
            inst_id,
            leader_pid,
            app_dns_port: Arc::clone(&rt.dns_app_port),
            initial_host_proxy_port: host_proxy_port,
            enable_tproxy: true,
            allow_ipv6: rt.probe.has_netns_tproxy_v6,
            enable_mirror: true,
            host_net_state: Arc::clone(&rt.host_net_state),
            host_nic_cache: Arc::clone(&rt.host_nic_cache),
            relay_cfg: Arc::clone(&rt.net_relay_cfg),
        },
        published_ports,
    )
    .map_err(|e| format!("Desktop Transparent CLONE_NEWNET bridge setup failed: {e}"))?;
    let active = bridge.transparent_net_active;
    let eport_bytes = bridge.egress_port.to_ne_bytes();
    let sync_msg = [eport_bytes[0], eport_bytes[1], if active { 1 } else { 0 }];
    if sync_wr >= 0 {
        // SAFETY: `sync_wr` is a live pipe write FD owned by `lifecycle.rs` for the duration of this call.
        let _ = write_fd(unsafe { BorrowedFd::borrow_raw(sync_wr) }, &sync_msg);
    }
    Ok((Arc::new(bridge), active))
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
        .spawn(move || {
            if nfd_sock < 0 {
                return;
            }
            // SAFETY: Caller transfers exclusive ownership of `nfd_sock` to this receiver thread.
            let sock_fd = unsafe { OwnedFd::from_raw_fd(nfd_sock) };
            if let Ok(notif_fd) = recv_single_fd(sock_fd.as_raw_fd()) {
                drop(sock_fd);
                serve_seccomp_notif(notif_fd, inst_id, cg, range);
            }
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
                let st = loop {
                    match waitpid_status(leader_pid, 0) {
                        Ok((_, st)) => break st,
                        Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                        Err(_) => break 0,
                    }
                };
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
                let _lc_guard = lock_or_recover(&lc);

                let removed = {
                    let mut guard = lock_or_recover(&rt_reap.instances);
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
                        lock_or_recover(&rt_reap.exited_oci_codes).insert(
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
                                lock_or_recover(&rt_reap.pending_restarts)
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
                    let mut pr = lock_or_recover(&rt_reap.pending_restarts);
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
                    if let Some(rec) = lock_or_recover(&rt_reap.exited_oci_codes).get_mut(&inst_id) {
                        rec.crash_loop = true;
                    }
                }
            }
        });
}
