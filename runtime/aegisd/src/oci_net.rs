//! M4 (v1.1): Pure-Rust `CLONE_NEWNET` Isolation + `setns(net)` Per-Container Bridge.
//!
//! Why this architecture beats host `iptables` and external TAP helpers on Android GKI:
//! 1. **Zero host `iptables` mutations** (Red Line #2) and **zero `/dev/tun` attack surface**.
//! 2. **Physical abstract Unix socket isolation (`@jdwp`, `@adbd`, `@property_service`)** even on
//!    GKI 5.15 without Landlock ABI v6!
//! 3. **Linux socket netns affinity**: sockets created inside a single dedicated per-container
//!    `setns(ct_net_fd, CLONE_NEWNET)` thread (`oci-netns-<id>`) permanently belong to the
//!    container's network namespace even when served from regular host-netns `aegisd` threads!
//! 4. Provides three bridged services inside the isolated netns:
//!    - **`127.0.53.1:53` (UDP + TCP)**: forwards DNS queries to App's live `DnsResolver` port.
//!    - **`127.0.53.2:<egress_port>` (TCP)**: forwards outbound HTTP/CONNECT/SOCKS5 traffic to
//!      App's unprivileged `AegisVpnProxy` (`127.0.0.1:<app_proxy_port>`), giving OCI containers
//!      automatic Android VPN + Wi-Fi/5G routing AND App-side anti-SSRF protection!
//!    - **Published inbound ports (`-p 127.0.0.1:<host_port>:<container_port>`)**: binds strictly
//!      on host `127.0.0.1` (`host_port >= 1024`) and dials `127.0.0.1:<container_port>` inside
//!      the container's netns with bounded concurrency (max 64 connections per port)!

use aegis_proto::{OciPortMapping, DNS_FORWARD_BIND_ADDR};
use std::collections::HashSet;
use std::ffi::CString;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::AsRawFd;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::Duration;

use crate::dns_fwd::build_servfail;

const MAX_PUBLISHED_PORTS: usize = 32;
const MAX_INFLIGHT_DNS_PER_CT: usize = 32;
const MAX_CONNS_PER_PORT: usize = 64;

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

