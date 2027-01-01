//! Kernel-UID-gated passwordless loopback HTTP/SOCKS5 proxy bridge (`127.0.53.1:<ephemeral_port>`).
//!
//! Solves GUI/browser clients (Firefox, Chromium, Electron) that ignore `user:pass@` embedded in
//! `http_proxy`/`https_proxy` env vars and loop on HTTP `407 Proxy Authentication Required`, while
//! eliminating proxy credentials from `/proc/*/environ` and blocking all unauthorized host UIDs:
//! 1. Unconditionally binds IPv4 `127.0.53.1:0` at `aegisd` startup (fixed for daemon lifetime so
//!    App restarts never break already-open Firefox/XFCE sessions).
//! 2. On every accepted TCP connection, verifies peer IP is `127.0.0.0/8` and looks up the kernel
//!    socket owner UID via O(1) `NETLINK_SOCK_DIAG` (`INET_DIAG_REQ_V2` with `INET_DIAG_NOCOOKIE`),
//!    falling back to `/proc/net/tcp` + `/proc/net/tcp6` (IPv4-mapped) if needed.
//! 3. Strictly filters socket TCP state to active client states (`ESTABLISHED`, `FIN_WAIT1`,
//!    `FIN_WAIT2`, `CLOSE_WAIT`, `LAST_ACK`, `CLOSING`), NEVER matching `TIME_WAIT (0x06)` where
//!    kernel `inet_timewait_sock` reports `uid == 0`.
//! 4. Authorizes ONLY `inst.lane_a_uid` of a live `!is_oci` `Running` instance with `proxy_url.is_some()`,
//!    or `uid == 0` (container Lane B) when at least one such desktop instance is active.
//! 5. Connects inward to App's `0600` `<cache>/run/vpn_proxy.sock` (`SO_PEERCRED == expected_app_uid` +
//!    64-byte mutual constant-time token exchange) and splices bytes transparently with half-close.

use aegis_proto::InstanceState;
use std::fs;
use std::io::{Read, Write};
use std::mem::MaybeUninit;
use std::net::{Ipv4Addr, Shutdown, SocketAddr, TcpListener, TcpStream};
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crate::container::ContainerRuntime;
use crate::unix_util::{constant_time_eq, verify_peer_uid, zeroize_string};

const MAX_BRIDGE_TUNNELS: usize = 256;
const IDLE_TIMEOUT_SECS: u64 = 120;
const POLL_SLICE_SECS: u64 = 20;
const HANDSHAKE_TIMEOUT_SECS: u64 = 5;

const NETLINK_SOCK_DIAG: libc::c_int = 4;
const SOCK_DIAG_BY_FAMILY: u16 = 20;
const INET_DIAG_NOCOOKIE: [u32; 2] = [u32::MAX, u32::MAX];

// Linux kernel include/net/tcp_states.h
const TCP_ESTABLISHED: u8 = 0x01;
const TCP_FIN_WAIT1: u8 = 0x04;
const TCP_FIN_WAIT2: u8 = 0x05;
const TCP_CLOSE_WAIT: u8 = 0x08;
const TCP_LAST_ACK: u8 = 0x09;
const TCP_CLOSING: u8 = 0x0B;

/// Only active non-TIME_WAIT client socket states are eligible for UID attribution.
/// Explicitly excludes `TIME_WAIT (0x06)` (where `inet_timewait_sock` has no `sk_socket` -> `uid=0`),
/// `LISTEN (0x0A)`, `SYN_SENT (0x02)`, `SYN_RECV (0x03)`, and `NEW_SYN_RECV (0x0C)`.
pub(crate) fn is_allowed_tcp_client_state(state: u8) -> bool {
    matches!(
        state,
        TCP_ESTABLISHED | TCP_FIN_WAIT1 | TCP_FIN_WAIT2 | TCP_CLOSE_WAIT | TCP_LAST_ACK | TCP_CLOSING
    )
}

