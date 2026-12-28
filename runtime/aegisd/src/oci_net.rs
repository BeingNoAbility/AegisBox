//! M4 (v1.1): Pure-Rust `CLONE_NEWNET` Isolation + `setns(net)` Per-Container Bridge.
//!
//! Why this architecture beats host `iptables` and external TAP helpers on Android GKI:
//! 1. **Zero host `iptables` mutations** (Red Line #2) and **zero `/dev/tun` attack surface**.
//! 2. **Physical abstract Unix socket isolation (`@jdwp`, `@adbd`, `@property_service`)** even on
//!    GKI 5.15 without Landlock ABI v6!
//! 3. **Linux socket netns affinity**: sockets created inside a single dedicated per-container
//!    `setns(ct_net_fd, CLONE_NEWNET)` thread (`oci-netns-<id>`) permanently belong to the
//!    container's network namespace even when served from regular host-netns `aegisd` threads!
//! 4. **Zero-race synchronous teardown (`M4-A2-P1-1`)**: a shared non-blocking `wake_pipe` wakes
//!    every `poll()` listener instantaneously (`< 1ms`), and `OciNetBridge::stop()` joins all
//!    host published-port listener threads before returning so immediate container restart NEVER
//!    hits `EADDRINUSE`!

use aegis_proto::{OciPortMapping, OciPortProtocol, DNS_FORWARD_BIND_ADDR};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::File;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::{AsRawFd, FromRawFd, RawFd};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use crate::dns_fwd::build_servfail;
use crate::oci_tun::{create_netns_tun_aegis0, NetRelayConfig, OciTunEngine};

const MAX_PUBLISHED_PORTS: usize = 32;
const MAX_INFLIGHT_DNS_PER_CT: usize = 32;
const MAX_CONNS_PER_PORT: usize = 64;
const MAX_UDP_SESSIONS_PER_PORT: usize = 64;
const UDP_SESSION_IDLE_SECS: u64 = 60;
const RELAY_POLL_TIMEOUT_SECS: u64 = 5;
const RELAY_IDLE_TIMEOUT_SECS: u64 = 120;

const SIOCGIFFLAGS: libc::c_ulong = 0x8913;
const SIOCSIFFLAGS: libc::c_ulong = 0x8914;
const IFF_UP: libc::c_short = 0x1;
const IFF_RUNNING: libc::c_short = 0x40;

#[repr(C)]
struct IfReqFlags {
    ifr_name: [libc::c_char; 16],
    ifr_flags: libc::c_short,
    _pad: [u8; 22],
}

