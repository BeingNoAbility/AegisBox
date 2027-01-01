//! Unified `OciNetBridge` lifecycle for Desktop (`Transparent`), standalone OCI (`IsolatedNetNs`),
//! and Opt-In Compose Pods: per-NetNS DNS/egress/dialer thread, `TproxyEngine` transparent relay +
//! localhost port mirroring, and live-updatable published host TCP/UDP ports.

use aegis_proto::{MirroredPortEntry, OciPortMapping, OciPortProtocol, DNS_FORWARD_BIND_ADDR};
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::AsFd;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::sys::{lock_or_recover, open_cloexec, setns, to_cstr};
use crate::tproxy::{
    HostNetworkState, HostNicCache, NetRelayConfig, TproxyEngine, TproxyNetnsConfig,
};
use crate::unix_util::WakePipe;

use super::dns::{serve_netns_dns_tcp, serve_netns_dns_udp};
use super::port_fwd::{serve_netns_egress, serve_published_port, serve_published_udp_port};
use super::{
    finish_nonblocking_connect, initiate_nonblocking_loopback_connect, validate_port_slice,
    WakeReadEnd, MAX_PUBLISHED_PORTS,
};

pub(super) enum NetNsCmd {
    /// Initiates a non-blocking TCP connect inside the container/Pod NetNS and returns the
    /// in-progress socket immediately so a slow backend NEVER head-of-line blocks `oci-netns`!
    InitiateTcpConnect {
        port: u16,
        reply: mpsc::SyncSender<Result<TcpStream, String>>,
    },
    OpenUdpSession {
        port: u16,
        reply: mpsc::SyncSender<Result<UdpSocket, String>>,
    },
    Shutdown,
}

struct MemberPortGroup {
    stop: Arc<AtomicBool>,
    wake_wr: Option<File>,
    threads: Vec<JoinHandle<()>>,
    ports: Vec<OciPortMapping>,
}

impl MemberPortGroup {
    fn stop_and_join(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        WakePipe::signal_and_close(&mut self.wake_wr);
        for h in self.threads.drain(..) {
            let _ = h.join();
        }
    }
}

fn insert_excluded_tcp_ports(set: &mut HashSet<u16>, ports: &[OciPortMapping]) {
    for p in ports {
        if p.protocol == OciPortProtocol::Tcp {
            set.insert(p.host_port);
            set.insert(p.container_port);
        }
    }
}

/// Configuration for starting a unified `OciNetBridge` on a Desktop, OCI, or Pod `CLONE_NEWNET`.
pub struct OciNetBridgeOpts {
    pub inst_id: u32,
    pub leader_pid: i32,
    pub app_dns_port: Arc<AtomicU16>,
    pub initial_host_proxy_port: u16,
    pub enable_tproxy: bool,
    pub allow_ipv6: bool,
    pub enable_mirror: bool,
    pub host_net_state: Arc<Mutex<HostNetworkState>>,
    pub host_nic_cache: Arc<HostNicCache>,
    pub relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
}

pub struct OciNetBridge {
    pub egress_port: u16,
    pub transparent_net_active: bool,
    tproxy_v6_capable: bool,
    dns_allow_ipv6: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    wake_wr: Mutex<Option<File>>,
    dial_tx: Mutex<Option<mpsc::Sender<NetNsCmd>>>,
    host_proxy_port: Arc<AtomicU16>,
    service_hosts: Arc<Mutex<HashSet<String>>>,
    excluded_mirror_ports: Arc<Mutex<HashSet<u16>>>,
    tproxy_engine: Mutex<Option<TproxyEngine>>,
    member_ports: Mutex<HashMap<u32, MemberPortGroup>>,
    bg_threads: Mutex<Vec<JoinHandle<()>>>,
}

