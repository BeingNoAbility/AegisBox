//! `OciNetBridge` lifecycle, per-NetNS dialer thread, and Pod member published-port groups.

use aegis_proto::{OciPortMapping, OciPortProtocol, DNS_FORWARD_BIND_ADDR};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::File;
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::{AsRawFd, FromRawFd};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::oci_tun::{create_netns_tun_aegis0, NetRelayConfig, OciTunEngine};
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

pub struct OciNetBridge {
    pub egress_port: u16,
    pub tun_active: bool,
    stop: Arc<AtomicBool>,
    wake_wr: Mutex<Option<File>>,
    dial_tx: Mutex<Option<mpsc::Sender<NetNsCmd>>>,
    host_proxy_port: Arc<AtomicU16>,
    service_hosts: Arc<Mutex<HashSet<String>>>,
    tun_engine: Mutex<Option<OciTunEngine>>,
    member_ports: Mutex<HashMap<u32, MemberPortGroup>>,
    bg_threads: Mutex<Vec<JoinHandle<()>>>,
}

impl OciNetBridge {
    pub fn start(
        inst_id: u32,
        leader_pid: i32,
        ports: &[OciPortMapping],
        app_dns_port: Arc<AtomicU16>,
        initial_host_proxy_port: u16,
        enable_tun: bool,
        relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    ) -> Result<Self, String> {
        validate_port_slice(ports)?;

        // Open container/Pod's network namespace FD wrapped in RAII File (zero FD leak on any error!)
        let ns_path = CString::new(format!("/proc/{leader_pid}/ns/net")).unwrap();
        let net_raw = unsafe { libc::open(ns_path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
        if net_raw < 0 {
            return Err(format!(
                "open /proc/{leader_pid}/ns/net failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        let net_file = unsafe { File::from_raw_fd(net_raw) };

        let (wake_rd_file, wake_wr) = WakePipe::new()?.into_parts();
        let wake_rd = Arc::new(WakeReadEnd(wake_rd_file));

        let stop = Arc::new(AtomicBool::new(false));
        let stop_dial = Arc::clone(&stop);

        // Spawn single dedicated thread that enters container/Pod's CLONE_NEWNET ONCE, binds
        // DNS + egress sockets + optional `aegis0` TUN device, sends them back, and serves dials!
        let (setup_tx, setup_rx) = mpsc::sync_channel::<
            Result<(UdpSocket, Option<TcpListener>, TcpListener, u16, Option<File>), String>,
        >(1);
        let (dial_tx, dial_rx) = mpsc::channel::<NetNsCmd>();

        let netns_handle = thread::Builder::new()
            .name(format!("oci-netns-{inst_id}"))
            .spawn(move || {
                let rc = unsafe { libc::setns(net_file.as_raw_fd(), libc::CLONE_NEWNET) };
                let err = std::io::Error::last_os_error();
                drop(net_file);
                if rc != 0 {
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
                let dns_tcp = TcpListener::bind(DNS_FORWARD_BIND_ADDR).ok().map(|l| {
                    let _ = l.set_nonblocking(true);
                    l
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

                // Optionally create `aegis0` TUN inside this CLONE_NEWNET; gracefully fall back
                // to HTTP_PROXY (`127.0.53.2`) if the kernel lacks `/dev/tun`!
                let tun_file = if enable_tun {
                    match create_netns_tun_aegis0() {
                        Ok(f) => Some(f),
                        Err(e) => {
                            eprintln!(
                                "[aegisd] oci-netns-{inst_id}: aegis0 TUN unavailable ({e}), falling back to HTTP_PROXY"
                            );
                            None
                        }
                    }
                } else {
                    None
                };

                if setup_tx
                    .send(Ok((dns_udp, dns_tcp, egress_listener, egress_port, tun_file)))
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
                                    let target: SocketAddr =
                                        format!("127.0.0.1:{port}").parse().unwrap();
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

        let (dns_udp, dns_tcp, egress_listener, egress_port, tun_file_opt) = setup_rx
            .recv()
            .map_err(|_| "oci-netns thread terminated during setup".to_string())??;

        let host_proxy_port = Arc::new(AtomicU16::new(initial_host_proxy_port));
        let service_hosts = Arc::new(Mutex::new(HashSet::<String>::new()));
        let mut bg_threads = vec![netns_handle];

        // 0. Start pure-Rust smoltcp `aegis0` TUN outbound engine when TUN created!
        let tun_engine = match tun_file_opt {
            Some(tf) => match OciTunEngine::start(inst_id, tf, relay_cfg) {
                Ok(eng) => Some(eng),
                Err(e) => {
                    eprintln!("[aegisd] OciTunEngine start warning: {e}");
                    None
                }
            },
            None => None,
        };
        let tun_active = tun_engine.is_some();

        // 1. Container/Pod-netns DNS UDP + TCP forwarders
        let dns_inflight = Arc::new(AtomicUsize::new(0));
        {
            let p_ref = Arc::clone(&app_dns_port);
            let hosts_ref = Arc::clone(&service_hosts);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-dnsu-{inst_id}"))
                .spawn(move || serve_netns_dns_udp(dns_udp, p_ref, hosts_ref, inf, st, wk))
            {
                bg_threads.push(h);
            }
        }
        if let Some(tcp_l) = dns_tcp {
            let p_ref = Arc::clone(&app_dns_port);
            let hosts_ref = Arc::clone(&service_hosts);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-dnst-{inst_id}"))
                .spawn(move || serve_netns_dns_tcp(tcp_l, p_ref, hosts_ref, inf, st, wk))
            {
                bg_threads.push(h);
            }
        }

        // 2. Container/Pod-netns Egress Relay (`127.0.53.2:<egress_port>` -> host App AegisVpnProxy)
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
            tun_active,
            stop,
            wake_wr: Mutex::new(Some(wake_wr)),
            dial_tx: Mutex::new(Some(dial_tx)),
            host_proxy_port,
            service_hosts,
            tun_engine: Mutex::new(tun_engine),
            member_ports: Mutex::new(HashMap::new()),
            bg_threads: Mutex::new(bg_threads),
        };

        // 3. Publish initial host ports for standalone containers (or fail fast & clean up!)
        if !ports.is_empty() {
            if let Err(e) = bridge.publish_member_ports(inst_id, ports) {
                bridge.stop();
                return Err(e);
            }
        }

        Ok(bridge)
    }

    pub fn update_host_proxy_port(&self, port: u16) {
        self.host_proxy_port.store(port, Ordering::SeqCst);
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
            let guard = self.dial_tx.lock().unwrap();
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
            let guard = self.dial_tx.lock().unwrap();
            guard
                .clone()
                .ok_or_else(|| "network bridge already stopped".to_string())?
        };

        {
            let mp = self.member_ports.lock().unwrap();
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

        let old = self.member_ports.lock().unwrap().insert(
            member_id,
            MemberPortGroup {
                stop: m_stop,
                wake_wr: Some(m_wake_wr),
                threads,
                ports: ports.to_vec(),
            },
        );
        if let Some(mut prev) = old {
            prev.stop_and_join();
        }
        Ok(())
    }

    pub fn unpublish_member_ports(&self, member_id: u32) {
        let removed = self.member_ports.lock().unwrap().remove(&member_id);
        if let Some(mut grp) = removed {
            grp.stop_and_join();
        }
    }

    /// Synchronously stop all published-port listeners, `aegis0` TUN engine, and background threads.
    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        let mut groups: Vec<MemberPortGroup> = {
            let mut mp = self.member_ports.lock().unwrap();
            mp.drain().map(|(_, g)| g).collect()
        };
        for g in &mut groups {
            g.stop_and_join();
        }
        if let Ok(mut tg) = self.tun_engine.lock() {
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