/// Bring up the loopback (`lo`) interface inside a freshly `unshare(CLONE_NEWNET)`'d namespace
/// via `SIOCGIFFLAGS` / `SIOCSIFFLAGS` (`IFF_UP | IFF_RUNNING`) so `127.0.0.1/8` and `::1/128`
/// are immediately routable with zero external `ip` binary dependency!
pub fn bring_up_loopback() -> Result<(), String> {
    let fd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return Err(format!(
            "socket(AF_INET) for loopback setup failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let mut ifr: IfReqFlags = unsafe { std::mem::zeroed() };
    ifr.ifr_name[0] = b'l' as libc::c_char;
    ifr.ifr_name[1] = b'o' as libc::c_char;

    let rc = unsafe {
        if libc::ioctl(fd, SIOCGIFFLAGS as _, &mut ifr) != 0 {
            -1
        } else {
            ifr.ifr_flags |= IFF_UP | IFF_RUNNING;
            libc::ioctl(fd, SIOCSIFFLAGS as _, &mut ifr)
        }
    };
    let err = std::io::Error::last_os_error();
    unsafe {
        libc::close(fd);
    }
    if rc != 0 {
        return Err(format!("SIOCSIFFLAGS(lo, IFF_UP) failed: {err}"));
    }
    Ok(())
}

/// Extract host port from a validated loopback proxy URL (e.g. `http://aegis:pw@127.0.0.1:45678`).
pub fn extract_proxy_port(proxy_url: Option<&str>) -> Option<u16> {
    let s = proxy_url?.trim();
    let rest = s
        .strip_prefix("http://")
        .or_else(|| s.strip_prefix("socks5h://"))?;
    let host_port = rest
        .rsplit_once('@')
        .map(|(_, hp)| hp)
        .unwrap_or(rest)
        .trim_end_matches('/');
    let (host, port_s) = host_port.split_once(':')?;
    if host != "127.0.0.1" {
        return None;
    }
    let p = port_s.parse::<u16>().ok()?;
    if p == 0 {
        None
    } else {
        Some(p)
    }
}

/// Rewrite a host loopback proxy URL (`http://aegis:pw@127.0.0.1:<host_port>`) to point at the
/// container-netns egress relay (`http://aegis:pw@127.0.53.2:<egress_port>`).
pub fn rewrite_proxy_url_for_netns(proxy_url: &str, egress_port: u16) -> Option<String> {
    let trimmed = proxy_url.trim();
    let (scheme, rest) = if let Some(r) = trimmed.strip_prefix("http://") {
        ("http://", r)
    } else if let Some(r) = trimmed.strip_prefix("socks5h://") {
        ("socks5h://", r)
    } else {
        return None;
    };
    if let Some((userinfo, _)) = rest.rsplit_once('@') {
        Some(format!("{scheme}{userinfo}@127.0.53.2:{egress_port}"))
    } else {
        Some(format!("{scheme}127.0.53.2:{egress_port}"))
    }
}

enum NetNsCmd {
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

/// Initiate a non-blocking TCP `connect(127.0.0.1:<port>)` inside the caller's current NetNS.
/// Returns immediately (0 or `EINPROGRESS`) so the single-threaded `oci-netns` loop never stalls.
fn initiate_nonblocking_loopback_connect(port: u16) -> Result<TcpStream, String> {
    let fd = unsafe {
        libc::socket(
            libc::AF_INET,
            libc::SOCK_STREAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
            0,
        )
    };
    if fd < 0 {
        return Err(format!("socket() failed: {}", std::io::Error::last_os_error()));
    }
    let mut sa: libc::sockaddr_in = unsafe { std::mem::zeroed() };
    sa.sin_family = libc::AF_INET as _;
    sa.sin_port = port.to_be();
    sa.sin_addr = libc::in_addr {
        s_addr: u32::from_ne_bytes([127, 0, 0, 1]),
    };
    let rc = unsafe {
        libc::connect(
            fd,
            &sa as *const libc::sockaddr_in as *const libc::sockaddr,
            std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
        )
    };
    if rc != 0 {
        let err = std::io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::EINPROGRESS) {
            unsafe { libc::close(fd); }
            return Err(format!("connect(127.0.0.1:{port}) failed: {err}"));
        }
    }
    Ok(unsafe { TcpStream::from_raw_fd(fd) })
}

/// Complete a non-blocking TCP connect outside the `oci-netns` worker thread via `poll(POLLOUT)`
/// + `SO_ERROR`, then switch the connected stream back to blocking mode for bidirectional pumping.
fn finish_nonblocking_connect(stream: TcpStream, timeout: Duration) -> Result<TcpStream, String> {
    let fd = stream.as_raw_fd();
    let deadline = Instant::now() + timeout;
    loop {
        let rem = deadline.saturating_duration_since(Instant::now());
        if rem.is_zero() {
            return Err("TCP connect timed out".into());
        }
        let mut pfd = libc::pollfd {
            fd,
            events: libc::POLLOUT,
            revents: 0,
        };
        let rc = unsafe { libc::poll(&mut pfd, 1, rem.as_millis().min(i32::MAX as u128) as libc::c_int) };
        if rc < 0 {
            let err = std::io::Error::last_os_error();
            if err.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return Err(format!("poll(POLLOUT) failed: {err}"));
        }
        if rc == 0 {
            return Err("TCP connect timed out".into());
        }
        let mut so_err: libc::c_int = 0;
        let mut len = std::mem::size_of::<libc::c_int>() as libc::socklen_t;
        let g = unsafe {
            libc::getsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_ERROR,
                &mut so_err as *mut libc::c_int as *mut libc::c_void,
                &mut len,
            )
        };
        if g != 0 {
            return Err(format!("getsockopt(SO_ERROR) failed: {}", std::io::Error::last_os_error()));
        }
        if so_err != 0 {
            return Err(format!("TCP connect failed: {}", std::io::Error::from_raw_os_error(so_err)));
        }
        let _ = stream.set_nonblocking(false);
        return Ok(stream);
    }
}

struct ConnSlotGuard(Arc<AtomicUsize>);
impl Drop for ConnSlotGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn try_acquire_conn_slot(counter: &Arc<AtomicUsize>, limit: usize) -> Option<ConnSlotGuard> {
    let mut cur = counter.load(Ordering::Acquire);
    loop {
        if cur >= limit {
            return None;
        }
        match counter.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(ConnSlotGuard(Arc::clone(counter))),
            Err(v) => cur = v,
        }
    }
}