impl OciNetBridge {
    pub fn start(opts: OciNetBridgeOpts, ports: &[OciPortMapping]) -> Result<Self, String> {
        validate_port_slice(ports)?;

        let inst_id = opts.inst_id;
        let leader_pid = opts.leader_pid;

        // Open container/Pod's network namespace FD wrapped in RAII OwnedFd (zero FD leak on error).
        let ns_path = to_cstr(&format!("/proc/{leader_pid}/ns/net"), "netns path")?;
        let net_fd = open_cloexec(&ns_path, libc::O_RDONLY, 0)
            .map_err(|e| format!("open /proc/{leader_pid}/ns/net failed: {e}"))?;
        let tproxy_net_fd = if opts.enable_tproxy {
            Some(
                open_cloexec(&ns_path, libc::O_RDONLY, 0)
                    .map_err(|e| format!("open /proc/{leader_pid}/ns/net for tproxy failed: {e}"))?,
            )
        } else {
            None
        };

        let (wake_rd_file, wake_wr) = WakePipe::new()?.into_parts();
        let wake_rd = Arc::new(WakeReadEnd(wake_rd_file));

        let stop = Arc::new(AtomicBool::new(false));
        let stop_dial = Arc::clone(&stop);

        // Spawn single dedicated thread that enters container/Pod's CLONE_NEWNET ONCE, binds
        // DNS + egress sockets, sends them back, and serves container-local dials.
        let (setup_tx, setup_rx) =
            mpsc::sync_channel::<Result<(UdpSocket, Option<TcpListener>, TcpListener, u16), String>>(
                1,
            );
        let (dial_tx, dial_rx) = mpsc::channel::<NetNsCmd>();

        let netns_handle = thread::Builder::new()
            .name(format!("oci-netns-{inst_id}"))
            .spawn(move || {
                let ns_res = setns(net_fd.as_fd(), libc::CLONE_NEWNET);
                drop(net_fd);
                if let Err(err) = ns_res {
                    let _ = setup_tx.send(Err(format!("setns(CLONE_NEWNET) failed: {err}")));
                    return;
                }

                let dns_udp = match UdpSocket::bind(DNS_FORWARD_BIND_ADDR) {
                    Ok(s) => {
                        let _ = s.set_nonblocking(true);
                        s
                    }
                    Err(e) => {
                        let _ = setup_tx.send(Err(format!(
                            "bind container-netns UDP {DNS_FORWARD_BIND_ADDR} failed: {e}"
                        )));
                        return;
                    }
                };
                let dns_tcp = TcpListener::bind(DNS_FORWARD_BIND_ADDR).ok().inspect(|l| {
                    let _ = l.set_nonblocking(true);
                });
                let egress_listener = match TcpListener::bind("127.0.53.2:0") {
                    Ok(l) => {
                        let _ = l.set_nonblocking(true);
                        l
                    }
                    Err(e) => {
                        let _ = setup_tx.send(Err(format!(
                            "bind container-netns egress 127.0.53.2:0 failed: {e}"
                        )));
                        return;
                    }
                };
                let egress_port = match egress_listener.local_addr() {
                    Ok(a) => a.port(),
                    Err(e) => {
                        let _ = setup_tx.send(Err(format!("egress local_addr failed: {e}")));
                        return;
                    }
                };

                if setup_tx
                    .send(Ok((dns_udp, dns_tcp, egress_listener, egress_port)))
                    .is_err()
                {
                    return;
                }

                // Serve container-netns outbound dials until Shutdown
                while let Ok(cmd) = dial_rx.recv() {
                    match cmd {
                        NetNsCmd::InitiateTcpConnect { port, reply } => {
                            if stop_dial.load(Ordering::Relaxed) {
                                let _ = reply.send(Err("bridge stopping".into()));
                                break;
                            }
                            let res = initiate_nonblocking_loopback_connect(port);
                            let _ = reply.send(res);
                        }
                        NetNsCmd::OpenUdpSession { port, reply } => {
                            if stop_dial.load(Ordering::Relaxed) {
                                let _ = reply.send(Err("bridge stopping".into()));
                                break;
                            }
                            let res = UdpSocket::bind("127.0.0.1:0")
                                .and_then(|s| {
                                    let target = SocketAddr::from(([127, 0, 0, 1], port));
                                    s.connect(target)?;
                                    s.set_nonblocking(true)?;
                                    Ok(s)
                                })
                                .map_err(|e| e.to_string());
                            let _ = reply.send(res);
                        }
                        NetNsCmd::Shutdown => break,
                    }
                }
            })
            .map_err(|e| format!("spawn oci-netns thread failed: {e}"))?;

        let (dns_udp, dns_tcp, egress_listener, egress_port) = setup_rx
            .recv()
            .map_err(|_| "oci-netns thread terminated during setup".to_string())??;

        let host_proxy_port = Arc::new(AtomicU16::new(opts.initial_host_proxy_port));
        let service_hosts = Arc::new(Mutex::new(HashSet::<String>::new()));
        let mut initial_excluded = HashSet::new();
        insert_excluded_tcp_ports(&mut initial_excluded, ports);
        let excluded_mirror_ports = Arc::new(Mutex::new(initial_excluded));
        let mut bg_threads = vec![netns_handle];

        // 0. Start unified AnyIP-lo + TPROXY + App-Minted Socket FD Broker engine when enabled.
        let tproxy_engine = match tproxy_net_fd {
            Some(netns_fd) => {
                let tcfg = TproxyNetnsConfig {
                    inst_id,
                    allow_ipv6: opts.allow_ipv6,
                    enable_mirror: opts.enable_mirror,
                    leader_pid,
                    app_dns_port: Arc::clone(&opts.app_dns_port),
                    host_net_state: Arc::clone(&opts.host_net_state),
                    host_nic_cache: Arc::clone(&opts.host_nic_cache),
                    relay_cfg: Arc::clone(&opts.relay_cfg),
                    service_hosts: Arc::clone(&service_hosts),
                };
                match TproxyEngine::start(tcfg, netns_fd, Arc::clone(&excluded_mirror_ports)) {
                    Ok(eng) => Some(eng),
                    Err(e) => {
                        eprintln!(
                            "[aegisd] oci-netns-{inst_id}: TproxyEngine unavailable ({e}), falling back to HTTP_PROXY"
                        );
                        None
                    }
                }
            }
            None => None,
        };
        let transparent_net_active = tproxy_engine.is_some();
        let initial_host_has_ipv6 = lock_or_recover(&opts.host_net_state).has_ipv6;
        let dns_allow_ipv6 = Arc::new(AtomicBool::new(
            transparent_net_active && opts.allow_ipv6 && initial_host_has_ipv6,
        ));

        // 1. Container/Pod-netns DNS UDP + TCP forwarders (with live RFC 4074 AAAA gating)
        let dns_inflight = Arc::new(AtomicUsize::new(0));
        {
            let p_ref = Arc::clone(&opts.app_dns_port);
            let hosts_ref = Arc::clone(&service_hosts);
            let v6_ref = Arc::clone(&dns_allow_ipv6);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-dnsu-{inst_id}"))
                .spawn(move || serve_netns_dns_udp(dns_udp, p_ref, hosts_ref, v6_ref, inf, st, wk))
            {
                bg_threads.push(h);
            }
        }
        if let Some(tcp_l) = dns_tcp {
            let p_ref = Arc::clone(&opts.app_dns_port);
            let hosts_ref = Arc::clone(&service_hosts);
            let v6_ref = Arc::clone(&dns_allow_ipv6);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-dnst-{inst_id}"))
                .spawn(move || serve_netns_dns_tcp(tcp_l, p_ref, hosts_ref, v6_ref, inf, st, wk))
            {
                bg_threads.push(h);
            }
        }

        // 2. Container/Pod-netns Egress Relay (`127.0.53.2:<egress_port>` -> host App proxy fallback)
        {
            let hp = Arc::clone(&host_proxy_port);
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-egress-{inst_id}"))
                .spawn(move || serve_netns_egress(egress_listener, hp, st, wk))
            {
                bg_threads.push(h);
            }
        }

        let bridge = Self {
            egress_port,
            transparent_net_active,
            tproxy_v6_capable: opts.allow_ipv6,
            dns_allow_ipv6,
            stop,
            wake_wr: Mutex::new(Some(wake_wr)),
            dial_tx: Mutex::new(Some(dial_tx)),
            host_proxy_port,
            service_hosts,
            excluded_mirror_ports,
            tproxy_engine: Mutex::new(tproxy_engine),
            member_ports: Mutex::new(HashMap::new()),
            bg_threads: Mutex::new(bg_threads),
        };

        // 3. Publish initial host ports for standalone containers / Desktop SSH (or fail fast & clean up!)
        if !ports.is_empty() {
            if let Err(e) = bridge.publish_member_ports(inst_id, ports) {
                bridge.stop();
                return Err(e);
            }
        }

        Ok(bridge)
    }

