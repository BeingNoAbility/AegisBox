//! Container startup orchestration (`start_instance`, `start_instance_with_restart`).
//! Rollback guard and stop logic live in `teardown.rs`.

use aegis_proto::{
    instance_uid, GpuMode, InstanceState, InstanceSummary, OciHealthStatus, OciRestartPolicy,
    SecurityTier, StartInstanceParams,
};
use std::collections::HashSet;
use std::ffi::CString;
use std::fs;
use std::os::unix::io::AsRawFd;
use std::os::unix::net::UnixListener;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Instant;

use crate::storage::{check_host_data_reserve, file_allocated_and_logical_bytes, run_e2fsck};
use crate::trust::{
    discover_driver_overlay, resolve_guest_tz_in_root, sanitize_posix_tz_str, sanitize_proxy_url,
    sanitize_timezone_str,
};
use crate::unix_util::{reap_pid_blocking, recv_single_fd, WakePipe};

use super::bootstrap::run_container_leader_child;
use super::display_gpu::{select_effective_gpu_mode, spawn_virgl_server};
use super::health::spawn_oci_health_monitor;
use super::mounts::collect_host_uid0_pids;
use super::oci_ctl_srv::serve_oci_ctl_socket;
use super::start_oci::{
    build_saved_oci_restart_params, prepare_oci_start, spawn_oci_reaper,
    spawn_oci_seccomp_receiver, wire_oci_net_bridge,
};
use super::sudo_srv::serve_sudo_socket;
use super::teardown::StartRollbackGuard;
use super::{zeroize_start_params, ContainerRuntime, OciRestartTracker, RunningInstance};

fn bind_world_unix_listener(path: &str, label: &str) -> Result<UnixListener, String> {
    let _ = fs::remove_file(path);
    let listener = UnixListener::bind(path).map_err(|e| format!("bind {label} failed: {e}"))?;
    let c = CString::new(path).unwrap();
    unsafe {
        let _ = libc::chmod(c.as_ptr(), 0o666);
    }
    let _ = listener.set_nonblocking(true);
    Ok(listener)
}