/// Shared read-end FD wrapper for waking all `poll()` loops simultaneously on shutdown!
struct WakeReadEnd(File);
impl WakeReadEnd {
    fn raw_fd(&self) -> RawFd {
        self.0.as_raw_fd()
    }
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
        if let Some(mut wr) = self.wake_wr.take() {
            let _ = wr.write_all(b"S");
            drop(wr);
        }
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

        // Create wake pipe so stop() interrupts every poll() listener instantaneously (< 1ms!)
        let mut wake_fds = [-1i32; 2];
        if unsafe { libc::pipe2(wake_fds.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
            return Err(format!(
                "pipe2 for OCI netns wake failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        let wake_rd = Arc::new(WakeReadEnd(unsafe { File::from_raw_fd(wake_fds[0]) }));
        let wake_wr = unsafe { File::from_raw_fd(wake_fds[1]) };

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

                // M5a: Optionally create `aegis0` TUN inside this CLONE_NEWNET; gracefully fall back
                // to HTTP_PROXY (`127.0.53.2`) if the kernel lacks `/dev/tun`!
                let tun_file = if enable_tun {
                    match create_netns_tun_aegis0() {
                        Ok(f) => Some(f),
                        Err(e) => {
                            eprintln!("[aegisd] oci-netns-{inst_id}: aegis0 TUN unavailable ({e}), falling back to HTTP_PROXY");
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

                // Serve container-netns outbound dials (non-blocking TCP, healthcheck TCP, & UDP NAT) until Shutdown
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

        // 1. Container/Pod-netns DNS UDP + TCP forwarders (with instant sibling service DNS -> 127.0.0.1!)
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

    /// Dial a TCP port inside this container/Pod's `CLONE_NEWNET` (`127.0.0.1:<port>`) for M5a `HEALTHCHECK`.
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

    /// Bind and serve published TCP/UDP ports belonging to member `member_id` (standalone container
    /// or Pod member). Synchronously removable via `unpublish_member_ports(member_id)` without
    /// disrupting sibling containers in the same Pod!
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

        // Check total published port cap across the whole Pod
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

        // Bind ALL host TCP & UDP listeners FIRST so any conflict fails cleanly with zero orphans!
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
                        return Err(format!("bind host TCP published port {bind_addr} failed: {e}"));
                    }
                },
                OciPortProtocol::Udp => match UdpSocket::bind(&bind_addr) {
                    Ok(u) => {
                        let _ = u.set_nonblocking(true);
                        host_udp_listeners.push((p.clone(), u));
                    }
                    Err(e) => {
                        return Err(format!("bind host UDP published port {bind_addr} failed: {e}"));
                    }
                },
            }
        }

        let mut m_wake = [-1i32; 2];
        if unsafe { libc::pipe2(m_wake.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
            return Err("pipe2 for member ports wake failed".into());
        }
        let m_wake_rd = Arc::new(WakeReadEnd(unsafe { File::from_raw_fd(m_wake[0]) }));
        let m_wake_wr = unsafe { File::from_raw_fd(m_wake[1]) };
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

    /// Synchronously stop all member published-port listeners, `aegis0` TUN engine, and background
    /// DNS/egress/netns threads before returning so immediate container/Pod restart NEVER hits `EADDRINUSE`!
    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        // 1. Stop & join all member published-port listeners first (releases host TCP/UDP ports < 1ms!)
        let mut groups: Vec<MemberPortGroup> = {
            let mut mp = self.member_ports.lock().unwrap();
            mp.drain().map(|(_, g)| g).collect()
        };
        for g in &mut groups {
            g.stop_and_join();
        }
        // 2. Stop & join pure-Rust smoltcp `aegis0` TUN engine
        if let Ok(mut tg) = self.tun_engine.lock() {
            if let Some(eng) = tg.take() {
                eng.stop();
            }
        }
        // 3. Wake all DNS & egress poll() listeners via wake_wr EOF
        if let Ok(mut guard) = self.wake_wr.lock() {
            if let Some(mut wr) = guard.take() {
                let _ = wr.write_all(b"S");
                drop(wr);
            }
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

fn validate_port_slice(ports: &[OciPortMapping]) -> Result<(), String> {
    if ports.len() > MAX_PUBLISHED_PORTS {
        return Err(format!(
            "too many published ports (max {MAX_PUBLISHED_PORTS}, got {})",
            ports.len()
        ));
    }
    let mut seen_host_ports = HashSet::new();
    for p in ports {
        if p.host_port < 1024 {
            return Err(format!(
                "refusing privileged host port {} (must be >= 1024)",
                p.host_port
            ));
        }
        if p.container_port == 0 {
            return Err("container_port must be >= 1".into());
        }
        if !seen_host_ports.insert((p.host_port, p.protocol)) {
            return Err(format!(
                "duplicate published host port {}/{:?}",
                p.host_port, p.protocol
            ));
        }
    }
    Ok(())
}

impl Drop for OciNetBridge {
    fn drop(&mut self) {
        self.stop();
    }
}

/// Poll `sock_fd` for `POLLIN` alongside `wake_rd` (returns `false` immediately when bridge stops).
fn poll_socket_or_wake(sock_fd: RawFd, wake_rd: &WakeReadEnd, stop: &AtomicBool) -> bool {
    let mut pfds = [
        libc::pollfd {
            fd: sock_fd,
            events: libc::POLLIN,
            revents: 0,
        },
        libc::pollfd {
            fd: wake_rd.raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        },
    ];
    let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, -1) };
    if stop.load(Ordering::Relaxed) || rc <= 0 {
        return false;
    }
    if (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
        return false;
    }
    (pfds[0].revents & libc::POLLIN) != 0
}

/// M5a: Resolve Pod-local Compose sibling service names directly to `127.0.0.1` (`A`)
/// or `NOERROR` NODATA (`AAAA`) inside `127.0.53.1:53` without leaking local service names upstream!
pub fn try_resolve_pod_dns(query: &[u8], hosts: &HashSet<String>) -> Option<Vec<u8>> {
    if hosts.is_empty() || query.len() < 17 {
        return None;
    }
    let qdcount = u16::from_be_bytes([query[4], query[5]]);
    if qdcount != 1 {
        return None;
    }
    let mut pos = 12usize;
    let mut labels: Vec<String> = Vec::new();
    let mut hops = 0usize;
    loop {
        if pos >= query.len() || hops > 64 {
            return None;
        }
        let len = query[pos] as usize;
        pos += 1;
        if len == 0 {
            break;
        }
        if (len & 0xC0) != 0 || pos + len > query.len() {
            return None;
        }
        let label = std::str::from_utf8(&query[pos..pos + len]).ok()?;
        labels.push(label.to_ascii_lowercase());
        pos += len;
        hops += 1;
    }
    if pos + 4 > query.len() || labels.is_empty() {
        return None;
    }
    let qtype = u16::from_be_bytes([query[pos], query[pos + 1]]);
    let qclass = u16::from_be_bytes([query[pos + 2], query[pos + 3]]);
    if qclass != 1 {
        return None;
    }
    let qname = labels.join(".");
    let matched = hosts.contains(&qname)
        || qname
            .strip_suffix(".local")
            .map(|s| hosts.contains(s))
            .unwrap_or(false)
        || qname
            .strip_suffix(".pod.local")
            .map(|s| hosts.contains(s))
            .unwrap_or(false);
    if !matched {
        return None;
    }

    let question_end = pos + 4;
    let mut resp = Vec::with_capacity(question_end + 16);
    resp.extend_from_slice(&query[..question_end]);
    resp[2] = (query[2] & 0x01) | 0x84; // QR=1, AA=1, preserve RD
    resp[3] = 0x80; // RA=1, RCODE=NOERROR
    resp[8..12].fill(0); // NSCOUNT=0, ARCOUNT=0
    if qtype == 1 {
        // A record -> 127.0.0.1 (TTL 5s)
        resp[6] = 0;
        resp[7] = 1;
        resp.extend_from_slice(&[
            0xC0, 0x0C, // Pointer to QNAME at offset 12
            0x00, 0x01, // TYPE A
            0x00, 0x01, // CLASS IN
            0x00, 0x00, 0x00, 0x05, // TTL = 5s
            0x00, 0x04, // RDLENGTH = 4
            127, 0, 0, 1,
        ]);
        Some(resp)
    } else {
        // AAAA / SRV / TXT / HTTPS / etc. on a matched internal Pod service name ->
        // return NOERROR NODATA directly so internal Pod service names NEVER leak upstream!
        resp[6] = 0;
        resp[7] = 0;
        Some(resp)
    }
}

fn serve_netns_dns_udp(
    listener: UdpSocket,
    app_port: Arc<AtomicU16>,
    service_hosts: Arc<Mutex<HashSet<String>>>,
    inflight: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    let mut buf = [0u8; 4096];
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        match listener.recv_from(&mut buf) {
            Ok((n, src)) if n >= 12 => {
                let query = buf[..n].to_vec();
                // Instant in-Pod sibling service resolution (`db`, `redis`, `api` -> 127.0.0.1)!
                if let Ok(hosts) = service_hosts.lock() {
                    if let Some(local_resp) = try_resolve_pod_dns(&query, &hosts) {
                        let _ = listener.send_to(&local_resp, src);
                        continue;
                    }
                }
                let port = app_port.load(Ordering::Relaxed);
                if port == 0 {
                    let _ = listener.send_to(&build_servfail(&query), src);
                    continue;
                }
                let Some(slot) = try_acquire_conn_slot(&inflight, MAX_INFLIGHT_DNS_PER_CT) else {
                    let _ = listener.send_to(&build_servfail(&query), src);
                    continue;
                };
                if let Ok(reply_sock) = listener.try_clone() {
                    let _ = thread::Builder::new().name("oci-du-w".into()).spawn(move || {
                        let _guard = slot;
                        let mut replied = false;
                        if let Ok(upstream) = UdpSocket::bind("127.0.0.1:0") {
                            let _ = upstream.set_read_timeout(Some(Duration::from_secs(4)));
                            let dst: SocketAddr = format!("127.0.0.1:{port}").parse().unwrap();
                            if upstream.send_to(&query, dst).is_ok() {
                                let mut rbuf = [0u8; 4096];
                                if let Ok((rn, _)) = upstream.recv_from(&mut rbuf) {
                                    let _ = reply_sock.send_to(&rbuf[..rn], src);
                                    replied = true;
                                }
                            }
                        }
                        if !replied {
                            let _ = reply_sock.send_to(&build_servfail(&query), src);
                        }
                    });
                }
            }
            _ => {}
        }
    }
}

fn serve_netns_dns_tcp(
    listener: TcpListener,
    app_port: Arc<AtomicU16>,
    service_hosts: Arc<Mutex<HashSet<String>>>,
    inflight: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        if let Ok((mut client, _)) = listener.accept() {
            let port = app_port.load(Ordering::Relaxed);
            let hosts_c = Arc::clone(&service_hosts);
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_INFLIGHT_DNS_PER_CT) else {
                continue;
            };
            let _ = thread::Builder::new().name("oci-dt-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let _ = client.set_read_timeout(Some(Duration::from_secs(5)));
                let _ = client.set_write_timeout(Some(Duration::from_secs(5)));
                let mut len_buf = [0u8; 2];
                if client.read_exact(&mut len_buf).is_err() {
                    return;
                }
                let qlen = u16::from_be_bytes(len_buf) as usize;
                if qlen == 0 || qlen > 65535 {
                    return;
                }
                let mut q = vec![0u8; qlen];
                if client.read_exact(&mut q).is_err() {
                    return;
                }
                if let Ok(hosts) = hosts_c.lock() {
                    if let Some(local_resp) = try_resolve_pod_dns(&q, &hosts) {
                        let rlen = (local_resp.len() as u16).to_be_bytes();
                        let _ = client.write_all(&rlen);
                        let _ = client.write_all(&local_resp);
                        return;
                    }
                }
                if port == 0 {
                    return;
                }
                let dst: SocketAddr = format!("127.0.0.1:{port}").parse().unwrap();
                if let Ok(mut upstream) = TcpStream::connect_timeout(&dst, Duration::from_secs(4)) {
                    let _ = upstream.set_read_timeout(Some(Duration::from_secs(5)));
                    let _ = upstream.set_write_timeout(Some(Duration::from_secs(5)));
                    if upstream.write_all(&len_buf).is_ok() && upstream.write_all(&q).is_ok() {
                        let mut rlen_buf = [0u8; 2];
                        if upstream.read_exact(&mut rlen_buf).is_ok() {
                            let rlen = u16::from_be_bytes(rlen_buf) as usize;
                            if rlen > 0 && rlen <= 65535 {
                                let mut r = vec![0u8; rlen];
                                if upstream.read_exact(&mut r).is_ok() {
                                    let _ = client.write_all(&rlen_buf);
                                    let _ = client.write_all(&r);
                                }
                            }
                        }
                    }
                }
            });
        }
    }
}

