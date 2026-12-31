//! Explicit Opt-In Compose Pod lifecycle: shared `CLONE_NEWNET` holder process,
//! Pod-local sibling DNS, `aegis0` TUN bridge, and member attachment/detachment.

use aegis_proto::PodSummary;
use std::collections::HashMap;
use std::io;
use std::os::unix::io::{AsFd, AsRawFd, IntoRawFd};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use crate::caps::{close_fds_from, drop_to_lane_a, set_non_dumpable};
use crate::oci_net::{bring_up_loopback, extract_proxy_port, OciNetBridge};
use crate::sys::{
    dup2_raw, lock_or_recover, open_raw, pipe2_cloexec, prctl, read_fd, setsid, unshare,
    write_all_fd,
};
use crate::trust::{sanitize_proxy_url, validate_pod_id};
use crate::unix_util::{reap_pid_blocking, terminate_pid_bounded};

use super::{ContainerRuntime, PodState, MAX_ACTIVE_PODS};

impl ContainerRuntime {
    /// Create an explicit Opt-In Pod holding a shared `CLONE_NEWNET` (`pod_net_fd`) +
    /// Pod sibling DNS (`127.0.53.1:53`) + transparent `aegis0` `smoltcp` TUN outbound.
    pub fn create_pod(
        &self,
        pod_id: String,
        name: String,
        net_relay_sock_path: Option<String>,
        net_relay_token: Option<String>,
        proxy_url: Option<String>,
        app_dns_port: Option<u16>,
    ) -> Result<PodSummary, String> {
        if self.shutting_down.load(Ordering::SeqCst) {
            return Err("daemon is shutting down".into());
        }
        validate_pod_id(&pod_id)?;
        if !self.probe.has_net_ns {
            return Err("kernel does not support CLONE_NEWNET for Pods".into());
        }
        if let Some(p) = app_dns_port {
            if p > 0 {
                self.dns_app_port.store(p, Ordering::SeqCst);
            }
        }
        if net_relay_sock_path.is_some() && net_relay_token.is_some() {
            self.update_net_relay(net_relay_sock_path, net_relay_token)?;
        }
        let validated_proxy = sanitize_proxy_url(proxy_url)?;
        let host_proxy_port = extract_proxy_port(validated_proxy.as_deref()).unwrap_or(0);

        {
            let guard = lock_or_recover(&self.pods);
            if guard.contains_key(&pod_id) {
                return Err(format!("pod '{pod_id}' already exists"));
            }
            if guard.len() >= MAX_ACTIVE_PODS {
                return Err(format!("too many active pods (max {MAX_ACTIVE_PODS})"));
            }
        }

        let holder_pid = spawn_pod_netns_holder()?;
        if let Err(e) = self.cgroups.attach_pod_holder_pid(&pod_id, holder_pid) {
            terminate_pid_bounded(holder_pid, 300);
            return Err(format!("attach pod holder to cgroup failed: {e}"));
        }

        let has_relay = lock_or_recover(&self.net_relay_cfg).is_some();
        let enable_tun = self.probe.has_netns_tun && has_relay;
        let pod_bridge_id =
            0x10000u32.saturating_add(self.next_pod_seq.fetch_add(1, Ordering::Relaxed));
        let bridge = match OciNetBridge::start(
            pod_bridge_id,
            holder_pid,
            &[],
            Arc::clone(&self.dns_app_port),
            host_proxy_port,
            enable_tun,
            Arc::clone(&self.net_relay_cfg),
        ) {
            Ok(b) => Arc::new(b),
            Err(e) => {
                self.cgroups.kill_and_cleanup_pod(&pod_id);
                reap_pid_blocking(holder_pid);
                return Err(format!("start pod netns bridge failed: {e}"));
            }
        };

        let tun_active = bridge.tun_active;
        let display_name = if name.trim().is_empty() {
            pod_id.clone()
        } else {
            name.trim().to_string()
        };
        let state = Arc::new(PodState {
            pod_id: pod_id.clone(),
            name: display_name.clone(),
            holder_pid,
            bridge,
            members: Mutex::new(HashMap::new()),
            stopping: AtomicBool::new(false),
        });
        {
            let mut guard = lock_or_recover(&self.pods);
            if self.shutting_down.load(Ordering::SeqCst) {
                state.bridge.stop();
                self.cgroups.kill_and_cleanup_pod(&pod_id);
                reap_pid_blocking(holder_pid);
                return Err("daemon is shutting down".into());
            }
            if guard.contains_key(&pod_id) {
                state.bridge.stop();
                self.cgroups.kill_and_cleanup_pod(&pod_id);
                reap_pid_blocking(holder_pid);
                return Err(format!("pod '{pod_id}' already exists"));
            }
            guard.insert(pod_id.clone(), state);
        }

        Ok(PodSummary {
            pod_id,
            name: display_name,
            holder_pid,
            member_ids: Vec::new(),
            service_hosts: Vec::new(),
            tun_active,
        })
    }

    pub fn list_pods(&self) -> Vec<PodSummary> {
        let pods: Vec<Arc<PodState>> = lock_or_recover(&self.pods).values().cloned().collect();
        let mut out = Vec::with_capacity(pods.len());
        for p in pods {
            let mut member_ids: Vec<u32> = lock_or_recover(&p.members).keys().copied().collect();
            member_ids.sort_unstable();
            out.push(PodSummary {
                pod_id: p.pod_id.clone(),
                name: p.name.clone(),
                holder_pid: p.holder_pid,
                member_ids,
                service_hosts: p.bridge.list_service_hosts(),
                tun_active: p.bridge.tun_active,
            });
        }
        out.sort_by(|a, b| a.pod_id.cmp(&b.pod_id));
        out
    }