impl ContainerRuntime {
    pub fn start_instance(
        self: &Arc<Self>,
        params: StartInstanceParams,
    ) -> Result<InstanceSummary, String> {
        if let Some(flag) = self.pending_restarts.lock().unwrap().remove(&params.id) {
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
        let _lc_guard = lc_mu.lock().unwrap();

        if self.shutting_down.load(Ordering::SeqCst) {
            return Err("daemon is shutting down".into());
        }
        if let Some(ref cf) = pending_cancel {
            {
                let mut pr = self.pending_restarts.lock().unwrap();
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
        } else if let Some(flag) = self.pending_restarts.lock().unwrap().remove(&params.id) {
            flag.store(true, Ordering::SeqCst);
        }

        if self.instances.lock().unwrap().contains_key(&params.id) {
            return Err(format!("instance {} is already running", params.id));
        }

        let inst_gen = self.next_inst_gen.fetch_add(1, Ordering::Relaxed);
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
        if params.net_relay_sock_path.is_some() && params.net_relay_token.is_some() {
            self.update_net_relay(
                params.net_relay_sock_path.clone(),
                params.net_relay_token.clone(),
            )?;
        }

        let enable_oci_ctl = !is_oci && params.enable_oci_ctl;
        if enable_oci_ctl {
            let tok_ok = params
                .oci_ctl_token
                .as_deref()
                .map(|t| t.len() >= 32)
                .unwrap_or(false);
            if !tok_ok {
                return Err("fail-closed: enable_oci_ctl requires >= 32-char oci_ctl_token".into());
            }
        }

        fs::create_dir_all(&params.host_socket_dir)
            .map_err(|e| format!("create host_socket_dir failed: {e}"))?;
        let dir_c = CString::new(params.host_socket_dir.as_str()).unwrap();
        unsafe {
            let _ = libc::chmod(dir_c.as_ptr(), 0o755);
        }
        if !is_oci {
            let x11_dir = format!("{}/X11-unix", params.host_socket_dir);
            let _ = fs::create_dir_all(&x11_dir);
            if let Ok(xc) = CString::new(x11_dir.as_str()) {
                unsafe {
                    let _ = libc::chmod(xc.as_ptr(), 0o1777);
                }
            }
        }

        let validated_proxy_url = sanitize_proxy_url(params.proxy_url.clone())?;
        params.timezone = sanitize_timezone_str(params.timezone.as_deref())?;
        params.tz_posix = sanitize_posix_tz_str(params.tz_posix.as_deref())?;
        let requested_locale = if is_oci { None } else {
            aegis_proto::locale::normalize_guest_locale(params.locale.as_deref()).map(str::to_string)
        };
        let prepared_oci =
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
        let mut effective_gpu_mode = select_effective_gpu_mode(
            is_oci,
            params.gpu_mode,
            self.probe.has_kgsl,
            virgl_bin_canon.is_some(),
        );

        let mut virgl_pid: Option<i32> = None;
        if effective_gpu_mode == GpuMode::Track2VirglVenus {
            if let Some(ref vbin) = virgl_bin_canon {
                let virgl_sock = format!("{}/virgl.sock", params.host_socket_dir);
                let _ = fs::remove_file(&virgl_sock);
                match spawn_virgl_server(&vbin.to_string_lossy(), &virgl_sock) {
                    Ok(vp) => {
                        if let Err(e) = self.cgroups.attach_helper_pid(params.id, vp) {
                            eprintln!(
                                "[aegisd] warning: attach virgl pid {vp} to helpers cgroup failed: {e}"
                            );
                        }
                        virgl_pid = Some(vp);
                        rollback.virgl_pid = Some(vp);
                    }
                    Err(e) => eprintln!("[aegisd] Track 2 virgl_test_server warning: {e}"),
                }
            }
            if virgl_pid.is_none() {
                effective_gpu_mode = GpuMode::Track3Software;
            }
        }

        let (driver_icd_in_container, driver_has_dri_so) = params
            .driver_overlay_dir
            .as_deref()
            .filter(|d| !d.is_empty() && Path::new(d).is_dir())
            .map(discover_driver_overlay)
            .unwrap_or((None, false));

        let mem_active = self
            .cgroups
            .create_instance_slice(params.id, params.memory_limit_mb)?;
        rollback.cgroup_created = true;
        let _ = self
            .cgroups
            .apply_power_profile(params.id, params.power_profile);

        let oci_uid_range = prepared_oci.as_ref().map(|o| o.uid_range);
        let oci_isolated_net = prepared_oci.as_ref().map(|o| o.isolated_net).unwrap_or(false);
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

        let mut oci_net_sync_pipe = [-1i32; 2];
        if oci_isolated_net {
            if unsafe { libc::pipe2(oci_net_sync_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
                return Err("pipe2 for OCI netns sync failed".into());
            }
            rollback.track_pair(oci_net_sync_pipe);
        }

        let need_oci_notif = is_oci
            && !use_pid_ns
            && matches!(
                self.probe.security_tier,
                SecurityTier::L1Stock515 | SecurityTier::L2LandlockFs
            );
        let mut oci_notif_pair = [-1i32; 2];
        if need_oci_notif {
            if unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    oci_notif_pair.as_mut_ptr(),
                )
            } != 0
            {
                return Err("socketpair for OCI seccomp user_notif failed".into());
            }
            rollback.track_pair(oci_notif_pair);
        }

        let mut ready_pipe = [-1i32; 2];
        if unsafe { libc::pipe2(ready_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return Err("pipe2 failed".into());
        }
        rollback.track_pair(ready_pipe);

        let mut anchor_pair = [-1i32; 2];
        if use_l3_anchor {
            if unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    anchor_pair.as_mut_ptr(),
                )
            } != 0
            {
                return Err("socketpair for aegis-anchor failed".into());
            }
            rollback.track_pair(anchor_pair);
        }

        let mut ov_fd_pair = [-1i32; 2];
        if overlay_active
            && unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    ov_fd_pair.as_mut_ptr(),
                )
            } == 0
        {
            rollback.track_pair(ov_fd_pair);
        }

        let sudo_sock_host = format!("{}/sudo.sock", params.host_socket_dir);
        let sudo_listener = if !is_oci {
            let l = bind_world_unix_listener(&sudo_sock_host, "sudo.sock")?;
            rollback.track_unlink(sudo_sock_host.clone());
            Some(l)
        } else {
            let _ = fs::remove_file(&sudo_sock_host);
            None
        };

        let oci_ctl_sock_host = format!("{}/oci-ctl.sock", params.host_socket_dir);
        let oci_ctl_listener = if enable_oci_ctl {
            let l = bind_world_unix_listener(&oci_ctl_sock_host, "oci-ctl.sock")?;
            rollback.track_unlink(oci_ctl_sock_host.clone());
            Some(l)
        } else {
            let _ = fs::remove_file(&oci_ctl_sock_host);
            None
        };

        let mut pid_sync_pipe = [-1i32; 2];
        let mut pid_out_pipe = [-1i32; 2];
        if use_pid_ns {
            if unsafe { libc::pipe2(pid_sync_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
                || unsafe { libc::pipe2(pid_out_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
            {
                rollback.track_pair(pid_sync_pipe);
                rollback.track_pair(pid_out_pipe);
                return Err("pipe2 for Tier 2 PID_NS failed".into());
            }
            rollback.track_pair(pid_sync_pipe);
            rollback.track_pair(pid_out_pipe);
        }

        let pid = unsafe { libc::fork() };
        if pid < 0 {
            return Err("fork container leader failed".into());
        }

        if pid == 0 {
            // Child never runs parent's StartRollbackGuard Drop (defense-in-depth for debug builds).
            rollback.disarm();
            unsafe {
                libc::close(ready_pipe[0]);
                if anchor_pair[0] >= 0 {
                    libc::close(anchor_pair[0]);
                }
                if ov_fd_pair[0] >= 0 {
                    libc::close(ov_fd_pair[0]);
                }
                if oci_net_sync_pipe[1] >= 0 {
                    libc::close(oci_net_sync_pipe[1]);
                }
                if oci_notif_pair[0] >= 0 {
                    libc::close(oci_notif_pair[0]);
                }
            }
            drop(sudo_listener);
            drop(oci_ctl_listener);

            if use_pid_ns {
                unsafe {
                    libc::close(pid_sync_pipe[1]);
                    libc::close(pid_out_pipe[0]);
                    let mut b = [0u8; 1];
                    let _ = libc::read(pid_sync_pipe[0], b.as_mut_ptr() as *mut libc::c_void, 1);
                    libc::close(pid_sync_pipe[0]);
                }
                if unsafe { libc::unshare(libc::CLONE_NEWPID) } != 0 {
                    let msg = format!(
                        "ERR:unshare(CLONE_NEWPID) failed: {}",
                        std::io::Error::last_os_error()
                    );
                    unsafe {
                        let _ = libc::write(
                            ready_pipe[1],
                            msg.as_ptr() as *const libc::c_void,
                            msg.len(),
                        );
                        libc::close(ready_pipe[1]);
                        libc::close(pid_out_pipe[1]);
                        libc::_exit(1);
                    }
                }
                let gp = unsafe { libc::fork() };
                if gp < 0 {
                    let msg = "ERR:fork PID 1 leader failed";
                    unsafe {
                        let _ = libc::write(
                            ready_pipe[1],
                            msg.as_ptr() as *const libc::c_void,
                            msg.len(),
                        );
                        libc::close(ready_pipe[1]);
                        libc::close(pid_out_pipe[1]);
                        libc::_exit(1);
                    }
                }
                if gp > 0 {
                    let gp_bytes = gp.to_ne_bytes();
                    unsafe {
                        let _ = libc::write(
                            pid_out_pipe[1],
                            gp_bytes.as_ptr() as *const libc::c_void,
                            4,
                        );
                        libc::close(pid_out_pipe[1]);
                        libc::close(ready_pipe[1]);
                        libc::_exit(0);
                    }
                }
                unsafe {
                    libc::close(pid_out_pipe[1]);
                }
            }

            let empty_vols: &[(String, String, bool)] = &[];
            let empty_argv: &[String] = &[];
            let res = run_container_leader_child(
                &self.probe,
                params,
                requested_locale.as_deref(),
                effective_gpu_mode,
                lane_a_uid,
                use_pid_ns,
                ready_pipe[1],
                if use_l3_anchor {
                    Some(anchor_pair[1])
                } else {
                    None
                },
                if ov_fd_pair[1] >= 0 {
                    Some(ov_fd_pair[1])
                } else {
                    None
                },
                prepared_oci
                    .as_ref()
                    .map(|o| o.vol_specs.as_slice())
                    .unwrap_or(empty_vols),
                prepared_oci
                    .as_ref()
                    .map(|o| o.cmd_argv.as_slice())
                    .unwrap_or(empty_argv),
                &oci_host_root_pids,
                validated_proxy_url.as_deref(),
                prepared_oci
                    .as_ref()
                    .and_then(|o| o.pod_net_file.as_ref().map(|f| f.as_raw_fd())),
                if oci_net_sync_pipe[0] >= 0 {
                    Some(oci_net_sync_pipe[0])
                } else {
                    None
                },
                if oci_notif_pair[1] >= 0 {
                    Some(oci_notif_pair[1])
                } else {
                    None
                },
            );
            if let Err(e) = res {
                let msg = format!("ERR:{e}");
                unsafe {
                    let _ = libc::write(
                        ready_pipe[1],
                        msg.as_ptr() as *const libc::c_void,
                        msg.len(),
                    );
                    libc::close(ready_pipe[1]);
                    libc::_exit(1);
                }
            }
            unsafe {
                libc::_exit(0);
            }
        }

        // Parent (aegisd): close child-only pipe/socket ends & arm post-fork rollback tracking!
        let mut prepared_oci = prepared_oci;
        if let Some(ref mut po) = prepared_oci {
            po.pod_net_file = None;
        }
        rollback.close_and_untrack_fd(ready_pipe[1]);
        rollback.close_and_untrack_fd(anchor_pair[1]);
        rollback.close_and_untrack_fd(ov_fd_pair[1]);
        rollback.close_and_untrack_fd(oci_net_sync_pipe[0]);
        rollback.close_and_untrack_fd(oci_notif_pair[1]);
        rollback.close_and_untrack_fd(pid_sync_pipe[0]);
        rollback.close_and_untrack_fd(pid_out_pipe[1]);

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

        let leader_pid = if use_pid_ns {
            unsafe {
                let _ = libc::write(pid_sync_pipe[1], b"G".as_ptr() as *const libc::c_void, 1);
            }
            rollback.close_and_untrack_fd(pid_sync_pipe[1]);
            let mut pb = [0u8; 4];
            let mut off = 0usize;
            while off < 4 {
                let n = unsafe {
                    libc::read(
                        pid_out_pipe[0],
                        pb[off..].as_mut_ptr() as *mut libc::c_void,
                        4 - off,
                    )
                };
                if n <= 0 {
                    break;
                }
                off += n as usize;
            }
            rollback.close_and_untrack_fd(pid_out_pipe[0]);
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
            let n = unsafe {
                libc::read(
                    ready_pipe[0],
                    chunk.as_mut_ptr() as *mut libc::c_void,
                    chunk.len(),
                )
            };
            if n <= 0 {
                break;
            }
            msg_buf.extend_from_slice(&chunk[..n as usize]);
        }
        rollback.close_and_untrack_fd(ready_pipe[0]);

        let ov_upper_fd = if ov_fd_pair[0] >= 0 {
            let f = recv_single_fd(ov_fd_pair[0]).ok();
            rollback.close_and_untrack_fd(ov_fd_pair[0]);
            if let Some(fd) = f {
                rollback.track_fd(fd);
            }
            f
        } else {
            None
        };

        let ready_str = String::from_utf8_lossy(&msg_buf).to_string();
        let (ready_ok, oci_target_uid, oci_target_gid) = if ready_str == "OK" {
            (true, lane_a_uid, lane_a_uid)
        } else if let Some(ug_str) = ready_str.strip_prefix("OK:") {
            let mut parts = ug_str.trim().split(':');
            let u = parts
                .next()
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(lane_a_uid);
            let g = parts
                .next()
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(u);
            (true, u, g)
        } else {
            (false, lane_a_uid, lane_a_uid)
        };
        if !ready_ok {
            return Err(format!(
                "container start failed: {}",
                ready_str.strip_prefix("ERR:").unwrap_or(&ready_str)
            ));
        }

        let mut oci_net_bridge = None;
        let mut oci_tun_active = false;
        let mut oci_pod_id = None;
        if oci_isolated_net {
            let ports = params
                .oci
                .as_ref()
                .map(|o| o.ports.as_slice())
                .unwrap_or(&[]);
            let pod_ref = prepared_oci.as_ref().and_then(|o| o.pod_state.as_ref());
            let sname_ref = prepared_oci.as_ref().and_then(|o| o.service_name.as_ref());
            let (bridge, tun_active, pod_id) = wire_oci_net_bridge(
                self,
                params.id,
                leader_pid,
                ports,
                validated_proxy_url.as_deref(),
                pod_ref,
                sname_ref,
                oci_net_sync_pipe[1],
            )?;
            rollback.close_and_untrack_fd(oci_net_sync_pipe[1]);
            oci_net_bridge = Some(bridge);
            oci_tun_active = tun_active;
            oci_pod_id = pod_id;
        }

        if need_oci_notif && oci_notif_pair[0] >= 0 {
            rollback.untrack_fd(oci_notif_pair[0]);
            spawn_oci_seccomp_receiver(self, params.id, oci_notif_pair[0], oci_uid_range);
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
        let (sudo_wake_rd, sudo_wake_wr) = if sudo_listener.is_some() {
            WakePipe::new()
                .ok()
                .map(|w| {
                    let (r, wr) = w.into_parts();
                    (Some(r), Some(wr))
                })
                .unwrap_or((None, None))
        } else {
            (None, None)
        };
        let oci_ctl_stop = Arc::new(AtomicBool::new(false));
        let oci_ctl_inflight = Arc::new(AtomicUsize::new(0));
        let (oci_ctl_wake_rd, oci_ctl_wake_wr) = if oci_ctl_listener.is_some() {
            WakePipe::new()
                .ok()
                .map(|w| {
                    let (r, wr) = w.into_parts();
                    (Some(r), Some(wr))
                })
                .unwrap_or((None, None))
        } else {
            (None, None)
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
            driver_icd_in_container,
            driver_has_dri_so,
            has_sysvshm_shim: !is_oci
                && fs::metadata(format!(
                    "/proc/{leader_pid}/root/run/aegis/bin/libaegis-sysvshm.so"
                ))
                .map(|m| m.is_file() && m.len() > 0)
                .unwrap_or(false),
            sudo_policy: params.sudo_policy,
            sudo_token: params.sudo_token.clone(),
            proxy_url: validated_proxy_url,
            guest_tz: resolve_guest_tz_in_root(
                Path::new(&format!("/proc/{leader_pid}/root")),
                params.timezone.as_deref(),
                params.tz_posix.as_deref(),
            ),
            guest_locale: if is_oci { Default::default() } else {
                aegis_proto::locale::resolve_guest_locale_in_root(
                    Path::new(&format!("/proc/{leader_pid}/root")), requested_locale.as_deref(),
                )
            },
            requested_locale,
            power_profile: params.power_profile,
            pid_ns_active: use_pid_ns,
            sudo_inflight: Arc::clone(&sudo_inflight),
            sudo_stop: Arc::clone(&sudo_stop),
            sudo_wake_wr: Mutex::new(sudo_wake_wr),
            ov_upper_fd,
            anchor_ctrl_fd: if use_l3_anchor {
                Some(Arc::new(Mutex::new(anchor_pair[0])))
            } else {
                None
            },
            is_oci,
            oci_uid_range,
            oci_target_uid,
            oci_target_gid,
            oci_network_mode,
            oci_ports: oci_ports.clone(),
            oci_net_bridge,
            oci_pod_id: oci_pod_id.clone(),
            oci_service_name: oci_service_name.clone(),
            oci_tun_active,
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

        {
            self.exited_oci_codes.lock().unwrap().remove(&summary_id);
            let mut guard = self.instances.lock().unwrap();
            guard.insert(summary_id, inst);
        }
        rollback.disarm();
        self.wake_storage_guard();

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
            oci_tun_active,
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