fn serve_netns_egress(
    listener: TcpListener,
    host_proxy_port: Arc<AtomicU16>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    let inflight = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        if let Ok((client, _)) = listener.accept() {
            let target_port = host_proxy_port.load(Ordering::Relaxed);
            if target_port == 0 {
                continue;
            }
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_CONNS_PER_PORT) else {
                continue;
            };
            let st_w = Arc::clone(&stop);
            let _ = thread::Builder::new().name("oci-eg-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let dst: SocketAddr = format!("127.0.0.1:{target_port}").parse().unwrap();
                if let Ok(upstream) = TcpStream::connect_timeout(&dst, Duration::from_secs(5)) {
                    pump_tcp_pair(client, upstream, st_w);
                }
            });
        }
    }
}

fn serve_published_port(
    listener: TcpListener,
    container_port: u16,
    dial_tx: mpsc::Sender<NetNsCmd>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    let inflight = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        if let Ok((client, _)) = listener.accept() {
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_CONNS_PER_PORT) else {
                continue;
            };
            let tx_c = dial_tx.clone();
            let st_w = Arc::clone(&stop);
            let _ = thread::Builder::new().name("oci-pf-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let (rtx, rrx) = mpsc::sync_channel(1);
                if tx_c
                    .send(NetNsCmd::InitiateTcpConnect {
                        port: container_port,
                        reply: rtx,
                    })
                    .is_ok()
                {
                    if let Ok(Ok(in_progress)) = rrx.recv_timeout(Duration::from_secs(2)) {
                        if let Ok(ct_stream) = finish_nonblocking_connect(in_progress, Duration::from_secs(3)) {
                            pump_tcp_pair(client, ct_stream, st_w);
                        }
                    }
                }
            });
        }
    }
}