    fn sync_excluded_mirror_ports(&self) {
        let mut set = HashSet::new();
        {
            let mp = lock_or_recover(&self.member_ports);
            for grp in mp.values() {
                insert_excluded_tcp_ports(&mut set, &grp.ports);
            }
        }
        *lock_or_recover(&self.excluded_mirror_ports) = set;
    }

    pub fn update_host_proxy_port(&self, port: u16) {
        self.host_proxy_port.store(port, Ordering::SeqCst);
    }

    pub fn notify_host_network_state(&self, has_ipv6: bool, network_generation: u64) {
        self.dns_allow_ipv6.store(
            self.transparent_net_active && self.tproxy_v6_capable && has_ipv6,
            Ordering::Release,
        );
        if let Ok(guard) = self.tproxy_engine.lock() {
            if let Some(ref eng) = *guard {
                eng.notify_host_network_state(has_ipv6, network_generation);
            }
        }
    }

    pub fn set_frozen(&self, frozen: bool) {
        if let Ok(guard) = self.tproxy_engine.lock() {
            if let Some(ref eng) = *guard {
                eng.set_frozen(frozen);
            }
        }
    }

    pub fn mirrored_ports(&self) -> Vec<MirroredPortEntry> {
        if let Ok(guard) = self.tproxy_engine.lock() {
            if let Some(ref eng) = *guard {
                return eng.mirrored_ports();
            }
        }
        Vec::new()
    }