    /// Stop an explicit Opt-In Pod: stops every member container cleanly first, then tears down
    /// the shared Pod bridge (`aegis0` TUN + DNS + egress), holder process, and cgroup slice!
    pub fn stop_pod(&self, pod_id: &str) -> Result<(), String> {
        let pod_opt = lock_or_recover(&self.pods).get(pod_id).cloned();
        let Some(pod) = pod_opt else {
            self.cgroups.kill_and_cleanup_pod(pod_id);
            return Ok(());
        };

        pod.stopping.store(true, Ordering::SeqCst);
        loop {
            let member_ids: Vec<u32> = lock_or_recover(&pod.members).keys().copied().collect();
            if member_ids.is_empty() {
                break;
            }
            for mid in member_ids {
                let _ = self.stop_instance(mid, 2500);
                lock_or_recover(&pod.members).remove(&mid);
            }
        }

        lock_or_recover(&self.pods).remove(pod_id);
        pod.bridge.stop();
        self.cgroups.kill_and_cleanup_pod(pod_id);
        terminate_pid_bounded(pod.holder_pid, 300);
        Ok(())
    }

    pub fn stop_all_pods(&self) {
        let ids: Vec<String> = lock_or_recover(&self.pods).keys().cloned().collect();
        for pid in ids {
            let _ = self.stop_pod(&pid);
        }
    }

    pub(super) fn detach_pod_member(
        &self,
        pod_id: &str,
        member_id: u32,
        service_name: Option<&str>,
    ) {
        if let Some(pod) = lock_or_recover(&self.pods).get(pod_id).cloned() {
            let still_has_service = {
                let mut m = lock_or_recover(&pod.members);
                m.remove(&member_id);
                if let Some(sname) = service_name {
                    m.values().any(|v| v.as_deref() == Some(sname))
                } else {
                    false
                }
            };
            if let Some(sname) = service_name {
                if !still_has_service {
                    pod.bridge.unregister_service_host(sname);
                }
            }
        }
    }
}

/// Spawn a tiny sleeping Pod NetNS holder process (`unshare(CLONE_NEWNET)` + `lo` UP,
/// `PR_SET_DUMPABLE=0`, `PR_SET_PDEATHSIG=SIGKILL`, zero capabilities).
fn spawn_pod_netns_holder() -> Result<i32, String> {
    let (p_rd, p_wr) = pipe2_cloexec().map_err(|_| "pipe2 for pod holder failed".to_string())?;
    let orig_ppid = std::process::id() as libc::pid_t;
    // SAFETY: Forking a minimal NetNS holder process that immediately unshares `CLONE_NEWNET`,
    // closes inherited FDs, drops privileges to `nobody`, and either pauses forever or exits via `_exit`.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork pod netns holder failed".into());
    }
    if pid == 0 {
        drop(p_rd);
        let _ = setsid();
        let _ = prctl(
            libc::PR_SET_PDEATHSIG,
            libc::SIGKILL as libc::c_ulong,
            0,
            0,
            0,
        );
        // SAFETY: `getppid` takes no arguments and cannot violate memory safety.
        if unsafe { libc::getppid() } != orig_ppid {
            // SAFETY: Post-fork child exits immediately after parent died before `PR_SET_PDEATHSIG`.
            unsafe {
                libc::_exit(1);
            }
        }
        set_non_dumpable();
        let setup_res = (|| -> Result<(), String> {
            unshare(libc::CLONE_NEWNET)
                .map_err(|e| format!("pod unshare(CLONE_NEWNET) failed: {e}"))?;
            bring_up_loopback()?;
            Ok(())
        })();
        match setup_res {
            Ok(()) => {
                let _ = write_all_fd(p_wr.as_fd(), b"OK");
                drop(p_wr);
                if let Ok(dn) = open_raw(c"/dev/null", libc::O_RDWR, 0) {
                    let dn_raw = dn.as_raw_fd();
                    let _ = dup2_raw(dn_raw, 0);
                    let _ = dup2_raw(dn_raw, 1);
                    let _ = dup2_raw(dn_raw, 2);
                    if dn_raw <= 2 {
                        let _ = dn.into_raw_fd();
                    }
                }
                close_fds_from(3);
                let _ =
                    drop_to_lane_a(aegis_proto::NOBODY_UID_GID, &[aegis_proto::NOBODY_UID_GID]);
                loop {
                    // SAFETY: `pause` takes no arguments and keeps the idle NetNS holder alive until signaled.
                    unsafe {
                        libc::pause();
                    }
                }
            }
            Err(e) => {
                let msg = format!("ERR:{e}");
                let _ = write_all_fd(p_wr.as_fd(), msg.as_bytes());
                drop(p_wr);
                // SAFETY: Post-fork child terminates directly via `_exit` without running parent destructors.
                unsafe {
                    libc::_exit(1);
                }
            }
        }
    }
    drop(p_wr);
    let mut buf = [0u8; 256];
    let n = loop {
        match read_fd(p_rd.as_fd(), &mut buf) {
            Ok(n) => break n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => break 0,
        }
    };
    drop(p_rd);
    let s = String::from_utf8_lossy(&buf[..n]);
    if s == "OK" {
        Ok(pid)
    } else {
        terminate_pid_bounded(pid, 200);
        Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
    }
}
