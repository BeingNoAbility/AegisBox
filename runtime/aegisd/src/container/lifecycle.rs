//! Container startup orchestration (`start_instance`, `start_instance_with_restart`).
//! Rollback guard and stop logic live in `teardown.rs`.

use aegis_proto::{
    instance_uid, AdrenoTurnipTier, DesktopNetworkMode, GpuMode, InstanceState, InstanceSummary,
    OciHealthStatus, OciRestartPolicy, SecurityTier, StartInstanceParams, DESKTOP_MAX_INSTANCE_ID,
};
use std::collections::HashSet;
use std::fs;
use std::os::unix::io::{AsFd, AsRawFd, IntoRawFd};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Instant;

use crate::driver_bundle::{
    canonicalize_driver_overlay_dir, inspect_driver_overlay, DriverOverlayInfo,
};
use crate::driver_elf::{detect_guest_libc, guest_has_vulkan_loader};
use crate::oci_net::validate_port_slice;
use crate::storage::{check_host_data_reserve, file_allocated_and_logical_bytes, run_e2fsck};
use crate::sys::{
    bind_container_unix_listener, chmod_cstr, lock_or_recover, pipe2_cloexec, read_fd,
    socketpair_unix_cloexec, to_cstr, unshare, write_all_fd,
};
use crate::trust::{
    resolve_guest_tz_in_root, sanitize_posix_tz_str, sanitize_proxy_url, sanitize_timezone_str,
};
use crate::unix_util::{reap_pid_blocking, recv_single_fd};

use super::bootstrap::{run_container_leader_child, LeaderBootstrapPlan, LeaderPipeFds};
use super::display_gpu::{select_effective_gpu_mode, VirglReaperConfig};
use super::health::spawn_oci_health_monitor;
use super::mounts::collect_host_uid0_pids;
use super::oci_ctl_srv::serve_oci_ctl_socket;
use super::start_oci::{
    build_saved_oci_restart_params, make_wake_pair, parse_ready_signal, prepare_oci_start,
    spawn_oci_reaper, spawn_oci_seccomp_receiver, wire_desktop_net_bridge, wire_oci_net_bridge,
};
use super::sudo_srv::serve_sudo_socket;
use super::teardown::StartRollbackGuard;
use super::{zeroize_start_params, ContainerRuntime, OciRestartTracker, RunningInstance};

/// Write an error message to `ready_wr_fd` in a post-fork leader child, close it, and `_exit(1)`.
fn fail_leader_child_and_exit(ready_wr_fd: libc::c_int, msg: &str) -> ! {
    // SAFETY: `ready_wr_fd` is exclusively owned by this post-fork child after `into_raw_fd()`,
    // `msg` is readable for `msg.len()` bytes, and `_exit(1)` skips parent destructors.
    unsafe {
        let _ = libc::write(ready_wr_fd, msg.as_ptr().cast::<libc::c_void>(), msg.len());
        libc::close(ready_wr_fd);
        libc::_exit(1);
    }
}

impl ContainerRuntime {
    pub fn start_instance(
        self: &Arc<Self>,
        params: StartInstanceParams,
    ) -> Result<InstanceSummary, String> {
        if let Some(flag) = lock_or_recover(&self.pending_restarts).remove(&params.id) {
            flag.store(true, Ordering::SeqCst);
        }
        self.start_instance_with_restart(params, OciRestartTracker::default(), None)
    }

    pub(super) fn start_instance_with_restart(
        self: &Arc<Self>,
        mut params: StartInstanceParams,
        restart_tracker: OciRestartTracker,
        pending_cancel: Option<Arc<AtomicBool>>,
    ) -> Result<InstanceSummary, String> {
        let res = self.start_instance_inner(&mut params, restart_tracker, pending_cancel);
        zeroize_start_params(&mut params);
        res
    }