    pub fn register_service_host(&self, name: &str) {
        let clean = name.trim().to_ascii_lowercase();
        if !clean.is_empty() {
            if let Ok(mut guard) = self.service_hosts.lock() {
                guard.insert(clean);
            }
        }
    }

    pub fn unregister_service_host(&self, name: &str) {
        let clean = name.trim().to_ascii_lowercase();
        if !clean.is_empty() {
            if let Ok(mut guard) = self.service_hosts.lock() {
                guard.remove(&clean);
            }
        }
    }

    pub fn list_service_hosts(&self) -> Vec<String> {
        let mut v: Vec<String> = self
            .service_hosts
            .lock()
            .map(|g| g.iter().cloned().collect())
            .unwrap_or_default();
        v.sort();
        v
    }

    /// Dial a TCP port inside this container/Pod's `CLONE_NEWNET` (`127.0.0.1:<port>`) for `HEALTHCHECK`.
    pub fn dial_container_tcp(&self, port: u16, timeout: Duration) -> Result<(), String> {
        let tx = {
            let guard = lock_or_recover(&self.dial_tx);
            guard
                .clone()
                .ok_or_else(|| "network bridge already stopped".to_string())?
        };
        let (rtx, rrx) = mpsc::sync_channel(1);
        tx.send(NetNsCmd::InitiateTcpConnect { port, reply: rtx })
            .map_err(|_| "netns dial worker terminated".to_string())?;
        let sock = rrx
            .recv_timeout(Duration::from_secs(2))
            .map_err(|_| "netns socket initiation timed out".to_string())??;
        finish_nonblocking_connect(sock, timeout).map(|_stream| ())
    }

    /// Bind and serve published TCP/UDP ports belonging to member `member_id`.
    pub fn publish_member_ports(
        &self,
        member_id: u32,
        ports: &[OciPortMapping],
    ) -> Result<(), String> {
        if self.stop.load(Ordering::SeqCst) {
            return Err("network bridge already stopped".into());
        }
        if ports.is_empty() {
            return Ok(());
        }
        validate_port_slice(ports)?;
        let dial_tx = {
            let guard = lock_or_recover(&self.dial_tx);
            guard
                .clone()
                .ok_or_else(|| "network bridge already stopped".to_string())?
        };

        {
            let mp = lock_or_recover(&self.member_ports);
            let existing_count: usize = mp
                .iter()
                .filter(|(&k, _)| k != member_id)
                .map(|(_, g)| g.ports.len())
                .sum();
            if existing_count + ports.len() > MAX_PUBLISHED_PORTS {
                return Err(format!(
                    "too many total published ports in pod (max {MAX_PUBLISHED_PORTS})"
                ));
            }
        }

        let mut host_tcp_listeners: Vec<(OciPortMapping, TcpListener)> = Vec::new();
        let mut host_udp_listeners: Vec<(OciPortMapping, UdpSocket)> = Vec::new();
        for p in ports {
            let ip = if p.bind_lan { "0.0.0.0" } else { "127.0.0.1" };
            let bind_addr = format!("{ip}:{}", p.host_port);
            match p.protocol {
                OciPortProtocol::Tcp => match TcpListener::bind(&bind_addr) {
                    Ok(l) => {
                        let _ = l.set_nonblocking(true);
                        host_tcp_listeners.push((p.clone(), l));
                    }
                    Err(e) => {
                        return Err(format!(
                            "bind host TCP published port {bind_addr} failed: {e}"
                        ));
                    }
                },
                OciPortProtocol::Udp => match UdpSocket::bind(&bind_addr) {
                    Ok(u) => {
                        let _ = u.set_nonblocking(true);
                        host_udp_listeners.push((p.clone(), u));
                    }
                    Err(e) => {
                        return Err(format!(
                            "bind host UDP published port {bind_addr} failed: {e}"
                        ));
                    }
                },
            }
        }

        let (m_wake_rd_file, m_wake_wr) = WakePipe::new()?.into_parts();
        let m_wake_rd = Arc::new(WakeReadEnd(m_wake_rd_file));
        let m_stop = Arc::new(AtomicBool::new(false));

        let mut threads = Vec::with_capacity(host_tcp_listeners.len() + host_udp_listeners.len());
        for (pm, listener) in host_tcp_listeners {
            let tx = dial_tx.clone();
            let st = Arc::clone(&m_stop);
            let wk = Arc::clone(&m_wake_rd);
            let cport = pm.container_port;
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-pt-{member_id}-{}", pm.host_port))
                .spawn(move || serve_published_port(listener, cport, tx, st, wk))
            {
                threads.push(h);
            }
        }
        for (pm, udp_sock) in host_udp_listeners {
            let tx = dial_tx.clone();
            let st = Arc::clone(&m_stop);
            let wk = Arc::clone(&m_wake_rd);
            let cport = pm.container_port;
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-pu-{member_id}-{}", pm.host_port))
                .spawn(move || serve_published_udp_port(udp_sock, cport, tx, st, wk))
            {
                threads.push(h);
            }
        }

        let old = lock_or_recover(&self.member_ports).insert(
            member_id,
            MemberPortGroup {
                stop: m_stop,
                wake_wr: Some(m_wake_wr),
                threads,
                ports: ports.to_vec(),
            },
        );
        self.sync_excluded_mirror_ports();
        if let Some(mut prev) = old {
            prev.stop_and_join();
        }
        Ok(())
    }

