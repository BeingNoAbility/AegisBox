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
use std::collections::HashSet;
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
    DialContainer {
        port: u16,
        reply: mpsc::SyncSender<Result<TcpStream, String>>,
    },
    OpenUdpSession {
        port: u16,
        reply: mpsc::SyncSender<Result<UdpSocket, String>>,
    },
    Shutdown,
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

pub struct OciNetBridge {
    pub egress_port: u16,
    stop: Arc<AtomicBool>,
    wake_wr: Mutex<Option<File>>,
    dial_tx: Mutex<Option<mpsc::Sender<NetNsCmd>>>,
    host_proxy_port: Arc<AtomicU16>,
    port_threads: Mutex<Vec<JoinHandle<()>>>,
    bg_threads: Mutex<Vec<JoinHandle<()>>>,
}

impl OciNetBridge {
    pub fn start(
        inst_id: u32,
        leader_pid: i32,
        ports: &[OciPortMapping],
        app_dns_port: Arc<AtomicU16>,
        initial_host_proxy_port: u16,
    ) -> Result<Self, String> {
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

        // Open container's network namespace FD wrapped in RAII File (zero FD leak on any error!)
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

        // Bind ALL host-side published TCP & UDP listeners FIRST so port conflicts fail fast & cleanly!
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

        let stop = Arc::new(AtomicBool::new(false));
        let stop_dial = Arc::clone(&stop);

        // Spawn single dedicated thread that enters container's CLONE_NEWNET ONCE, binds container
        // DNS + egress sockets, sends them back, and serves DialContainer commands!
        let (setup_tx, setup_rx) =
            mpsc::sync_channel::<Result<(UdpSocket, Option<TcpListener>, TcpListener, u16), String>>(1);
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

                if setup_tx
                    .send(Ok((dns_udp, dns_tcp, egress_listener, egress_port)))
                    .is_err()
                {
                    return;
                }

                // Serve container-netns outbound dials (TCP & UDP NAT sessions) until Shutdown
                while let Ok(cmd) = dial_rx.recv() {
                    match cmd {
                        NetNsCmd::DialContainer { port, reply } => {
                            if stop_dial.load(Ordering::Relaxed) {
                                let _ = reply.send(Err("bridge stopping".into()));
                                break;
                            }
                            let target: SocketAddr =
                                format!("127.0.0.1:{port}").parse().unwrap();
                            let res = TcpStream::connect_timeout(&target, Duration::from_secs(3))
                                .map_err(|e| e.to_string());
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

        let (dns_udp, dns_tcp, egress_listener, egress_port) = setup_rx
            .recv()
            .map_err(|_| "oci-netns thread terminated during setup".to_string())??;

        let host_proxy_port = Arc::new(AtomicU16::new(initial_host_proxy_port));
        let mut bg_threads = vec![netns_handle];

        // 1. Container-netns DNS UDP + TCP forwarders -> host App DnsResolver
        let dns_inflight = Arc::new(AtomicUsize::new(0));
        {
            let p_ref = Arc::clone(&app_dns_port);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-dnsu-{inst_id}"))
                .spawn(move || serve_netns_dns_udp(dns_udp, p_ref, inf, st, wk))
            {
                bg_threads.push(h);
            }
        }
        if let Some(tcp_l) = dns_tcp {
            let p_ref = Arc::clone(&app_dns_port);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-dnst-{inst_id}"))
                .spawn(move || serve_netns_dns_tcp(tcp_l, p_ref, inf, st, wk))
            {
                bg_threads.push(h);
            }
        }

        // 2. Container-netns Egress Relay (`127.0.53.2:<egress_port>` -> host App AegisVpnProxy)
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

        // 3. Host Published Port Listeners (TCP & single-threaded bounded UDP NAT -> container 127.0.0.1:<port>)
        let mut port_threads = Vec::with_capacity(host_tcp_listeners.len() + host_udp_listeners.len());
        for (pm, listener) in host_tcp_listeners {
            let tx = dial_tx.clone();
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            let cport = pm.container_port;
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-pt-{inst_id}-{}", pm.host_port))
                .spawn(move || serve_published_port(listener, cport, tx, st, wk))
            {
                port_threads.push(h);
            }
        }
        for (pm, udp_sock) in host_udp_listeners {
            let tx = dial_tx.clone();
            let st = Arc::clone(&stop);
            let wk = Arc::clone(&wake_rd);
            let cport = pm.container_port;
            if let Ok(h) = thread::Builder::new()
                .name(format!("oci-pu-{inst_id}-{}", pm.host_port))
                .spawn(move || serve_published_udp_port(udp_sock, cport, tx, st, wk))
            {
                port_threads.push(h);
            }
        }

        Ok(Self {
            egress_port,
            stop,
            wake_wr: Mutex::new(Some(wake_wr)),
            dial_tx: Mutex::new(Some(dial_tx)),
            host_proxy_port,
            port_threads: Mutex::new(port_threads),
            bg_threads: Mutex::new(bg_threads),
        })
    }

    pub fn update_host_proxy_port(&self, port: u16) {
        self.host_proxy_port.store(port, Ordering::SeqCst);
    }

    /// Synchronously stop all host published-port listeners before returning so immediate
    /// container restart NEVER races with `EADDRINUSE` (`M4-A2-P1-1`).
    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        // Closing wake_wr triggers immediate POLLHUP on wake_rd in EVERY poll() listener thread!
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
        // Join all host published-port listeners so every 127.0.0.1:<host_port> socket is dropped!
        if let Ok(mut guard) = self.port_threads.lock() {
            for h in guard.drain(..) {
                let _ = h.join();
            }
        }
        // Also join background DNS/egress/netns threads cleanly (all woken by wake_wr EOF!)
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

fn serve_netns_dns_udp(
    listener: UdpSocket,
    app_port: Arc<AtomicU16>,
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
                let port = app_port.load(Ordering::Relaxed);
                let query = buf[..n].to_vec();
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
            if port == 0 {
                continue;
            }
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_INFLIGHT_DNS_PER_CT) else {
                continue;
            };
            let _ = thread::Builder::new().name("oci-dt-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let _ = client.set_read_timeout(Some(Duration::from_secs(5)));
                let _ = client.set_write_timeout(Some(Duration::from_secs(5)));
                let dst: SocketAddr = format!("127.0.0.1:{port}").parse().unwrap();
                if let Ok(mut upstream) = TcpStream::connect_timeout(&dst, Duration::from_secs(4)) {
                    let _ = upstream.set_read_timeout(Some(Duration::from_secs(5)));
                    let _ = upstream.set_write_timeout(Some(Duration::from_secs(5)));
                    let mut len_buf = [0u8; 2];
                    if client.read_exact(&mut len_buf).is_ok() {
                        let qlen = u16::from_be_bytes(len_buf) as usize;
                        if qlen > 0 && qlen <= 65535 {
                            let mut q = vec![0u8; qlen];
                            if client.read_exact(&mut q).is_ok()
                                && upstream.write_all(&len_buf).is_ok()
                                && upstream.write_all(&q).is_ok()
                            {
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
                    .send(NetNsCmd::DialContainer {
                        port: container_port,
                        reply: rtx,
                    })
                    .is_ok()
                {
                    if let Ok(Ok(ct_stream)) = rrx.recv_timeout(Duration::from_secs(4)) {
                        pump_tcp_pair(client, ct_stream, st_w);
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
