//! Explicit Opt-In Compose Pod lifecycle: shared `CLONE_NEWNET` holder process,
//! Pod-local sibling DNS, `aegis0` TUN bridge, and member attachment/detachment.

use aegis_proto::PodSummary;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use crate::caps::{close_fds_from, drop_to_lane_a, set_non_dumpable};
use crate::oci_net::{bring_up_loopback, extract_proxy_port, OciNetBridge};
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
            let guard = self.pods.lock().unwrap();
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

        let has_relay = self.net_relay_cfg.lock().unwrap().is_some();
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
            let mut guard = self.pods.lock().unwrap();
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
        let pods: Vec<Arc<PodState>> = self.pods.lock().unwrap().values().cloned().collect();
        let mut out = Vec::with_capacity(pods.len());
        for p in pods {
            let mut member_ids: Vec<u32> = p.members.lock().unwrap().keys().copied().collect();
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
        let pod_opt = self.pods.lock().unwrap().get(pod_id).cloned();
        let Some(pod) = pod_opt else {
            self.cgroups.kill_and_cleanup_pod(pod_id);
            return Ok(());
        };

        pod.stopping.store(true, Ordering::SeqCst);
        loop {
            let member_ids: Vec<u32> = pod.members.lock().unwrap().keys().copied().collect();
            if member_ids.is_empty() {
                break;
            }
            for mid in member_ids {
                let _ = self.stop_instance(mid, 2500);
                pod.members.lock().unwrap().remove(&mid);
            }
        }

        self.pods.lock().unwrap().remove(pod_id);
        pod.bridge.stop();
        self.cgroups.kill_and_cleanup_pod(pod_id);
        terminate_pid_bounded(pod.holder_pid, 300);
        Ok(())
    }

    pub fn stop_all_pods(&self) {
        let ids: Vec<String> = self.pods.lock().unwrap().keys().cloned().collect();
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
        if let Some(pod) = self.pods.lock().unwrap().get(pod_id).cloned() {
            let still_has_service = {
                let mut m = pod.members.lock().unwrap();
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
    let mut p = [-1i32; 2];
    if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err("pipe2 for pod holder failed".into());
    }
    let orig_ppid = unsafe { libc::getpid() };
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(p[0]);
            libc::close(p[1]);
        }
        return Err("fork pod netns holder failed".into());
    }
    if pid == 0 {
        unsafe {
            libc::close(p[0]);
            let _ = libc::setsid();
            let _ = libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0);
            if libc::getppid() != orig_ppid {
                libc::_exit(1);
            }
            set_non_dumpable();
        }
        let setup_res = (|| -> Result<(), String> {
            if unsafe { libc::unshare(libc::CLONE_NEWNET) } != 0 {
                return Err(format!(
                    "pod unshare(CLONE_NEWNET) failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            bring_up_loopback()?;
            Ok(())
        })();
        match setup_res {
            Ok(()) => {
                unsafe {
                    let _ = libc::write(p[1], b"OK".as_ptr() as *const libc::c_void, 2);
                    libc::close(p[1]);
                    let dn =
                        libc::open(b"/dev/null\0".as_ptr() as *const libc::c_char, libc::O_RDWR);
                    if dn >= 0 {
                        let _ = libc::dup2(dn, 0);
                        let _ = libc::dup2(dn, 1);
                        let _ = libc::dup2(dn, 2);
                        if dn > 2 {
                            libc::close(dn);
                        }
                    }
                    close_fds_from(3);
                }
                let _ = drop_to_lane_a(aegis_proto::NOBODY_UID_GID, &[aegis_proto::NOBODY_UID_GID]);
                loop {
                    unsafe {
                        libc::pause();
                    }
                }
            }
            Err(e) => {
                let msg = format!("ERR:{e}");
                unsafe {
                    let _ = libc::write(p[1], msg.as_ptr() as *const libc::c_void, msg.len());
                    libc::close(p[1]);
                    libc::_exit(1);
                }
            }
        }
    }
    unsafe {
        libc::close(p[1]);
    }
    let mut buf = [0u8; 256];
    let n = unsafe { libc::read(p[0], buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
    unsafe {
        libc::close(p[0]);
    }
    let s = String::from_utf8_lossy(&buf[..n.max(0) as usize]);
    if s == "OK" {
        Ok(pid)
    } else {
        terminate_pid_bounded(pid, 200);
        Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
    }
}