#[repr(C)]
#[derive(Clone, Copy)]
struct NlMsgHdr {
    nlmsg_len: u32,
    nlmsg_type: u16,
    nlmsg_flags: u16,
    nlmsg_seq: u32,
    nlmsg_pid: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct InetDiagSockId {
    idiag_sport: u16,
    idiag_dport: u16,
    idiag_src: [u32; 4],
    idiag_dst: [u32; 4],
    idiag_if: u32,
    idiag_cookie: [u32; 2],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct InetDiagReqV2 {
    sdiag_family: u8,
    sdiag_protocol: u8,
    idiag_ext: u8,
    pad: u8,
    idiag_states: u32,
    id: InetDiagSockId,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct InetDiagMsg {
    idiag_family: u8,
    idiag_state: u8,
    idiag_timer: u8,
    idiag_retrans: u8,
    id: InetDiagSockId,
    idiag_expires: u32,
    idiag_rqueue: u32,
    idiag_wqueue: u32,
    idiag_uid: u32,
    idiag_inode: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct NlDiagQuery {
    hdr: NlMsgHdr,
    req: InetDiagReqV2,
}

struct BridgeTarget {
    sock_path: String,
    token: String,
    expected_app_uid: u32,
}

impl Drop for BridgeTarget {
    fn drop(&mut self) {
        zeroize_string(&mut self.token);
    }
}

struct SlotGuard(Arc<AtomicUsize>);
impl Drop for SlotGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn try_acquire_slot(counter: &Arc<AtomicUsize>) -> Option<SlotGuard> {
    let mut cur = counter.load(Ordering::Acquire);
    loop {
        if cur >= MAX_BRIDGE_TUNNELS {
            return None;
        }
        match counter.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(SlotGuard(Arc::clone(counter))),
            Err(v) => cur = v,
        }
    }
}

pub struct VpnProxyBridge {
    bound_port: u16,
    target: Arc<Mutex<Option<BridgeTarget>>>,
}

impl VpnProxyBridge {
    /// Unconditionally bind `127.0.53.1:0` at daemon startup and launch the UID-gated accept thread.
    pub fn start(
        runtime: Arc<ContainerRuntime>,
        shutdown: Arc<AtomicBool>,
    ) -> Result<Arc<Self>, String> {
        let listener = TcpListener::bind("127.0.53.1:0")
            .map_err(|e| format!("bind 127.0.53.1:0 failed: {e}"))?;
        let bound_port = listener
            .local_addr()
            .map_err(|e| format!("local_addr failed: {e}"))?
            .port();
        listener
            .set_nonblocking(true)
            .map_err(|e| format!("set_nonblocking failed: {e}"))?;

        let target = Arc::new(Mutex::new(None));
        let use_proc_fallback = Arc::new(AtomicBool::new(false));
        let inflight = Arc::new(AtomicUsize::new(0));

        let bridge = Arc::new(Self {
            bound_port,
            target: Arc::clone(&target),
        });

        let t_target = Arc::clone(&target);
        let t_fallback = use_proc_fallback;
        thread::Builder::new()
            .name("vpn-bridge".into())
            .spawn(move || {
                serve_accept_loop(
                    listener,
                    bound_port,
                    runtime,
                    t_target,
                    t_fallback,
                    inflight,
                    shutdown,
                );
            })
            .map_err(|e| format!("spawn vpn-bridge thread failed: {e}"))?;

        Ok(bridge)
    }

    pub fn proxy_url(&self) -> String {
        format!("http://127.0.53.1:{}", self.bound_port)
    }

    /// Validate and atomically update the App's `<cache>/run/vpn_proxy.sock` endpoint + 64-hex token.
    pub fn update_target(
        &self,
        app_data_dir: &str,
        expected_app_uid: u32,
        sock_path: Option<String>,
        token: Option<String>,
    ) -> Result<(), String> {
        let Some(sp) = sock_path
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
        else {
            *crate::sys::lock_or_recover(&self.target) = None;
            return Ok(());
        };
        let Some(tok) = token
            .map(|t| t.trim().to_string())
            .filter(|t| t.len() == 64 && t.bytes().all(|b| b.is_ascii_hexdigit()))
        else {
            return Err("vpn_proxy bridge token must be a 64-char hex 256-bit token".into());
        };

        let run_root = PathBuf::from(app_data_dir).join("cache/run");
        let run_canon = fs::canonicalize(&run_root)
            .map_err(|e| format!("canonicalize cache/run failed: {e}"))?;
        let sock_p = Path::new(&sp);
        let parent = sock_p
            .parent()
            .ok_or_else(|| "invalid vpn_proxy sock_path".to_string())?;
        let parent_canon = fs::canonicalize(parent)
            .map_err(|e| format!("canonicalize vpn_proxy sock parent failed: {e}"))?;
        if !parent_canon.starts_with(&run_canon) {
            return Err(format!(
                "vpn_proxy sock_path {} escapes {}",
                sp,
                run_canon.display()
            ));
        }
        let fname = sock_p
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|n| !n.is_empty() && !n.contains('/') && *n != "." && *n != "..")
            .ok_or_else(|| "invalid vpn_proxy sock filename".to_string())?;
        let safe_path = parent_canon.join(fname).to_string_lossy().into_owned();

        *crate::sys::lock_or_recover(&self.target) = Some(BridgeTarget {
            sock_path: safe_path,
            token: tok,
            expected_app_uid,
        });
        Ok(())
    }
}

fn serve_accept_loop(
    listener: TcpListener,
    local_port: u16,
    runtime: Arc<ContainerRuntime>,
    target: Arc<Mutex<Option<BridgeTarget>>>,
    use_proc_fallback: Arc<AtomicBool>,
    inflight: Arc<AtomicUsize>,
    shutdown: Arc<AtomicBool>,
) {
    let raw_fd = listener.as_raw_fd();
    let local_ip = Ipv4Addr::new(127, 0, 53, 1);

    while !shutdown.load(Ordering::Relaxed) {
        let mut pfd = libc::pollfd {
            fd: raw_fd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid stack-allocated `pollfd` of length 1 referencing live `listener`.
        let prc = unsafe { libc::poll(&mut pfd, 1, 500) };
        if prc <= 0 || (pfd.revents & libc::POLLIN) == 0 {
            continue;
        }
        match listener.accept() {
            Ok((client, peer_addr)) => {
                let SocketAddr::V4(peer_v4) = peer_addr else {
                    continue;
                };
                let peer_ip = *peer_v4.ip();
                let peer_port = peer_v4.port();
                if !peer_ip.is_loopback() {
                    continue;
                }
                let Some(slot) = try_acquire_slot(&inflight) else {
                    continue;
                };
                let rt = Arc::clone(&runtime);
                let tgt = Arc::clone(&target);
                let fb = Arc::clone(&use_proc_fallback);
                let stop = Arc::clone(&shutdown);
                let _ = thread::Builder::new().name("vpn-br-w".into()).spawn(move || {
                    let _guard = slot;
                    handle_client(client, peer_ip, peer_port, local_ip, local_port, &rt, &tgt, &fb, &stop);
                });
            }
            Err(_) => {}
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn handle_client(
    client: TcpStream,
    peer_ip: Ipv4Addr,
    peer_port: u16,
    local_ip: Ipv4Addr,
    local_port: u16,
    runtime: &ContainerRuntime,
    target_lock: &Mutex<Option<BridgeTarget>>,
    use_proc_fallback: &AtomicBool,
    shutdown: &AtomicBool,
) {
    // 1. Kernel socket owner UID attribution (fail-closed on any lookup failure!)
    let Some(client_uid) = lookup_tcp_client_uid(peer_ip, peer_port, local_ip, local_port, use_proc_fallback) else {
        return;
    };
    if !is_uid_authorized_for_desktop_proxy(runtime, client_uid) {
        return;
    }

    // 2. Snapshot active App unix bridge target (fail-closed if App bridge not yet configured)
    let (sock_path, mut token, expected_app_uid) = {
        let guard = crate::sys::lock_or_recover(target_lock);
        let Some(ref t) = *guard else {
            return;
        };
        (t.sock_path.clone(), t.token.clone(), t.expected_app_uid)
    };

    // 3. Connect inward to App's 0600 vpn_proxy.sock + SO_PEERCRED + 64-byte mutual token handshake
    let mut upstream = match UnixStream::connect(&sock_path) {
        Ok(s) => s,
        Err(_) => {
            zeroize_string(&mut token);
            return;
        }
    };
    if verify_peer_uid(upstream.as_raw_fd(), expected_app_uid).is_err() {
        zeroize_string(&mut token);
        return;
    }
    let _ = upstream.set_read_timeout(Some(Duration::from_secs(HANDSHAKE_TIMEOUT_SECS)));
    let _ = upstream.set_write_timeout(Some(Duration::from_secs(HANDSHAKE_TIMEOUT_SECS)));
    let handshake_ok = (|| -> bool {
        if upstream.write_all(token.as_bytes()).is_err() {
            return false;
        }
        let mut ack = [0u8; 64];
        if upstream.read_exact(&mut ack).is_err() {
            return false;
        }
        let ack_str = std::str::from_utf8(&ack).unwrap_or("");
        constant_time_eq(ack_str, &token)
    })();
    zeroize_string(&mut token);
    if !handshake_ok {
        return;
    }

    // 4. Transparent bidirectional splice with half-close + idle timeout + synchronous join
    let _ = client.set_nodelay(true);
    let _ = client.set_read_timeout(Some(Duration::from_secs(POLL_SLICE_SECS)));
    let _ = client.set_write_timeout(Some(Duration::from_secs(POLL_SLICE_SECS)));
    let _ = upstream.set_read_timeout(Some(Duration::from_secs(POLL_SLICE_SECS)));
    let _ = upstream.set_write_timeout(Some(Duration::from_secs(POLL_SLICE_SECS)));

    let Ok(mut tcp_in) = client.try_clone() else {
        return;
    };
    let mut tcp_out = client;
    let Ok(mut unix_out) = upstream.try_clone() else {
        return;
    };
    let mut unix_in = upstream;

    let started = Instant::now();
    let last_active_ms = Arc::new(AtomicU64::new(0));
    let last_active_c = Arc::clone(&last_active_ms);
    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_c = Arc::clone(&stop_flag);

    // Client TCP -> App AF_UNIX
    let t_c2u = thread::spawn(move || {
        let mut buf = [0u8; 16384];
        while !stop_c.load(Ordering::Relaxed) {
            match tcp_in.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => {
                    last_active_c.store(started.elapsed().as_millis() as u64, Ordering::Relaxed);
                    if unix_out.write_all(&buf[..n]).is_err() {
                        break;
                    }
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(ref e)
                    if e.kind() == std::io::ErrorKind::WouldBlock
                        || e.kind() == std::io::ErrorKind::TimedOut =>
                {
                    let now_ms = started.elapsed().as_millis() as u64;
                    if now_ms.saturating_sub(last_active_c.load(Ordering::Relaxed))
                        >= IDLE_TIMEOUT_SECS * 1000
                    {
                        break;
                    }
                }
                Err(_) => break,
            }
        }
        let _ = unix_out.shutdown(Shutdown::Write);
    });

    // App AF_UNIX -> Client TCP
    let mut buf = [0u8; 16384];
    while !shutdown.load(Ordering::Relaxed) {
        match unix_in.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                last_active_ms.store(started.elapsed().as_millis() as u64, Ordering::Relaxed);
                if tcp_out.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(ref e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(ref e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                let now_ms = started.elapsed().as_millis() as u64;
                if now_ms.saturating_sub(last_active_ms.load(Ordering::Relaxed))
                    >= IDLE_TIMEOUT_SECS * 1000
                {
                    break;
                }
            }
            Err(_) => break,
        }
    }

    stop_flag.store(true, Ordering::Release);
    let _ = tcp_out.shutdown(Shutdown::Both);
    let _ = unix_in.shutdown(Shutdown::Both);
    let _ = t_c2u.join();
}

/// Strictly authorize ONLY:
/// - `uid == inst.lane_a_uid` of an active `!is_oci` `Running` instance with `proxy_url.is_some()`, OR
/// - `uid == 0` (container Lane B `sudo`/`su`) when at least one such desktop instance is active.
/// Explicitly rejects Frozen/Stopped instances, OCI containers, Android apps (10000..19999),
/// `system (1000)`, `shell (2000)`, and `nobody (65534)`.
fn is_uid_authorized_for_desktop_proxy(runtime: &ContainerRuntime, uid: u32) -> bool {
    let guard = crate::sys::lock_or_recover(&runtime.instances);
    guard.values().any(|inst| {
        !inst.is_oci
            && inst.state == InstanceState::Running
            && inst.proxy_url.is_some()
            && (uid == inst.lane_a_uid || uid == 0)
    })
}

fn lookup_tcp_client_uid(
    peer_ip: Ipv4Addr,
    peer_port: u16,
    local_ip: Ipv4Addr,
    local_port: u16,
    use_proc_fallback: &AtomicBool,
) -> Option<u32> {
    if !use_proc_fallback.load(Ordering::Relaxed) {
        match lookup_uid_via_sock_diag(peer_ip, peer_port, local_ip, local_port) {
            SockDiagOutcome::Found(uid) => return Some(uid),
            SockDiagOutcome::DeniedPermanent => {
                use_proc_fallback.store(true, Ordering::Relaxed);
            }
            SockDiagOutcome::NotFound => {}
        }
    }
    lookup_uid_via_proc_net(peer_ip, peer_port, local_ip, local_port)
}

enum SockDiagOutcome {
    Found(u32),
    DeniedPermanent,
    NotFound,
}

fn lookup_uid_via_sock_diag(
    peer_ip: Ipv4Addr,
    peer_port: u16,
    local_ip: Ipv4Addr,
    local_port: u16,
) -> SockDiagOutcome {
    // SAFETY: `socket(2)` takes scalar domain/type/protocol constants with no pointer arguments.
    let raw_fd = unsafe {
        libc::socket(
            libc::AF_NETLINK,
            libc::SOCK_DGRAM | libc::SOCK_CLOEXEC,
            NETLINK_SOCK_DIAG,
        )
    };
    if raw_fd < 0 {
        let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
        return if matches!(err, libc::EACCES | libc::EPERM | libc::EPROTONOSUPPORT | libc::EAFNOSUPPORT) {
            SockDiagOutcome::DeniedPermanent
        } else {
            SockDiagOutcome::NotFound
        };
    }
    // SAFETY: `libc::socket` succeeded and returned a newly created, exclusively owned socket FD.
    let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };

    let tv = libc::timeval {
        tv_sec: 0,
        tv_usec: 250_000,
    };
    // SAFETY: `fd` is a live owned socket FD and `&tv` is a valid `libc::timeval` matching `socklen_t`.
    unsafe {
        let _ = libc::setsockopt(
            fd.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_RCVTIMEO,
            (&tv as *const libc::timeval).cast::<libc::c_void>(),
            std::mem::size_of::<libc::timeval>() as libc::socklen_t,
        );
        let _ = libc::setsockopt(
            fd.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_SNDTIMEO,
            (&tv as *const libc::timeval).cast::<libc::c_void>(),
            std::mem::size_of::<libc::timeval>() as libc::socklen_t,
        );
    }

    let query = NlDiagQuery {
        hdr: NlMsgHdr {
            nlmsg_len: std::mem::size_of::<NlDiagQuery>() as u32,
            nlmsg_type: SOCK_DIAG_BY_FAMILY,
            nlmsg_flags: libc::NLM_F_REQUEST as u16,
            nlmsg_seq: 1,
            nlmsg_pid: 0,
        },
        req: InetDiagReqV2 {
            sdiag_family: libc::AF_INET as u8,
            sdiag_protocol: libc::IPPROTO_TCP as u8,
            idiag_ext: 0,
            pad: 0,
            idiag_states: 0xFFFF_FFFF,
            id: InetDiagSockId {
                idiag_sport: peer_port.to_be(),
                idiag_dport: local_port.to_be(),
                idiag_src: [u32::from_ne_bytes(peer_ip.octets()), 0, 0, 0],
                idiag_dst: [u32::from_ne_bytes(local_ip.octets()), 0, 0, 0],
                idiag_if: 0,
                idiag_cookie: INET_DIAG_NOCOOKIE,
            },
        },
    };

    // SAFETY: `libc::sockaddr_nl` is a plain C struct of integers for which all-zeroes is valid.
    let mut nl_addr: libc::sockaddr_nl = unsafe { MaybeUninit::zeroed().assume_init() };
    nl_addr.nl_family = libc::AF_NETLINK as u16;

    // SAFETY: `fd` is a live owned Netlink socket FD, `&query` is a valid `#[repr(C)]` `NlDiagQuery`,
    // and `&nl_addr` is an initialized `sockaddr_nl` whose length matches `size_of::<sockaddr_nl>()`.
    let sent = unsafe {
        libc::sendto(
            fd.as_raw_fd(),
            (&query as *const NlDiagQuery).cast::<libc::c_void>(),
            std::mem::size_of::<NlDiagQuery>(),
            0,
            (&nl_addr as *const libc::sockaddr_nl).cast::<libc::sockaddr>(),
            std::mem::size_of::<libc::sockaddr_nl>() as libc::socklen_t,
        )
    };
    if sent < 0 {
        let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
        return if matches!(err, libc::EACCES | libc::EPERM | libc::EPROTONOSUPPORT) {
            SockDiagOutcome::DeniedPermanent
        } else {
            SockDiagOutcome::NotFound
        };
    }

    let mut resp_buf = [0u8; 512];
    // SAFETY: `fd` is a live owned socket FD and `resp_buf` provides `resp_buf.len()` writable bytes.
    let n = unsafe {
        libc::recv(
            fd.as_raw_fd(),
            resp_buf.as_mut_ptr().cast::<libc::c_void>(),
            resp_buf.len(),
            0,
        )
    };
    drop(fd);
    if n < std::mem::size_of::<NlMsgHdr>() as isize {
        return SockDiagOutcome::NotFound;
    }
    let n = n as usize;

    // SAFETY: Verified `n >= size_of::<NlMsgHdr>()`; `NlMsgHdr` is `Copy` plain integers and
    // `read_unaligned` does not require alignment on the byte buffer.
    let hdr: NlMsgHdr = unsafe { std::ptr::read_unaligned(resp_buf.as_ptr().cast::<NlMsgHdr>()) };
    let hdr_len = std::mem::size_of::<NlMsgHdr>();
    if hdr.nlmsg_type == libc::NLMSG_ERROR as u16 {
        if n >= hdr_len + 4 {
            let nl_err = i32::from_ne_bytes([
                resp_buf[hdr_len],
                resp_buf[hdr_len + 1],
                resp_buf[hdr_len + 2],
                resp_buf[hdr_len + 3],
            ]);
            let code = nl_err.saturating_neg();
            if matches!(code, libc::EACCES | libc::EPERM | libc::EPROTONOSUPPORT) {
                return SockDiagOutcome::DeniedPermanent;
            }
        }
        return SockDiagOutcome::NotFound;
    }

    let msg_len = std::mem::size_of::<InetDiagMsg>();
    if hdr.nlmsg_type == SOCK_DIAG_BY_FAMILY && n >= hdr_len + msg_len {
        // SAFETY: Verified `n >= hdr_len + size_of::<InetDiagMsg>()`; `InetDiagMsg` is `Copy`
        // plain integers and `read_unaligned` avoids alignment assumptions.
        let msg: InetDiagMsg = unsafe {
            std::ptr::read_unaligned(resp_buf[hdr_len..].as_ptr().cast::<InetDiagMsg>())
        };
        if is_allowed_tcp_client_state(msg.idiag_state) {
            return SockDiagOutcome::Found(msg.idiag_uid);
        }
    }

    SockDiagOutcome::NotFound
}

fn format_proc_ipv4_hex(ip: Ipv4Addr) -> String {
    format!("{:08X}", u32::from_ne_bytes(ip.octets()))
}

fn format_proc_ipv4_mapped_v6_hex(ip: Ipv4Addr) -> String {
    let v4_prefix = u32::from_ne_bytes([0, 0, 0xFF, 0xFF]);
    let v4_word = u32::from_ne_bytes(ip.octets());
    format!("0000000000000000{v4_prefix:08X}{v4_word:08X}")
}

/// Parse `/proc/net/tcp` (IPv4) or `/proc/net/tcp6` (IPv4-mapped dual-stack) for exact 4-tuple
/// `(local=peer_ip:peer_port, remote=local_ip:local_port)` with active non-TIME_WAIT TCP state.
pub(crate) fn parse_proc_net_tcp_uid(
    content: &str,
    want_local: &str,
    want_remote: &str,
) -> Option<u32> {
    for line in content.lines().skip(1) {
        let mut fields = line.split_whitespace();
        let _sl = fields.next()?;
        let local = fields.next()?;
        let remote = fields.next()?;
        let state_hex = fields.next()?;
        let _tx_rx = fields.next()?;
        let _tr_tm = fields.next()?;
        let _retrnsmt = fields.next()?;
        let uid_str = fields.next()?;

        if !local.eq_ignore_ascii_case(want_local) || !remote.eq_ignore_ascii_case(want_remote) {
            continue;
        }
        let Ok(st) = u8::from_str_radix(state_hex, 16) else {
            continue;
        };
        if !is_allowed_tcp_client_state(st) {
            continue;
        }
        if let Ok(uid) = uid_str.parse::<u32>() {
            return Some(uid);
        }
    }
    None
}

fn lookup_uid_via_proc_net(
    peer_ip: Ipv4Addr,
    peer_port: u16,
    local_ip: Ipv4Addr,
    local_port: u16,
) -> Option<u32> {
    let want_local4 = format!("{}:{peer_port:04X}", format_proc_ipv4_hex(peer_ip));
    let want_remote4 = format!("{}:{local_port:04X}", format_proc_ipv4_hex(local_ip));
    if let Ok(tcp4) = fs::read_to_string("/proc/net/tcp") {
        if let Some(uid) = parse_proc_net_tcp_uid(&tcp4, &want_local4, &want_remote4) {
            return Some(uid);
        }
    }
    // Dual-stack AF_INET6 clients (Firefox/Electron/JVM/Go) connecting to ::ffff:127.0.53.1
    // appear exclusively in /proc/net/tcp6 when sk_family == PF_INET6!
    let want_local6 = format!("{}:{peer_port:04X}", format_proc_ipv4_mapped_v6_hex(peer_ip));
    let want_remote6 = format!("{}:{local_port:04X}", format_proc_ipv4_mapped_v6_hex(local_ip));
    if let Ok(tcp6) = fs::read_to_string("/proc/net/tcp6") {
        if let Some(uid) = parse_proc_net_tcp_uid(&tcp6, &want_local6, &want_remote6) {
            return Some(uid);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn netlink_sock_diag_abi_struct_sizes_match_linux_uapi() {
        assert_eq!(std::mem::size_of::<NlMsgHdr>(), 16);
        assert_eq!(std::mem::size_of::<InetDiagSockId>(), 48);
        assert_eq!(std::mem::size_of::<InetDiagReqV2>(), 56);
        assert_eq!(std::mem::size_of::<InetDiagMsg>(), 72);
        assert_eq!(std::mem::size_of::<NlDiagQuery>(), 72);
    }

    #[test]
    fn tcp_state_filter_rejects_time_wait_and_listen() {
        for ok in [
            TCP_ESTABLISHED,
            TCP_FIN_WAIT1,
            TCP_FIN_WAIT2,
            TCP_CLOSE_WAIT,
            TCP_LAST_ACK,
            TCP_CLOSING,
        ] {
            assert!(is_allowed_tcp_client_state(ok), "state 0x{ok:02X} should be allowed");
        }
        // TIME_WAIT (0x06) reports uid=0 in kernel inet_timewait_sock -> MUST ALWAYS BE REJECTED!
        for bad in [0x00u8, 0x02, 0x03, 0x06, 0x07, 0x0A, 0x0C] {
            assert!(!is_allowed_tcp_client_state(bad), "state 0x{bad:02X} must be rejected");
        }
    }

    #[test]
    fn proc_net_tcp_ipv4_parses_exact_4tuple_and_blocks_time_wait_uid0() {
        let peer_ip = Ipv4Addr::new(127, 0, 0, 1);
        let local_ip = Ipv4Addr::new(127, 0, 53, 1);
        let peer_hex = format_proc_ipv4_hex(peer_ip);
        let local_hex = format_proc_ipv4_hex(local_ip);
        #[cfg(target_endian = "little")]
        {
            assert_eq!(peer_hex, "0100007F");
            assert_eq!(local_hex, "0135007F");
        }

        let sample = format!(
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n\
               0: {peer_hex}:C001 {local_hex}:9999 06 00000000:00000000 03:00000010 00000000     0        0 0\n\
               1: {peer_hex}:C002 {local_hex}:9999 01 00000000:00000000 00:00000000 00000000  8001        0 12345\n\
               2: {peer_hex}:C003 {local_hex}:9999 04 00000000:00000000 00:00000000 00:00000000 10245        0 12346\n"
        );

        // TIME_WAIT (06) with uid=0 MUST return None!
        assert_eq!(
            parse_proc_net_tcp_uid(&sample, &format!("{peer_hex}:C001"), &format!("{local_hex}:9999")),
            None
        );
        // ESTABLISHED (01) container Lane A UID 8001 -> Some(8001)
        assert_eq!(
            parse_proc_net_tcp_uid(&sample, &format!("{peer_hex}:C002"), &format!("{local_hex}:9999")),
            Some(8001)
        );
        // FIN_WAIT1 (04) third-party app UID 10245 -> returns Some(10245) (rejected by allowlist!)
        assert_eq!(
            parse_proc_net_tcp_uid(&sample, &format!("{peer_hex}:C003"), &format!("{local_hex}:9999")),
            Some(10245)
        );
    }

    #[test]
    fn proc_net_tcp6_parses_ipv4_mapped_dual_stack_client_socket() {
        let peer_ip = Ipv4Addr::new(127, 0, 0, 1);
        let local_ip = Ipv4Addr::new(127, 0, 53, 1);
        let peer6 = format_proc_ipv4_mapped_v6_hex(peer_ip);
        let local6 = format_proc_ipv4_mapped_v6_hex(local_ip);
        #[cfg(target_endian = "little")]
        {
            assert_eq!(peer6, "0000000000000000FFFF00000100007F");
            assert_eq!(local6, "0000000000000000FFFF00000135007F");
        }

        let sample = format!(
            "  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n\
               0: {peer6}:D431 {local6}:A001 01 00000000:00000000 00:00000000 00000000  8001        0 99999\n"
        );
        assert_eq!(
            parse_proc_net_tcp_uid(&sample, &format!("{peer6}:D431"), &format!("{local6}:A001")),
            Some(8001)
        );
    }
}