pub struct OciNetBridge {
    pub egress_port: u16,
    stop: Arc<AtomicBool>,
    dial_tx: Mutex<Option<mpsc::Sender<NetNsCmd>>>,
    host_proxy_port: Arc<AtomicU16>,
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
            if !seen_host_ports.insert(p.host_port) {
                return Err(format!("duplicate published host port {}", p.host_port));
            }
        }

        // Open container's network namespace FD in parent
        let ns_path = CString::new(format!("/proc/{leader_pid}/ns/net")).unwrap();
        let net_fd = unsafe { libc::open(ns_path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
        if net_fd < 0 {
            return Err(format!(
                "open /proc/{leader_pid}/ns/net failed: {}",
                std::io::Error::last_os_error()
            ));
        }

        // Bind ALL host-side published port listeners FIRST so port conflicts fail fast & cleanly!
        let mut host_listeners: Vec<(OciPortMapping, TcpListener)> = Vec::with_capacity(ports.len());
        for p in ports {
            let bind_addr = format!("127.0.0.1:{}", p.host_port);
            match TcpListener::bind(&bind_addr) {
                Ok(l) => {
                    let _ = l.set_nonblocking(true);
                    host_listeners.push((p.clone(), l));
                }
                Err(e) => {
                    unsafe { libc::close(net_fd); }
                    return Err(format!("bind host published port {bind_addr} failed: {e}"));
                }
            }
        }

        // Spawn single dedicated thread that enters container's CLONE_NEWNET ONCE, binds container
        // DNS + egress sockets, sends them back, and serves DialContainer commands!
        let (setup_tx, setup_rx) =
            mpsc::sync_channel::<Result<(UdpSocket, Option<TcpListener>, TcpListener, u16), String>>(1);
        let (dial_tx, dial_rx) = mpsc::channel::<NetNsCmd>();

        thread::Builder::new()
            .name(format!("oci-netns-{inst_id}"))
            .spawn(move || {
                let rc = unsafe { libc::setns(net_fd, libc::CLONE_NEWNET) };
                let err = std::io::Error::last_os_error();
                unsafe { libc::close(net_fd); }
                if rc != 0 {
                    let _ = setup_tx.send(Err(format!("setns(CLONE_NEWNET) failed: {err}")));
                    return;
                }

                let dns_udp = match UdpSocket::bind(DNS_FORWARD_BIND_ADDR) {
                    Ok(s) => {
                        let _ = s.set_read_timeout(Some(Duration::from_millis(400)));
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

                // Serve container-netns outbound dials for published host ports until Shutdown
                while let Ok(cmd) = dial_rx.recv() {
                    match cmd {
                        NetNsCmd::DialContainer { port, reply } => {
                            let target: SocketAddr =
                                format!("127.0.0.1:{port}").parse().unwrap();
                            let res = TcpStream::connect_timeout(&target, Duration::from_secs(3))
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

        let stop = Arc::new(AtomicBool::new(false));
        let host_proxy_port = Arc::new(AtomicU16::new(initial_host_proxy_port));

        // 1. Container-netns DNS UDP + TCP forwarders -> host App DnsResolver
        let dns_inflight = Arc::new(AtomicUsize::new(0));
        {
            let p_ref = Arc::clone(&app_dns_port);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let _ = thread::Builder::new()
                .name(format!("oci-dnsu-{inst_id}"))
                .spawn(move || serve_netns_dns_udp(dns_udp, p_ref, inf, st));
        }
        if let Some(tcp_l) = dns_tcp {
            let p_ref = Arc::clone(&app_dns_port);
            let inf = Arc::clone(&dns_inflight);
            let st = Arc::clone(&stop);
            let _ = thread::Builder::new()
                .name(format!("oci-dnst-{inst_id}"))
                .spawn(move || serve_netns_dns_tcp(tcp_l, p_ref, inf, st));
        }

        // 2. Container-netns Egress Relay (`127.0.53.2:<egress_port>` -> host App AegisVpnProxy)
        {
            let hp = Arc::clone(&host_proxy_port);
            let st = Arc::clone(&stop);
            let _ = thread::Builder::new()
                .name(format!("oci-egress-{inst_id}"))
                .spawn(move || serve_netns_egress(egress_listener, hp, st));
        }

        // 3. Host Published Port Listeners (`127.0.0.1:<host_port>` -> container `127.0.0.1:<container_port>`)
        for (pm, listener) in host_listeners {
            let tx = dial_tx.clone();
            let st = Arc::clone(&stop);
            let cport = pm.container_port;
            let _ = thread::Builder::new()
                .name(format!("oci-p-{inst_id}-{}", pm.host_port))
                .spawn(move || serve_published_port(listener, cport, tx, st));
        }

        Ok(Self {
            egress_port,
            stop,
            dial_tx: Mutex::new(Some(dial_tx)),
            host_proxy_port,
        })
    }

    pub fn update_host_proxy_port(&self, port: u16) {
        self.host_proxy_port.store(port, Ordering::SeqCst);
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Ok(mut guard) = self.dial_tx.lock() {
            if let Some(tx) = guard.take() {
                let _ = tx.send(NetNsCmd::Shutdown);
            }
        }
    }
}

impl Drop for OciNetBridge {
    fn drop(&mut self) {
        self.stop();
    }
}

fn serve_netns_dns_udp(
    listener: UdpSocket,
    app_port: Arc<AtomicU16>,
    inflight: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
) {
    let mut buf = [0u8; 4096];
    while !stop.load(Ordering::Relaxed) {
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
                        // Opened in host netns -> reaches App DnsResolver on host 127.0.0.1:<port>!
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
) {
    let raw_fd = listener.as_raw_fd();
    while !stop.load(Ordering::Relaxed) {
        let mut pfd = libc::pollfd {
            fd: raw_fd,
            events: libc::POLLIN,
            revents: 0,
        };
        if unsafe { libc::poll(&mut pfd, 1, 400) } <= 0 || (pfd.revents & libc::POLLIN) == 0 {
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
                if let Ok(mut upstream) = TcpStream::connect(format!("127.0.0.1:{port}")) {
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
) {
    let raw_fd = listener.as_raw_fd();
    let inflight = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Relaxed) {
        let mut pfd = libc::pollfd {
            fd: raw_fd,
            events: libc::POLLIN,
            revents: 0,
        };
        if unsafe { libc::poll(&mut pfd, 1, 400) } <= 0 || (pfd.revents & libc::POLLIN) == 0 {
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
            let _ = thread::Builder::new().name("oci-eg-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let dst: SocketAddr = format!("127.0.0.1:{target_port}").parse().unwrap();
                if let Ok(upstream) = TcpStream::connect_timeout(&dst, Duration::from_secs(5)) {
                    pump_tcp_pair(client, upstream);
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
) {
    let raw_fd = listener.as_raw_fd();
    let inflight = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Relaxed) {
        let mut pfd = libc::pollfd {
            fd: raw_fd,
            events: libc::POLLIN,
            revents: 0,
        };
        if unsafe { libc::poll(&mut pfd, 1, 400) } <= 0 || (pfd.revents & libc::POLLIN) == 0 {
            continue;
        }
        if let Ok((client, _)) = listener.accept() {
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_CONNS_PER_PORT) else {
                continue;
            };
            let tx_c = dial_tx.clone();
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
                        pump_tcp_pair(client, ct_stream);
                    }
                }
            });
        }
    }
}

fn pump_tcp_pair(a: TcpStream, b: TcpStream) {
    let _ = a.set_nodelay(true);
    let _ = b.set_nodelay(true);
    let _ = a.set_read_timeout(Some(Duration::from_secs(120)));
    let _ = b.set_read_timeout(Some(Duration::from_secs(120)));

    let (Ok(mut a_r), Ok(mut b_w)) = (a.try_clone(), b.try_clone()) else {
        return;
    };
    let mut b_r = b;
    let mut a_w = a;

    let t = thread::spawn(move || {
        let _ = std::io::copy(&mut a_r, &mut b_w);
        let _ = b_w.shutdown(std::net::Shutdown::Write);
    });
    let _ = std::io::copy(&mut b_r, &mut a_w);
    let _ = a_w.shutdown(std::net::Shutdown::Write);
    let _ = t.join();
}