    /// Live-replace all published host TCP/UDP ports for `inst_id` (e.g. toggling Dropbear SSH
    /// or its `bind_lan` switch on a running Desktop host) without restarting the instance.
    /// Synchronously stops old listeners before binding new ones and keeps `excluded_mirror_ports`
    /// synchronized so `mirror.rs` never collides with explicitly published ports.
    pub fn replace_published_ports(
        &self,
        inst_id: u32,
        ports: &[OciPortMapping],
    ) -> Result<(), String> {
        if self.stop.load(Ordering::SeqCst) {
            return Err("network bridge already stopped".into());
        }
        validate_port_slice(ports)?;
        // Pre-exclude incoming TCP ports AND synchronously release any active mirror listener
        // before unbinding/rebinding published sockets so `PortMirror` can never cause EADDRINUSE.
        {
            let mut ex = lock_or_recover(&self.excluded_mirror_ports);
            insert_excluded_tcp_ports(&mut ex, ports);
        }
        if let Some(ref eng) = *lock_or_recover(&self.tproxy_engine) {
            eng.sync_mirror_exclusions();
        }
        let prev = lock_or_recover(&self.member_ports).remove(&inst_id);
        if let Some(mut grp) = prev {
            grp.stop_and_join();
        }
        let res = if ports.is_empty() {
            Ok(())
        } else {
            self.publish_member_ports(inst_id, ports)
        };
        self.sync_excluded_mirror_ports();
        if let Some(ref eng) = *lock_or_recover(&self.tproxy_engine) {
            eng.sync_mirror_exclusions();
        }
        res
    }

    pub fn unpublish_member_ports(&self, member_id: u32) {
        let removed = lock_or_recover(&self.member_ports).remove(&member_id);
        self.sync_excluded_mirror_ports();
        if let Some(mut grp) = removed {
            grp.stop_and_join();
        }
    }

    /// Synchronously stop all published-port listeners, `TproxyEngine`, and background threads.
    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        let mut groups: Vec<MemberPortGroup> = {
            let mut mp = lock_or_recover(&self.member_ports);
            mp.drain().map(|(_, g)| g).collect()
        };
        for g in &mut groups {
            g.stop_and_join();
        }
        if let Ok(mut tg) = self.tproxy_engine.lock() {
            if let Some(eng) = tg.take() {
                eng.stop();
            }
        }
        if let Ok(mut guard) = self.wake_wr.lock() {
            WakePipe::signal_and_close(&mut guard);
        }
        if let Ok(mut guard) = self.dial_tx.lock() {
            if let Some(tx) = guard.take() {
                let _ = tx.send(NetNsCmd::Shutdown);
            }
        }
        if let Ok(mut guard) = self.bg_threads.lock() {
            for h in guard.drain(..) {
                let _ = h.join();
            }
        }
    }
}

impl Drop for OciNetBridge {
    fn drop(&mut self) {
        self.stop();
    }
}