    fn start_instance_inner(
        self: &Arc<Self>,
        params: &mut StartInstanceParams,
        restart_tracker: OciRestartTracker,
        pending_cancel: Option<Arc<AtomicBool>>,
    ) -> Result<InstanceSummary, String> {
        let lc_mu = self.lifecycle_mutex(params.id);
        let _lc_guard = lock_or_recover(&lc_mu);

        if self.shutting_down.load(Ordering::SeqCst) {
            return Err("daemon is shutting down".into());
        }
        if let Some(ref cf) = pending_cancel {
            {
                let mut pr = lock_or_recover(&self.pending_restarts);
                if pr
                    .get(&params.id)
                    .map(|f| Arc::ptr_eq(f, cf))
                    .unwrap_or(false)
                {
                    pr.remove(&params.id);
                }
            }
            if cf.load(Ordering::SeqCst) {
                return Err("automatic restart cancelled".into());
            }
        } else if let Some(flag) = lock_or_recover(&self.pending_restarts).remove(&params.id) {
            flag.store(true, Ordering::SeqCst);
        }

        if lock_or_recover(&self.instances).contains_key(&params.id) {
            return Err(format!("instance {} is already running", params.id));
        }

        let inst_gen = self.next_inst_gen.fetch_add(1, Ordering::Relaxed);
        // Declared before all `OwnedFd` pipes/sockets so Rust reverse-drop order always closes
        // IPC descriptors first before `StartRollbackGuard::drop` tears down virgl/cgroup/reap.
        let mut rollback = StartRollbackGuard::new(self, params.id, inst_gen);

        check_host_data_reserve()?;
        if !Path::new(&params.image_path).exists() {
            return Err(format!("image not found: {}", params.image_path));
        }
        let _ = run_e2fsck(&params.image_path);
        let overlay_active = params
            .overlay_delta_path
            .as_deref()
            .map(|p| !p.is_empty() && Path::new(p).exists())
            .unwrap_or(false);
        if overlay_active {
            if let Some(ref dp) = params.overlay_delta_path {
                let _ = run_e2fsck(dp);
            }
        }

        let is_oci = params.oci.is_some();
        if !is_oci && (params.id < 1 || params.id > DESKTOP_MAX_INSTANCE_ID) {
            return Err(format!(
                "invalid desktop instance id {} (must be 1..={DESKTOP_MAX_INSTANCE_ID} for UID 8001..=8999)",
                params.id
            ));
        }
        if !is_oci && !params.published_ports.is_empty() {
            validate_port_slice(&params.published_ports)?;
        }
        if params.net_relay_sock_path.is_some() && params.net_relay_token.is_some() {
            self.update_net_relay(
                params.net_relay_sock_path.clone(),
                params.net_relay_token.clone(),
            )?;
        }

        let enable_oci_ctl = !is_oci && params.enable_oci_ctl;
        if enable_oci_ctl
            && !params
                .oci_ctl_token
                .as_deref()
                .map(|t| t.len() >= 32)
                .unwrap_or(false)
        {
            return Err("fail-closed: enable_oci_ctl requires >= 32-char oci_ctl_token".into());
        }

        fs::create_dir_all(&params.host_socket_dir)
            .map_err(|e| format!("create host_socket_dir failed: {e}"))?;
        let dir_c = to_cstr(&params.host_socket_dir, "host_socket_dir")?;
        let _ = chmod_cstr(&dir_c, 0o755);
        if !is_oci {
            let x11_dir = format!("{}/X11-unix", params.host_socket_dir);
            let _ = fs::create_dir_all(&x11_dir);
            if let Ok(xc) = to_cstr(&x11_dir, "X11-unix") {
                let _ = chmod_cstr(&xc, 0o1777);
            }
        }

        let validated_proxy_url = sanitize_proxy_url(params.proxy_url.clone())?;
        params.timezone = sanitize_timezone_str(params.timezone.as_deref())?;
        params.tz_posix = sanitize_posix_tz_str(params.tz_posix.as_deref())?;
        let requested_locale = if is_oci {
            None
        } else {
            aegis_proto::locale::normalize_guest_locale(params.locale.as_deref())
                .map(str::to_string)
        };
        let mut prepared_oci =
            prepare_oci_start(self, params, inst_gen, restart_tracker.restart_count)?;
        if prepared_oci.is_some() {
            rollback.volumes_armed = true;
        }

        let canon_helper_dir = self.validate_helper_bin_dir(&params.helper_bin_dir)?;
        let virgl_bin_canon = if is_oci {
            None
        } else {
            self.validate_trusted_helper_exe(
                &canon_helper_dir.join("libaegis_virgl.so"),
                "libaegis_virgl.so",
            )
            .ok()
        };
        let driver_overlay = if is_oci {
            DriverOverlayInfo::default()
        } else if let Some(raw_dir) = params
            .driver_overlay_dir
            .as_deref()
            .map(str::trim)
            .filter(|d| !d.is_empty())
        {
            let canon_dir = canonicalize_driver_overlay_dir(&self.app_data_dir, raw_dir)?;
            inspect_driver_overlay(&canon_dir.to_string_lossy())
        } else {
            DriverOverlayInfo::default()
        };
        let kgsl_eligible = if params.gpu_mode == GpuMode::Auto {
            self.probe.adreno_allows_auto_turnip()
        } else {
            self.probe.has_kgsl
        };
        if !is_oci
            && params.gpu_mode == GpuMode::Auto
            && self.probe.has_kgsl
            && self.probe.adreno_turnip_tier == AdrenoTurnipTier::Unsupported
        {
            let model = self.probe.adreno_gpu_model.as_deref().unwrap_or("unknown");
            eprintln!("[aegisd] Adreno GPU ({model}) is unsupported by Turnip -> skipping Auto Track 1");
        }
        let mut effective_gpu_mode = select_effective_gpu_mode(
            is_oci,
            params.gpu_mode,
            kgsl_eligible,
            virgl_bin_canon.is_some(),
            driver_overlay.has_auto_track1_vk_overlay(),
        );
        if effective_gpu_mode == GpuMode::Track1AdrenoTurnip
            && self.probe.adreno_turnip_tier == AdrenoTurnipTier::Experimental
        {
            let model = self.probe.adreno_gpu_model.as_deref().unwrap_or("unknown");
            eprintln!(
                "[aegisd] Track 1 Turnip active on experimental Adreno GPU ({model}); switch to VirGL if rendering artifacts occur"
            );
        }

        let mut virgl_pid: Option<i32> = None;
        if effective_gpu_mode == GpuMode::Track2VirglVenus {
            virgl_pid = self.try_start_virgl_for_instance(
                params.id,
                virgl_bin_canon.as_deref(),
                &params.host_socket_dir,
            );
            rollback.virgl_pid = virgl_pid;
            if virgl_pid.is_none() {
                effective_gpu_mode = GpuMode::Track3Software;
            }
        }

        let mem_active = self
            .cgroups
            .create_instance_slice(params.id, params.memory_limit_mb)?;
        rollback.cgroup_created = true;
        let _ = self
            .cgroups
            .apply_power_profile(params.id, params.power_profile);

        let oci_uid_range = prepared_oci.as_ref().map(|o| o.uid_range);
        let oci_isolated_net = prepared_oci.as_ref().map(|o| o.isolated_net).unwrap_or(false);
        let desktop_isolated_net = !is_oci
            && params.desktop_network_mode == DesktopNetworkMode::Transparent
            && self.probe.has_netns_tproxy
            && self.has_net_relay();
        let isolated_net = oci_isolated_net || desktop_isolated_net;
        let system_http_proxy = lock_or_recover(&self.host_net_state)
            .system_http_proxy
            .clone();
        let lane_a_uid = oci_uid_range
            .map(|(b, _)| b)
            .unwrap_or_else(|| instance_uid(params.id));
        let use_pid_ns = self.probe.has_pid_ns;
        let use_l3_anchor =
            !is_oci && !use_pid_ns && self.probe.security_tier == SecurityTier::L3LandlockV6;

        let oci_host_root_pids =
            if is_oci && !use_pid_ns && self.probe.security_tier == SecurityTier::L1Stock515 {
                collect_host_uid0_pids(&HashSet::new())
            } else {
                Vec::new()
            };

        let net_sync_pipe = if isolated_net {
            Some(pipe2_cloexec().map_err(|_| "pipe2 for netns sync failed".to_string())?)
        } else {
            None
        };
        let need_oci_notif = is_oci
            && !use_pid_ns
            && matches!(
                self.probe.security_tier,
                SecurityTier::L1Stock515 | SecurityTier::L2LandlockFs
            );
        let oci_notif_pair = if need_oci_notif {
            Some(
                socketpair_unix_cloexec(libc::SOCK_STREAM)
                    .map_err(|_| "socketpair for OCI seccomp user_notif failed".to_string())?,
            )
        } else {
            None
        };
        let (ready_rd, ready_wr) = pipe2_cloexec().map_err(|_| "pipe2 failed".to_string())?;
        let anchor_pair = if use_l3_anchor {
            Some(
                socketpair_unix_cloexec(libc::SOCK_STREAM)
                    .map_err(|_| "socketpair for aegis-anchor failed".to_string())?,
            )
        } else {
            None
        };
        let ov_fd_pair = if overlay_active {
            socketpair_unix_cloexec(libc::SOCK_STREAM).ok()
        } else {
            None
        };

        let sudo_sock_host = format!("{}/sudo.sock", params.host_socket_dir);
        let sudo_listener = if !is_oci {
            let l = bind_container_unix_listener(&sudo_sock_host, lane_a_uid, "sudo.sock")?;
            rollback.track_unlink(sudo_sock_host);
            Some(l)
        } else {
            let _ = fs::remove_file(&sudo_sock_host);
            None
        };

        let oci_ctl_sock_host = format!("{}/oci-ctl.sock", params.host_socket_dir);
        let oci_ctl_listener = if enable_oci_ctl {
            let l = bind_container_unix_listener(&oci_ctl_sock_host, lane_a_uid, "oci-ctl.sock")?;
            rollback.track_unlink(oci_ctl_sock_host);
            Some(l)
        } else {
            let _ = fs::remove_file(&oci_ctl_sock_host);
            None
        };

        let pid_ns_pipes = if use_pid_ns {
            let sync = pipe2_cloexec().map_err(|_| "pipe2 for Tier 2 PID_NS failed".to_string())?;
            let out = pipe2_cloexec().map_err(|_| "pipe2 for Tier 2 PID_NS failed".to_string())?;
            Some((sync, out))
        } else {
            None
        };

        let pod_net_file = prepared_oci.as_mut().and_then(|o| o.pod_net_file.take());
        let empty_vols: &[(String, String, bool)] = &[];
        let empty_argv: &[String] = &[];
        let leader_plan = LeaderBootstrapPlan {
            probe: &self.probe,
            params,
            requested_locale: requested_locale.as_deref(),
            effective_gpu_mode,
            driver_overlay: &driver_overlay,
            lane_a_uid,
            use_pid_ns,
            oci_vol_specs: prepared_oci
                .as_ref()
                .map(|o| o.vol_specs.as_slice())
                .unwrap_or(empty_vols),
            oci_cmd_argv: prepared_oci
                .as_ref()
                .map(|o| o.cmd_argv.as_slice())
                .unwrap_or(empty_argv),
            oci_host_root_pids: &oci_host_root_pids,
            host_proxy_url: validated_proxy_url.as_deref(),
            system_http_proxy: system_http_proxy.as_deref(),
            isolated_net,
        };
        let leader_fds = LeaderPipeFds {
            ready_fd: ready_wr.as_raw_fd(),
            l3_anchor_ctrl: anchor_pair.as_ref().map(|(_, c)| c.as_raw_fd()),
            ov_fd_send: ov_fd_pair.as_ref().map(|(_, c)| c.as_raw_fd()),
            pod_net_fd: pod_net_file.as_ref().map(AsRawFd::as_raw_fd),
            net_sync_rd: net_sync_pipe.as_ref().map(|(r, _)| r.as_raw_fd()),
            oci_notif_send_fd: oci_notif_pair.as_ref().map(|(_, c)| c.as_raw_fd()),
        };

        // SAFETY: `leader_plan` and `leader_fds` are constructed before `fork()` with zero
        // post-fork heap allocation. Child disarms `StartRollbackGuard`, drops parent IPC ends,
        // releases child `OwnedFd` ownership via `into_raw_fd()` before `run_container_leader_child`
        // (which calls `close_fds_from`), and always terminates via `exec*` or `libc::_exit`.
        let pid = unsafe { libc::fork() };
        if pid < 0 {
            return Err("fork container leader failed".into());
        }

        if pid == 0 {
            rollback.disarm();
            drop(ready_rd);
            let _ = ready_wr.into_raw_fd();
            if let Some((p, c)) = anchor_pair {
                drop(p);
                let _ = c.into_raw_fd();
            }
            if let Some((p, c)) = ov_fd_pair {
                drop(p);
                let _ = c.into_raw_fd();
            }
            if let Some((r, w)) = net_sync_pipe {
                drop(w);
                let _ = r.into_raw_fd();
            }
            if let Some((p, c)) = oci_notif_pair {
                drop(p);
                let _ = c.into_raw_fd();
            }
            if let Some(f) = pod_net_file {
                let _ = f.into_raw_fd();
            }
            drop(sudo_listener);
            drop(oci_ctl_listener);

            if let Some(((sync_rd, sync_wr), (out_rd, out_wr))) = pid_ns_pipes {
                drop(sync_wr);
                drop(out_rd);
                let mut b = [0u8; 1];
                let _ = read_fd(sync_rd.as_fd(), &mut b);
                drop(sync_rd);

                if let Err(e) = unshare(libc::CLONE_NEWPID) {
                    drop(out_wr);
                    fail_leader_child_and_exit(
                        leader_fds.ready_fd,
                        &format!("ERR:unshare(CLONE_NEWPID) failed: {e}"),
                    );
                }
                // SAFETY: Single-threaded child forks PID 1 leader inside the fresh PID NS;
                // middle process reports grandchild PID via `out_wr` and exits via `libc::_exit(0)`.
                let gp = unsafe { libc::fork() };
                if gp < 0 {
                    drop(out_wr);
                    fail_leader_child_and_exit(
                        leader_fds.ready_fd,
                        "ERR:fork PID 1 leader failed",
                    );
                }
                if gp > 0 {
                    let _ = write_all_fd(out_wr.as_fd(), &gp.to_ne_bytes());
                    drop(out_wr);
                    // SAFETY: Middle process exits cleanly after handing off grandchild PID;
                    // closing `ready_fd` prevents keeping parent's read end open on error.
                    unsafe {
                        libc::close(leader_fds.ready_fd);
                        libc::_exit(0);
                    }
                }
                drop(out_wr);
            }

            if let Err(e) = run_container_leader_child(leader_plan, leader_fds) {
                fail_leader_child_and_exit(leader_fds.ready_fd, &format!("ERR:{e}"));
            }
            // SAFETY: Leader child finished cleanly without running parent destructors.
            unsafe {
                libc::_exit(0);
            }
        }

        // Parent (aegisd): drop child-only pipe/socket ends & arm post-fork rollback tracking!
        drop(pod_net_file);
        drop(ready_wr);
        let anchor_rd = anchor_pair.map(|(p, c)| {
            drop(c);
            p
        });
        let ov_rd = ov_fd_pair.map(|(p, c)| {
            drop(c);
            p
        });
        let net_sync_wr = net_sync_pipe.map(|(r, w)| {
            drop(r);
            w
        });
        let oci_notif_rd = oci_notif_pair.map(|(p, c)| {
            drop(c);
            p
        });
        let pid_ns_parent = pid_ns_pipes.map(|((sr, sw), (or, ow))| {
            drop(sr);
            drop(ow);
            (sw, or)
        });

        rollback.reap_pid = Some(pid);
        rollback.kill_before_reap = true;
        rollback.track_selinux_restore(params.image_path.clone());
        if overlay_active {
            if let Some(ref dp) = params.overlay_delta_path {
                rollback.track_selinux_restore(dp.clone());
            }
        }

        self.cgroups.attach_pid(params.id, pid, !mem_active)?;
        rollback.kill_before_reap = false;

        let leader_pid = if let Some((sync_wr, out_rd)) = pid_ns_parent {
            let _ = write_all_fd(sync_wr.as_fd(), b"G");
            drop(sync_wr);
            let mut pb = [0u8; 4];
            let mut off = 0usize;
            while off < 4 {
                match read_fd(out_rd.as_fd(), &mut pb[off..]) {
                    Ok(0) => break,
                    Ok(n) => off += n,
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(_) => break,
                }
            }
            drop(out_rd);
            reap_pid_blocking(pid);
            rollback.reap_pid = None;
            if off == 4 {
                i32::from_ne_bytes(pb)
            } else {
                pid
            }
        } else {
            pid
        };

        let mut msg_buf = Vec::new();
        let mut chunk = [0u8; 256];
        loop {
            match read_fd(ready_rd.as_fd(), &mut chunk) {
                Ok(0) => break,
                Ok(n) => msg_buf.extend_from_slice(&chunk[..n]),
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(_) => break,
            }
        }
        drop(ready_rd);

        let ov_upper_fd = ov_rd.and_then(|rd| {
            let f = recv_single_fd(rd.as_raw_fd()).ok();
            drop(rd);
            if let Some(fd) = f {
                rollback.track_fd(fd);
            }
            f
        });

        let ready_str = String::from_utf8_lossy(&msg_buf);
        let (oci_target_uid, oci_target_gid) = parse_ready_signal(&ready_str, lane_a_uid)?;

        let mut oci_net_bridge = None;
        let mut transparent_net_active = false;
        let mut oci_pod_id = None;
        if let Some(sync_wr) = net_sync_wr {
            if is_oci {
                let ports = params
                    .oci
                    .as_ref()
                    .map(|o| o.ports.as_slice())
                    .unwrap_or(&[]);
                let pod_ref = prepared_oci.as_ref().and_then(|o| o.pod_state.as_ref());
                let sname_ref = prepared_oci.as_ref().and_then(|o| o.service_name.as_ref());
                let (bridge, active, pod_id) = wire_oci_net_bridge(
                    self,
                    params.id,
                    leader_pid,
                    ports,
                    validated_proxy_url.as_deref(),
                    pod_ref,
                    sname_ref,
                    sync_wr.as_raw_fd(),
                )?;
                drop(sync_wr);
                oci_net_bridge = Some(bridge);
                transparent_net_active = active;
                oci_pod_id = pod_id;
            } else {
                let (bridge, active) = wire_desktop_net_bridge(
                    self,
                    params.id,
                    leader_pid,
                    &params.published_ports,
                    validated_proxy_url.as_deref(),
                    sync_wr.as_raw_fd(),
                )?;
                drop(sync_wr);
                oci_net_bridge = Some(bridge);
                transparent_net_active = active;
            }
        }

        if let Some(notif_rd) = oci_notif_rd {
            spawn_oci_seccomp_receiver(self, params.id, notif_rd.into_raw_fd(), oci_uid_range);
        }

        let oci_network_mode = params.oci.as_ref().map(|o| o.network_mode);
        let oci_ports = params
            .oci
            .as_ref()
            .map(|o| o.ports.clone())
            .unwrap_or_default();
        let oci_restart_policy = params
            .oci
            .as_ref()
            .map(|o| o.restart_policy)
            .unwrap_or(OciRestartPolicy::No);
        let oci_env_sanitized = params
            .oci
            .as_ref()
            .map(|o| o.env.clone())
            .unwrap_or_default();
        let oci_restart_params = if is_oci {
            Some(build_saved_oci_restart_params(params))
        } else {
            None
        };
        let oci_service_name = prepared_oci.as_ref().and_then(|o| o.service_name.clone());
        let oci_healthcheck = prepared_oci.as_ref().and_then(|o| o.healthcheck.clone());
        let cancel_restart = Arc::new(AtomicBool::new(false));
        let oci_restart_count = restart_tracker.restart_count;

        let initial_health_status = oci_healthcheck.as_ref().map(|_| OciHealthStatus::Starting);
        let oci_health_status = Arc::new(Mutex::new(initial_health_status));
        let oci_health_failing_streak = Arc::new(AtomicU32::new(0));
        let cancel_health = Arc::new(AtomicBool::new(false));

        let sudo_stop = Arc::new(AtomicBool::new(false));
        let sudo_inflight = Arc::new(AtomicUsize::new(0));
        let (sudo_wake_rd, sudo_wake_wr) = make_wake_pair(sudo_listener.is_some());
        let oci_ctl_stop = Arc::new(AtomicBool::new(false));
        let oci_ctl_inflight = Arc::new(AtomicUsize::new(0));
        let (oci_ctl_wake_rd, oci_ctl_wake_wr) = make_wake_pair(oci_ctl_listener.is_some());

        let leader_root_str = format!("/proc/{leader_pid}/root");
        let leader_root = Path::new(&leader_root_str);
        if !is_oci
            && params.gpu_mode == GpuMode::Auto
            && effective_gpu_mode == GpuMode::Track1AdrenoTurnip
            && !guest_has_vulkan_loader(leader_root)
        {
            let (fallback_mode, fallback_vpid) = self.fallback_auto_track1_missing_vulkan_loader(
                params.id,
                leader_pid,
                virgl_bin_canon.as_deref(),
                &params.host_socket_dir,
            );
            effective_gpu_mode = fallback_mode;
            virgl_pid = fallback_vpid;
            rollback.virgl_pid = fallback_vpid;
        }
        let virgl_stop = Arc::new(AtomicBool::new(false));
        let selected_driver_variant = if is_oci {
            None
        } else {
            let guest_libc = detect_guest_libc(leader_root);
            driver_overlay
                .variant_for(guest_libc)
                .filter(|v| v.has_valid_linux_so())
        };

        let inst = RunningInstance {
            id: params.id,
            gen: inst_gen,
            name: params.name.clone(),
            state: InstanceState::Running,
            leader_pid,
            lane_a_uid,
            mem_controller_active: mem_active,
            image_path: params.image_path.clone(),
            overlay_delta_path: if overlay_active {
                params.overlay_delta_path.clone()
            } else {
                None
            },
            host_socket_dir: params.host_socket_dir.clone(),
            audio_token: params.audio_token.clone(),
            presenter_pid: None,
            xlorie_pid: None,
            xlorie_has_xkb: false,
            xlorie_bin: None,
            xlorie_params: None,
            gpu_mode_active: effective_gpu_mode,
            virgl_pid,
            virgl_stop: Arc::clone(&virgl_stop),
            driver_icd_in_container: selected_driver_variant.and_then(|v| v.icd_path.clone()),
            driver_has_dri_so: selected_driver_variant.is_some_and(|v| v.has_dri_so),
            has_sysvshm_shim: !is_oci
                && fs::metadata(format!(
                    "{leader_root_str}/run/aegis/bin/libaegis-sysvshm.so"
                ))
                .map(|m| m.is_file() && m.len() > 0)
                .unwrap_or(false),
            sudo_policy: params.sudo_policy,
            sudo_token: params.sudo_token.clone(),
            proxy_url: validated_proxy_url,
            guest_tz: resolve_guest_tz_in_root(
                leader_root,
                params.timezone.as_deref(),
                params.tz_posix.as_deref(),
            ),
            guest_locale: if is_oci {
                Default::default()
            } else {
                aegis_proto::locale::resolve_guest_locale_in_root(
                    leader_root,
                    requested_locale.as_deref(),
                )
            },
            requested_locale,
            power_profile: params.power_profile,
            pid_ns_active: use_pid_ns,
            sudo_inflight: Arc::clone(&sudo_inflight),
            sudo_stop: Arc::clone(&sudo_stop),
            sudo_wake_wr: Mutex::new(sudo_wake_wr),
            ov_upper_fd,
            anchor_ctrl_fd: anchor_rd.map(|fd| Arc::new(Mutex::new(fd.into_raw_fd()))),
            is_oci,
            oci_uid_range,
            oci_target_uid,
            oci_target_gid,
            oci_network_mode,
            oci_ports: oci_ports.clone(),
            oci_net_bridge,
            oci_pod_id: oci_pod_id.clone(),
            oci_service_name: oci_service_name.clone(),
            transparent_net_active,
            desktop_network_mode: if is_oci {
                DesktopNetworkMode::default()
            } else {
                params.desktop_network_mode
            },
            desktop_published_ports: if is_oci {
                Vec::new()
            } else {
                params.published_ports.clone()
            },
            oci_health_status: Arc::clone(&oci_health_status),
            oci_health_failing_streak: Arc::clone(&oci_health_failing_streak),
            cancel_health: Arc::clone(&cancel_health),
            oci_restart_policy,
            oci_restart_count,
            started_at: Instant::now(),
            cancel_restart: Arc::clone(&cancel_restart),
            oci_env: oci_env_sanitized,
            oci_restart_params,
            oci_ctl_enabled: enable_oci_ctl,
            oci_ctl_token: if enable_oci_ctl {
                params.oci_ctl_token.clone()
            } else {
                None
            },
            oci_ctl_stop: Arc::clone(&oci_ctl_stop),
            oci_ctl_wake_wr: Mutex::new(oci_ctl_wake_wr),
            oci_ctl_inflight: Arc::clone(&oci_ctl_inflight),
            storage_guard_frozen: false,
        };

        let summary_id = params.id;
        let summary_name = params.name.clone();
        let summary_power = params.power_profile;
        let (disk_used_bytes, disk_logical_bytes) =
            file_allocated_and_logical_bytes(&params.image_path);
        let delta_used_bytes = if overlay_active {
            params
                .overlay_delta_path
                .as_deref()
                .map(|p| file_allocated_and_logical_bytes(p).0)
                .unwrap_or(0)
        } else {
            0
        };

        let summary_desktop_net_mode = inst.desktop_network_mode;
        let summary_mirrored_ports = inst
            .oci_net_bridge
            .as_ref()
            .map(|b| b.mirrored_ports())
            .unwrap_or_default();
        {
            lock_or_recover(&self.exited_oci_codes).remove(&summary_id);
            let mut guard = lock_or_recover(&self.instances);
            guard.insert(summary_id, inst);
        }
        rollback.disarm();
        self.wake_storage_guard();

        if let (Some(vp), Some(vbin)) = (virgl_pid, virgl_bin_canon) {
            self.spawn_virgl_reaper(VirglReaperConfig {
                id: summary_id,
                inst_gen,
                initial_pid: vp,
                virgl_bin: vbin.to_string_lossy().into_owned(),
                virgl_sock: format!("{}/virgl.sock", params.host_socket_dir),
                virgl_stop,
            });
        }

        if let Some(listener) = sudo_listener {
            let rt_clone = Arc::clone(self);
            let _ = thread::Builder::new()
                .name(format!("sudo-ct-{summary_id}"))
                .spawn(move || {
                    serve_sudo_socket(
                        rt_clone,
                        summary_id,
                        lane_a_uid,
                        listener,
                        sudo_stop,
                        sudo_wake_rd,
                    );
                });
        }

        if let Some(ctl_listener) = oci_ctl_listener {
            let rt_clone = Arc::clone(self);
            let _ = thread::Builder::new()
                .name(format!("ocictl-ct-{summary_id}"))
                .spawn(move || {
                    serve_oci_ctl_socket(
                        rt_clone,
                        summary_id,
                        lane_a_uid,
                        ctl_listener,
                        oci_ctl_stop,
                        oci_ctl_wake_rd,
                    );
                });
        }

        if let Some(hc_spec) = oci_healthcheck {
            spawn_oci_health_monitor(
                Arc::clone(self),
                summary_id,
                inst_gen,
                oci_target_uid == 0,
                hc_spec,
                Arc::clone(&oci_health_status),
                Arc::clone(&oci_health_failing_streak),
                Arc::clone(&cancel_health),
            );
        }

        if is_oci {
            spawn_oci_reaper(
                Arc::clone(self),
                summary_id,
                inst_gen,
                leader_pid,
                use_pid_ns,
                restart_tracker,
            );
        }

        Ok(InstanceSummary {
            id: summary_id,
            name: summary_name,
            state: InstanceState::Running,
            lane_a_uid,
            security_tier: self.probe.security_tier,
            leader_pid: Some(leader_pid),
            task_count: self.cgroups.list_pids(summary_id).len(),
            memory_bytes: self.cgroups.memory_usage_bytes(summary_id),
            overlay_active,
            presenter_pid: None,
            xlorie_pid: None,
            gpu_mode_active: effective_gpu_mode,
            virgl_pid,
            power_profile: summary_power,
            pid_ns_active: use_pid_ns,
            is_oci,
            oci_network_mode,
            oci_ports,
            oci_uid_base: oci_uid_range.map(|(b, _)| b),
            oci_exit_code: None,
            oci_restart_count,
            oci_crash_loop: false,
            oci_pod_id,
            oci_service_name,
            transparent_net_active,
            desktop_network_mode: summary_desktop_net_mode,
            mirrored_ports: summary_mirrored_ports,
            oci_health_status: initial_health_status,
            oci_health_failing_streak: 0,
            oci_ctl_enabled: enable_oci_ctl,
            disk_used_bytes,
            disk_logical_bytes,
            delta_used_bytes,
            storage_guard_frozen: false,
        })
    }
}