struct UdpNatSession {
    client_addr: SocketAddr,
    ct_sock: UdpSocket,
    last_active: Instant,
}

/// Single-threaded bounded UDP `-p` NAT relay (`<= 64` concurrent client sessions, 60s LRU eviction).
/// - Zero thread-exhaustion DoS (one thread serves all clients for this port).
/// - Zero idle wakeups when `sessions.is_empty()` (`poll(..., -1)` woken instantaneously by `wake_rd`).
/// - Joined synchronously by `OciNetBridge::stop()` -> `< 1ms` port release, zero `EADDRINUSE`!
fn serve_published_udp_port(
    host_udp: UdpSocket,
    container_port: u16,
    dial_tx: mpsc::Sender<NetNsCmd>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let host_fd = host_udp.as_raw_fd();
    let wake_fd = wake_rd.raw_fd();
    let mut sessions: Vec<UdpNatSession> = Vec::with_capacity(MAX_UDP_SESSIONS_PER_PORT);
    let mut pfds: Vec<libc::pollfd> = Vec::with_capacity(MAX_UDP_SESSIONS_PER_PORT + 2);
    let mut buf = [0u8; 65535];

    while !stop.load(Ordering::Relaxed) {
        pfds.clear();
        pfds.push(libc::pollfd {
            fd: host_fd,
            events: libc::POLLIN,
            revents: 0,
        });
        pfds.push(libc::pollfd {
            fd: wake_fd,
            events: libc::POLLIN,
            revents: 0,
        });
        for s in &sessions {
            pfds.push(libc::pollfd {
                fd: s.ct_sock.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            });
        }

        let timeout_ms = if sessions.is_empty() { -1 } else { 2000 };
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), pfds.len() as libc::nfds_t, timeout_ms) };
        if stop.load(Ordering::Relaxed) {
            break;
        }
        if rc > 0 && (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            break;
        }

        let now = Instant::now();

        // 1. Drain replies from container-netns UDP sockets back to their host clients
        //    AND handle POLLERR / POLLHUP (e.g. ICMP Port Unreachable ECONNREFUSED on connected UDP)
        //    so a closed container UDP port NEVER causes 100% CPU poll() busy-spin!
        let mut drop_indices: Vec<usize> = Vec::new();
        if rc > 0 {
            for (idx, sess) in sessions.iter_mut().enumerate() {
                let rev = pfds[idx + 2].revents;
                if (rev & (libc::POLLIN | libc::POLLERR | libc::POLLHUP)) != 0 {
                    let mut drained = 0usize;
                    let mut dead = (rev & (libc::POLLERR | libc::POLLHUP)) != 0;
                    while drained < 64 {
                        match sess.ct_sock.recv(&mut buf) {
                            Ok(n) if n > 0 => {
                                let _ = host_udp.send_to(&buf[..n], sess.client_addr);
                                sess.last_active = now;
                                drained += 1;
                                dead = false;
                            }
                            Ok(_) => break,
                            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                            Err(_) => {
                                // recv() cleared sk_err (e.g. ECONNREFUSED); evict broken session cleanly!
                                dead = true;
                                break;
                            }
                        }
                    }
                    if dead {
                        drop_indices.push(idx);
                    }
                }
            }
        }
        for idx in drop_indices.into_iter().rev() {
            sessions.swap_remove(idx);
        }

        // 2. Drain incoming datagrams from host clients -> container-netns UDP sessions (bounded per poll!)
        if rc > 0 && (pfds[0].revents & libc::POLLIN) != 0 {
            let mut in_burst = 0usize;
            while in_burst < 128 && !stop.load(Ordering::Relaxed) {
                match host_udp.recv_from(&mut buf) {
                    Ok((n, src_addr)) => {
                        in_burst += 1;
                        if let Some(sess) = sessions.iter_mut().find(|s| s.client_addr == src_addr) {
                            let _ = sess.ct_sock.send(&buf[..n]);
                            sess.last_active = now;
                        } else {
                            if sessions.len() >= MAX_UDP_SESSIONS_PER_PORT {
                                if let Some((oldest_i, _)) = sessions
                                    .iter()
                                    .enumerate()
                                    .min_by_key(|(_, s)| s.last_active)
                                {
                                    sessions.swap_remove(oldest_i);
                                }
                            }
                            let (rtx, rrx) = mpsc::sync_channel(1);
                            if dial_tx
                                .send(NetNsCmd::OpenUdpSession {
                                    port: container_port,
                                    reply: rtx,
                                })
                                .is_ok()
                            {
                                if let Ok(Ok(ct_sock)) = rrx.recv_timeout(Duration::from_secs(2)) {
                                    let _ = ct_sock.send(&buf[..n]);
                                    sessions.push(UdpNatSession {
                                        client_addr: src_addr,
                                        ct_sock,
                                        last_active: now,
                                    });
                                }
                            }
                        }
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                    Err(_) => break,
                }
            }
        }

        // 3. Evict idle NAT sessions (> 60s)
        sessions.retain(|s| now.duration_since(s.last_active) < Duration::from_secs(UDP_SESSION_IDLE_SECS));
    }
}

