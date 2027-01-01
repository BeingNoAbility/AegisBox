//! Explicit Opt-In Compose Pod lifecycle: shared `CLONE_NEWNET` holder process,
//! Pod-local sibling DNS, unified `TproxyEngine` transparent egress, and member attachment/detachment.

use aegis_proto::{OciPortMapping, PodSummary};
use std::collections::HashMap;
use std::fs;
use std::io;
use std::os::unix::io::{AsFd, AsRawFd, IntoRawFd};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use crate::caps::{close_fds_from, drop_to_lane_a, set_non_dumpable};
use crate::oci_net::{
    bring_up_loopback, extract_proxy_port, validate_port_slice, OciNetBridge, OciNetBridgeOpts,
};
use crate::sys::{
    dup2_raw, lock_or_recover, open_raw, pipe2_cloexec, prctl, read_fd, setsid, unshare,
    write_all_fd,
};
use crate::tproxy::NetRelayConfig;
use crate::trust::{sanitize_proxy_url, validate_pod_id};
use crate::unix_util::{reap_pid_blocking, terminate_pid_bounded};
use crate::vpn_bridge::VpnProxyBridge;

use super::{ContainerRuntime, PodState, MAX_ACTIVE_PODS};

impl ContainerRuntime {
    /// Validate and update the active App `0700` reverse-connect `AF_UNIX` net relay config.
    pub fn update_net_relay(
        &self,
        sock_path: Option<String>,
        token: Option<String>,
    ) -> Result<(), String> {
        let Some(sp) = sock_path
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
        else {
            *lock_or_recover(&self.net_relay_cfg) = None;
            return Ok(());
        };
        let Some(tok) = token
            .map(|t| t.trim().to_string())
            .filter(|t| t.len() == 64)
        else {
            return Err("net_relay_token must be a 64-char hex 256-bit token".into());
        };
        let run_root = PathBuf::from(&self.app_data_dir).join("cache/run");
        let run_canon = fs::canonicalize(&run_root)
            .map_err(|e| format!("canonicalize cache/run failed: {e}"))?;
        let sock_p = Path::new(&sp);
        let parent = sock_p
            .parent()
            .ok_or_else(|| "invalid net_relay_sock_path".to_string())?;
        let parent_canon = fs::canonicalize(parent)
            .map_err(|e| format!("canonicalize net_relay_sock parent failed: {e}"))?;
        if !parent_canon.starts_with(&run_canon) {
            return Err(format!(
                "net_relay_sock_path {} escapes {}",
                sp,
                run_canon.display()
            ));
        }
        let fname = sock_p
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|n| !n.is_empty() && !n.contains('/') && *n != "." && *n != "..")
            .ok_or_else(|| "invalid net_relay_sock filename".to_string())?;
        let safe_path = parent_canon.join(fname).to_string_lossy().into_owned();
        *lock_or_recover(&self.net_relay_cfg) = Some(NetRelayConfig {
            sock_path: safe_path,
            token: tok,
            expected_app_uid: self.expected_app_uid,
        });
        Ok(())
    }

    pub fn has_net_relay(&self) -> bool {
        lock_or_recover(&self.net_relay_cfg).is_some()
    }

    pub fn update_host_network_state(
        &self,
        has_ipv6: bool,
        network_generation: u64,
        system_http_proxy: Option<String>,
    ) -> Result<(), String> {
        let sanitized_proxy = sanitize_system_http_proxy(system_http_proxy)?;
        self.host_nic_cache.refresh_in_host_netns();
        {
            let mut st = lock_or_recover(&self.host_net_state);
            st.has_ipv6 = has_ipv6;
            st.network_generation = network_generation;
            st.system_http_proxy = sanitized_proxy;
        }
        let inst_bridges: Vec<Arc<OciNetBridge>> = {
            let guard = lock_or_recover(&self.instances);
            guard
                .values()
                .filter(|i| i.oci_pod_id.is_none())
                .filter_map(|i| i.oci_net_bridge.clone())
                .collect()
        };
        for br in inst_bridges {
            br.notify_host_network_state(has_ipv6, network_generation);
        }
        let pod_bridges: Vec<Arc<OciNetBridge>> = {
            let guard = lock_or_recover(&self.pods);
            guard.values().map(|p| Arc::clone(&p.bridge)).collect()
        };
        for br in pod_bridges {
            br.notify_host_network_state(has_ipv6, network_generation);
        }
        Ok(())
    }

    pub fn update_published_ports(
        &self,
        id: u32,
        ports: Vec<OciPortMapping>,
    ) -> Result<(), String> {
        validate_port_slice(&ports)?;
        let lc_mu = self.lifecycle_mutex(id);
        let _lc_guard = lock_or_recover(&lc_mu);
        let bridge = {
            let guard = lock_or_recover(&self.instances);
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.is_oci {
                return Err("UpdatePublishedPorts is only supported on Desktop instances".into());
            }
            inst.oci_net_bridge.clone().ok_or_else(|| {
                format!("instance {id} has no isolated NetNS bridge (running in HostShared mode)")
            })?
        };
        bridge.replace_published_ports(id, &ports)?;
        if let Some(inst) = lock_or_recover(&self.instances).get_mut(&id) {
            inst.desktop_published_ports = ports;
        }
        Ok(())
    }

    pub fn set_vpn_bridge(&self, bridge: Arc<VpnProxyBridge>) {
        *lock_or_recover(&self.vpn_bridge) = Some(bridge);
    }

    pub fn vpn_bridge_url(&self) -> Option<String> {
        lock_or_recover(&self.vpn_bridge)
            .as_ref()
            .map(|b| b.proxy_url())
    }

    pub fn update_vpn_proxy_bridge(
        &self,
        sock_path: Option<String>,
        token: Option<String>,
    ) -> Result<(), String> {
        let bridge = lock_or_recover(&self.vpn_bridge).clone();
        let Some(b) = bridge else {
            return Err("vpn proxy bridge is not active".into());
        };
        b.update_target(&self.app_data_dir, self.expected_app_uid, sock_path, token)
    }

    pub fn update_proxy_url(&self, id: u32, proxy_url: Option<String>) -> Result<(), String> {
        let validated = sanitize_proxy_url(proxy_url)?;
        let mut guard = lock_or_recover(&self.instances);
        let inst = guard
            .get_mut(&id)
            .ok_or_else(|| format!("instance {id} is not running"))?;
        if let Some(ref br) = inst.oci_net_bridge {
            let host_port = extract_proxy_port(validated.as_deref()).unwrap_or(0);
            br.update_host_proxy_port(host_port);
        }
        if let Some(ref mut rp) = inst.oci_restart_params {
            rp.proxy_url = validated.clone();
        }
        inst.proxy_url = validated;
        Ok(())
    }

    /// Create an explicit Opt-In Pod holding a shared `CLONE_NEWNET` (`pod_net_fd`) +
    /// Pod sibling DNS (`127.0.53.1:53`) + unified `TproxyEngine` transparent egress.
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

        let enable_tproxy = self.probe.has_netns_tproxy && self.has_net_relay();
        let pod_bridge_id =
            0x10000u32.saturating_add(self.next_pod_seq.fetch_add(1, Ordering::Relaxed));
        let bridge = match OciNetBridge::start(
            OciNetBridgeOpts {
                inst_id: pod_bridge_id,
                leader_pid: holder_pid,
                app_dns_port: Arc::clone(&self.dns_app_port),
                initial_host_proxy_port: host_proxy_port,
                enable_tproxy,
                allow_ipv6: self.probe.has_netns_tproxy_v6,
                enable_mirror: false,
                host_net_state: Arc::clone(&self.host_net_state),
                host_nic_cache: Arc::clone(&self.host_nic_cache),
                relay_cfg: Arc::clone(&self.net_relay_cfg),
            },
            &[],
        ) {
            Ok(b) => Arc::new(b),
            Err(e) => {
                self.cgroups.kill_and_cleanup_pod(&pod_id);
                reap_pid_blocking(holder_pid);
                return Err(format!("start pod netns bridge failed: {e}"));
            }
        };

        let transparent_net_active = bridge.transparent_net_active;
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
            transparent_net_active,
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
                transparent_net_active: p.bridge.transparent_net_active,
            });
        }
        out.sort_by(|a, b| a.pod_id.cmp(&b.pod_id));
        out
    }

    /// Stop an explicit Opt-In Pod: stops every member container cleanly first, then tears down
    /// the shared Pod bridge (`TproxyEngine` + DNS + egress), holder process, and cgroup slice!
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

/// Sanitize an optional non-VPN Android Wi-Fi HTTP proxy URL (`http://` or `https://` only,
/// zero ASCII control characters or whitespace, bounded length).
pub(crate) fn sanitize_system_http_proxy(raw: Option<String>) -> Result<Option<String>, String> {
    let Some(s) = raw else {
        return Ok(None);
    };
    let trimmed = s.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.len() > 256 || trimmed.bytes().any(|b| b <= 0x20 || b == 0x7F) {
        return Err(
            "invalid system_http_proxy: control characters, whitespace, or excessive length".into(),
        );
    }
    let rest = if let Some(r) = trimmed.strip_prefix("http://") {
        r
    } else if let Some(r) = trimmed.strip_prefix("https://") {
        r
    } else {
        return Err("invalid system_http_proxy: scheme must be http:// or https://".into());
    };
    if rest.is_empty() {
        return Err("invalid system_http_proxy: missing host".into());
    }
    Ok(Some(trimmed.to_string()))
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