fn relay_one_way(mut src: TcpStream, mut dst: TcpStream, stop: Arc<AtomicBool>) {
    let mut buf = [0u8; 16384];
    let mut last_io = Instant::now();
    while !stop.load(Ordering::Relaxed) {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                last_io = Instant::now();
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(ref e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                if last_io.elapsed() >= Duration::from_secs(RELAY_IDLE_TIMEOUT_SECS) {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    let _ = dst.shutdown(std::net::Shutdown::Write);
}

fn pump_tcp_pair(a: TcpStream, b: TcpStream, stop: Arc<AtomicBool>) {
    let _ = a.set_nodelay(true);
    let _ = b.set_nodelay(true);
    let poll_to = Some(Duration::from_secs(RELAY_POLL_TIMEOUT_SECS));
    let _ = a.set_read_timeout(poll_to);
    let _ = b.set_read_timeout(poll_to);
    let _ = a.set_write_timeout(Some(Duration::from_secs(15)));
    let _ = b.set_write_timeout(Some(Duration::from_secs(15)));

    let (Ok(a_r), Ok(b_w)) = (a.try_clone(), b.try_clone()) else {
        return;
    };
    let st_sub = Arc::clone(&stop);
    let t = thread::spawn(move || relay_one_way(a_r, b_w, st_sub));
    relay_one_way(b, a, stop);
    let _ = t.join();
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build_dns_query(name: &str, qtype: u16) -> Vec<u8> {
        let mut q = vec![
            0x12, 0x34, // ID
            0x01, 0x00, // RD=1
            0x00, 0x01, // QDCOUNT=1
            0x00, 0x00, // ANCOUNT=0
            0x00, 0x00, // NSCOUNT=0
            0x00, 0x00, // ARCOUNT=0
        ];
        for label in name.split('.') {
            q.push(label.len() as u8);
            q.extend_from_slice(label.as_bytes());
        }
        q.push(0);
        q.extend_from_slice(&qtype.to_be_bytes());
        q.extend_from_slice(&1u16.to_be_bytes()); // IN
        q
    }

    #[test]
    fn pod_dns_resolves_sibling_a_and_nodata_aaaa() {
        let mut hosts = HashSet::new();
        hosts.insert("db".into());
        hosts.insert("redis".into());

        let q_a = build_dns_query("db", 1);
        let resp_a = try_resolve_pod_dns(&q_a, &hosts).expect("db A must resolve locally");
        assert_eq!(resp_a[0..2], [0x12, 0x34]);
        assert_eq!(resp_a[7], 1); // ANCOUNT=1
        assert_eq!(&resp_a[resp_a.len() - 4..], &[127, 0, 0, 1]);

        let q_aaaa = build_dns_query("db", 28);
        let resp_aaaa = try_resolve_pod_dns(&q_aaaa, &hosts).expect("db AAAA must return NOERROR NODATA");
        assert_eq!(resp_aaaa[3] & 0x0F, 0); // NOERROR
        assert_eq!(resp_aaaa[7], 0); // ANCOUNT=0

        let q_srv = build_dns_query("db", 33);
        let resp_srv = try_resolve_pod_dns(&q_srv, &hosts).expect("db SRV must return NOERROR NODATA without leaking upstream");
        assert_eq!(resp_srv[3] & 0x0F, 0); // NOERROR
        assert_eq!(resp_srv[7], 0); // ANCOUNT=0

        let q_ext = build_dns_query("example.com", 1);
        assert!(try_resolve_pod_dns(&q_ext, &hosts).is_none());
    }
}
