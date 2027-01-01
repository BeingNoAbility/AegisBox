//! Single-threaded container-NetNS `epoll` transparent TCP & UDP EIM relay engine.
//!
//! Runs permanently inside `setns(netns_fd)` ONCE (zero hot-path `setns` syscalls):
//! - Quotas: `1024` TCP + `256` UDP EIM per container, `4096` global atomic cap across all engines.
//! - TCP: immediate `SO_LINGER {1,0}` RST on loopback/self/SSRF/`SO_ERROR`; async 4-worker App FD
//!   minting; lazy backpressure buffers (`<= 256 KiB`/dir, 0B idle); `SHUT_WR` half-close; `300s`
//!   idle timeout + `TCP_KEEPALIVE (60/15/4)`.
//! - UDP EIM: keyed by `(af, guest_src_port)` with separate `IPV6_V6ONLY=1` v4/v6 App sockets,
//!   per-destination `ssrf.rs` check on `sendto()`, `60s` LRU eviction, instant eviction on
//!   `network_generation` advance; `epoll_wait(-1)` 0% idle CPU when empty.

use aegis_proto::{NET_RELAY_AF_INET, NET_RELAY_AF_INET6, NET_RELAY_STATUS_OK};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs::File;
use std::io;
use std::net::SocketAddr;
use std::os::unix::io::{AsFd, AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use crate::sys::fcntl_set_nonblocking;
use crate::unix_util::drain_pipe;

use super::broker::{BrokerJob, BrokerPool, BrokerResult, MintReply};
use super::dns_steer::{
    deliver_udp_dns_reply, handle_udp_dns_query, recv_udp_with_origdst, recvfrom_nonblocking,
    send_transparent_udp_reply, sendto_nonblocking, DnsHostPool, DnsUdpMeta, DnsUdpReply,
};
use super::netlink;
use super::sock_util::{
    accept_transparent_tcp, configure_tcp_keepalive, reset_tcp_fd, set_ipv6_v6only, socket_so_error,
};
use super::ssrf::{is_loopback_or_self_ip, HostNicCache};

pub(crate) const MAX_TCP_PER_CT: usize = 1024;
pub(crate) const MAX_UDP_EIM_PER_CT: usize = 256;
pub(crate) const MAX_GLOBAL_FLOWS: usize = 4096;
const MAX_DIR_BUF_BYTES: usize = 256 * 1024;
const TCP_IDLE_TIMEOUT: Duration = Duration::from_secs(300);
const TCP_CONNECT_TIMEOUT: Duration = Duration::from_secs(30);
const UDP_IDLE_TIMEOUT: Duration = Duration::from_secs(60);
const UDP_MINT_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_UDP_PENDING_PKTS: usize = 4;

const TOK_WAKE: u64 = 1;
const TOK_TCP4: u64 = 2;
const TOK_UDP4: u64 = 3;
const TOK_TCP6: u64 = 4;
const TOK_UDP6: u64 = 5;
const TOK_DNS_LO_UDP: u64 = 6;
const TOK_DNS_LO_TCP: u64 = 7;
const TAG_MASK: u64 = 0xF000_0000_0000_0000;
const ID_MASK: u64 = 0x0FFF_FFFF_FFFF_FFFF;
const TAG_TCP_GUEST: u64 = 1 << 60;
const TAG_TCP_UPSTREAM: u64 = 2 << 60;
const TAG_UDP_UPSTREAM: u64 = 3 << 60;

static GLOBAL_ACTIVE_FLOWS: AtomicUsize = AtomicUsize::new(0);
struct GlobalFlowGuard;
impl Drop for GlobalFlowGuard {
    fn drop(&mut self) { GLOBAL_ACTIVE_FLOWS.fetch_sub(1, Ordering::AcqRel); }
}

fn try_acquire_global_flow() -> Option<GlobalFlowGuard> {
    let mut cur = GLOBAL_ACTIVE_FLOWS.load(Ordering::Acquire);
    while cur < MAX_GLOBAL_FLOWS {
        match GLOBAL_ACTIVE_FLOWS.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(GlobalFlowGuard),
            Err(v) => cur = v,
        }
    }
    None
}

/// Lazy direction backpressure buffer: 0 bytes allocated when empty (`Option::None`).
struct PendingBuf { data: Vec<u8>, pos: usize }
impl PendingBuf {
    fn new(slice: &[u8]) -> Self { Self { data: slice.to_vec(), pos: 0 } }
    fn remaining(&self) -> &[u8] { &self.data[self.pos..] }
    fn len(&self) -> usize { self.data.len().saturating_sub(self.pos) }
    fn append(&mut self, slice: &[u8]) {
        if self.pos >= 16384 { self.data.drain(..self.pos); self.pos = 0; }
        self.data.extend_from_slice(slice);
    }
    fn consume(&mut self, n: usize) -> bool {
        self.pos = self.pos.saturating_add(n).min(self.data.len());
        self.pos >= self.data.len()
    }
}

enum TcpState { Minting, Connecting { upstream_fd: OwnedFd }, Established { upstream_fd: OwnedFd } }
struct TcpFlow {
    guest_fd: OwnedFd, state: TcpState, guest_events: u32, upstream_events: u32,
    g2u: Option<PendingBuf>, u2g: Option<PendingBuf>,
    guest_eof: bool, upstream_eof: bool, last_active: Instant, _global_guard: GlobalFlowGuard,
}
enum UdpState { Minting { pending: VecDeque<(SocketAddr, Vec<u8>)> }, Ready { upstream_fd: OwnedFd } }
struct UdpEimSession {
    key: (u8, u16), guest_src: SocketAddr, state: UdpState,
    last_active: Instant, _global_guard: GlobalFlowGuard,
}

pub(crate) struct RelayListeners {
    pub tcp4: OwnedFd, pub udp4: OwnedFd,
    pub tcp6: Option<OwnedFd>, pub udp6: Option<OwnedFd>,
    pub dns_lo_udp: Option<OwnedFd>, pub dns_lo_tcp: Option<OwnedFd>,
}

pub(crate) struct RelayRuntime {
    pub inst_id: u32, pub v6_capable: bool, pub active_v6: bool, pub active_net_gen: u64,
    pub ipv6_want: Arc<AtomicBool>, pub net_gen_want: Arc<AtomicU64>, pub stop: Arc<AtomicBool>,
    pub host_nic_cache: Arc<HostNicCache>, pub service_hosts: Arc<Mutex<HashSet<String>>>,
    pub broker: Arc<BrokerPool>, pub broker_rx: mpsc::Receiver<BrokerResult>,
    pub dns_pool: Arc<DnsHostPool>, pub dns_reply_rx: mpsc::Receiver<DnsUdpReply>,
    pub wake_rd: File,
}

fn epoll_ctl_op(ep: RawFd, op: libc::c_int, fd: RawFd, events: u32, token: u64) -> io::Result<()> {
    let mut ev = libc::epoll_event { events, u64: token };
    // SAFETY: `ep` is a valid epoll FD and `&mut ev` is an initialized `epoll_event`.
    if unsafe { libc::epoll_ctl(ep, op, fd, &mut ev) } == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
}

fn epoll_del(ep: RawFd, fd: RawFd) {
    // SAFETY: `ep` is a valid epoll FD; `EPOLL_CTL_DEL` ignores event ptr on Linux 2.6.9+.
    let _ = unsafe { libc::epoll_ctl(ep, libc::EPOLL_CTL_DEL, fd, std::ptr::null_mut()) };
}

fn write_nonblocking(fd: RawFd, data: &[u8]) -> io::Result<usize> {
    loop {
        // SAFETY: `fd` is a valid non-blocking socket and `data` has `data.len()` readable bytes.
        let n = unsafe { libc::send(fd, data.as_ptr().cast(), data.len(), libc::MSG_NOSIGNAL | libc::MSG_DONTWAIT) };
        if n >= 0 { return Ok(n as usize); }
        let err = io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::EINTR) { return Err(err); }
    }
}

fn pump_dir(
    src_fd: RawFd,
    dst_fd: RawFd,
    buf: &mut Option<PendingBuf>,
    src_eof: &mut bool,
    last_active: &mut Instant,
    scratch: &mut [u8],
) -> bool {
    for _ in 0..16 {
        let cur = buf.as_ref().map_or(0, PendingBuf::len);
        if *src_eof || cur >= MAX_DIR_BUF_BYTES { break; }
        let max_r = scratch.len().min(MAX_DIR_BUF_BYTES - cur);
        // SAFETY: `src_fd` is owned by the active `TcpFlow` and `scratch[..max_r]` is writable.
        let n = unsafe { libc::read(src_fd, scratch.as_mut_ptr().cast(), max_r) };
        if n == 0 {
            *src_eof = true;
            *last_active = Instant::now();
            if buf.is_none() {
                // SAFETY: `dst_fd` is owned by the active `TcpFlow`.
                let _ = unsafe { libc::shutdown(dst_fd, libc::SHUT_WR) };
            }
            break;
        }
        if n < 0 {
            let raw = io::Error::last_os_error().raw_os_error();
            if raw == Some(libc::EAGAIN) || raw == Some(libc::EWOULDBLOCK) { break; }
            if raw == Some(libc::EINTR) { continue; }
            return false;
        }
        *last_active = Instant::now();
        let chunk = &scratch[..n as usize];
        if buf.is_none() {
            match write_nonblocking(dst_fd, chunk) {
                Ok(w) if w == chunk.len() => continue,
                Ok(w) => { *buf = Some(PendingBuf::new(&chunk[w..])); break; }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => { *buf = Some(PendingBuf::new(chunk)); break; }
                Err(_) => return false,
            }
        } else if let Some(ref mut pb) = buf {
            pb.append(chunk);
        }
    }
    true
}

fn flush_dir(dst_fd: RawFd, buf: &mut Option<PendingBuf>, src_eof: bool, last_active: &mut Instant) -> bool {
    let mut drained = false;
    if let Some(ref mut pb) = buf {
        match write_nonblocking(dst_fd, pb.remaining()) {
            Ok(w) => { *last_active = Instant::now(); drained = pb.consume(w); }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
            Err(_) => return false,
        }
    }
    if drained {
        *buf = None;
        if src_eof {
            // SAFETY: `dst_fd` is owned by the active `TcpFlow`.
            let _ = unsafe { libc::shutdown(dst_fd, libc::SHUT_WR) };
        }
    }
    true
}

struct EngineState {
    ep_fd: OwnedFd,
    listeners: RelayListeners,
    rt: RelayRuntime,
    next_id: u64,
    last_broker_net_gen: u32,
    last_sweep: Instant,
    tcp_flows: HashMap<u64, TcpFlow>,
    udp_sessions: HashMap<u64, UdpEimSession>,
    udp_by_key: HashMap<(u8, u16), u64>,
}

/// Main single-threaded container-NetNS `epoll` loop.
pub(crate) fn run_epoll_loop(listeners: RelayListeners, rt: RelayRuntime) {
    // SAFETY: `epoll_create1(EPOLL_CLOEXEC)` takes scalar flag only.
    let raw_ep = unsafe { libc::epoll_create1(libc::EPOLL_CLOEXEC) };
    if raw_ep < 0 {
        eprintln!("[aegisd] tproxy epoll_create1 failed: {}", io::Error::last_os_error());
        return;
    }
    // SAFETY: `raw_ep >= 0` is a newly created exclusively owned epoll FD.
    let ep_fd = unsafe { OwnedFd::from_raw_fd(raw_ep) };
    let (ep, in_ev) = (ep_fd.as_raw_fd(), libc::EPOLLIN as u32);
    for (fd_opt, tok) in [
        (Some(rt.wake_rd.as_raw_fd()), TOK_WAKE),
        (Some(listeners.tcp4.as_raw_fd()), TOK_TCP4),
        (Some(listeners.udp4.as_raw_fd()), TOK_UDP4),
        (listeners.tcp6.as_ref().map(AsRawFd::as_raw_fd), TOK_TCP6),
        (listeners.udp6.as_ref().map(AsRawFd::as_raw_fd), TOK_UDP6),
        (listeners.dns_lo_udp.as_ref().map(AsRawFd::as_raw_fd), TOK_DNS_LO_UDP),
        (listeners.dns_lo_tcp.as_ref().map(AsRawFd::as_raw_fd), TOK_DNS_LO_TCP),
    ] {
        if let Some(fd) = fd_opt {
            let _ = epoll_ctl_op(ep, libc::EPOLL_CTL_ADD, fd, in_ev, tok);
        }
    }

    let mut st = EngineState {
        ep_fd, listeners, rt, next_id: 1, last_broker_net_gen: 0, last_sweep: Instant::now(),
        tcp_flows: HashMap::new(), udp_sessions: HashMap::new(), udp_by_key: HashMap::new(),
    };
    let mut events = [libc::epoll_event { events: 0, u64: 0 }; 64];
    let mut scratch = [0u8; 32768];

    while !st.rt.stop.load(Ordering::Relaxed) {
        let timeout_ms: libc::c_int = if st.tcp_flows.is_empty() && st.udp_sessions.is_empty() { -1 } else { 5000 };
        // SAFETY: `ep_fd` is valid and `events` is a live writable slice of 64 `epoll_event`s.
        let n = unsafe { libc::epoll_wait(st.ep_fd.as_raw_fd(), events.as_mut_ptr(), events.len() as _, timeout_ms) };
        if st.rt.stop.load(Ordering::Relaxed) { break; }
        if n < 0 {
            if io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) { continue; }
            break;
        }
        for ev in events.iter().take(n as usize) {
            let (tok, mask) = (ev.u64, ev.events);
            match tok {
                TOK_WAKE => st.handle_wake(),
                TOK_TCP4 => st.accept_tproxy_tcp(false),
                TOK_TCP6 => st.accept_tproxy_tcp(true),
                TOK_UDP4 => st.recv_tproxy_udp(false, &mut scratch),
                TOK_UDP6 => st.recv_tproxy_udp(true, &mut scratch),
                TOK_DNS_LO_UDP => st.recv_loopback_dns_udp(&mut scratch),
                TOK_DNS_LO_TCP => st.accept_loopback_dns_tcp(),
                _ => match tok & TAG_MASK {
                    TAG_TCP_GUEST => st.handle_tcp_io(tok & ID_MASK, true, mask, &mut scratch),
                    TAG_TCP_UPSTREAM => st.handle_tcp_io(tok & ID_MASK, false, mask, &mut scratch),
                    TAG_UDP_UPSTREAM => st.handle_udp_upstream_event(tok & ID_MASK, mask, &mut scratch),
                    _ => {}
                },
            }
            if st.rt.stop.load(Ordering::Relaxed) { break; }
        }
        if st.last_sweep.elapsed() >= Duration::from_secs(5) { st.sweep_idle(); st.last_sweep = Instant::now(); }
    }
    st.close_all_flows();
}

impl EngineState {
    fn alloc_id(&mut self) -> u64 {
        let id = self.next_id;
        self.next_id = (self.next_id.wrapping_add(1) & ID_MASK).max(1);
        id
    }

    fn handle_wake(&mut self) {
        drain_pipe(self.rt.wake_rd.as_raw_fd());
        if self.rt.stop.load(Ordering::Relaxed) { return; }
        let want_v6 = self.rt.ipv6_want.load(Ordering::Acquire);
        if self.rt.v6_capable && want_v6 != self.rt.active_v6 && netlink::set_ipv6_anyip_route(want_v6).is_ok() {
            self.rt.active_v6 = want_v6;
        }
        let want_gen = self.rt.net_gen_want.load(Ordering::Acquire);
        if want_gen != self.rt.active_net_gen {
            self.rt.active_net_gen = want_gen;
            self.evict_udp_sessions_except(None);
            let _ = self.rt.broker.submit(BrokerJob::RefreshNics { force: true });
        }
        while let Ok(res) = self.rt.broker_rx.try_recv() {
            match res {
                BrokerResult::TcpMinted { flow_id, res } => self.on_tcp_minted(flow_id, res),
                BrokerResult::UdpMinted { session_id, res } => self.on_udp_minted(session_id, res),
            }
        }
        while let Ok(reply) = self.rt.dns_reply_rx.try_recv() {
            deliver_udp_dns_reply(reply, self.listeners.dns_lo_udp.as_ref());
        }
    }

    fn note_broker_net_gen(&mut self, net_gen: u32, keep_sid: Option<u64>) {
        if net_gen == 0 { return; }
        if self.last_broker_net_gen != 0 && net_gen != self.last_broker_net_gen { self.evict_udp_sessions_except(keep_sid); }
        self.last_broker_net_gen = net_gen;
    }

    fn accept_tproxy_tcp(&mut self, is_v6: bool) {
        let lfd = if is_v6 {
            let Some(ref f) = self.listeners.tcp6 else { return };
            f.as_raw_fd()
        } else {
            self.listeners.tcp4.as_raw_fd()
        };
        for _ in 0..128 {
            let Some((cfd, orig_dst)) = accept_transparent_tcp(lfd) else { break };
            if orig_dst.port() == 0 || is_loopback_or_self_ip(orig_dst.ip()) {
                reset_tcp_fd(cfd.as_raw_fd());
                continue;
            }
            if orig_dst.port() == 53 { self.rt.dns_pool.submit_tcp(cfd); continue; }
            let ok = !self.rt.host_nic_cache.is_disallowed_ip(orig_dst.ip()) && self.tcp_flows.len() < MAX_TCP_PER_CT;
            let Some(global_guard) = ok.then(try_acquire_global_flow).flatten() else {
                reset_tcp_fd(cfd.as_raw_fd());
                continue;
            };
            configure_tcp_keepalive(cfd.as_raw_fd());
            let flow_id = self.alloc_id();
            let guest_events = (libc::EPOLLERR | libc::EPOLLHUP) as u32;
            let added = epoll_ctl_op(self.ep_fd.as_raw_fd(), libc::EPOLL_CTL_ADD, cfd.as_raw_fd(), guest_events, flow_id | TAG_TCP_GUEST).is_ok();
            if !added || !self.rt.broker.submit(BrokerJob::MintTcp { flow_id, inst_id: self.rt.inst_id, orig_dst }) {
                epoll_del(self.ep_fd.as_raw_fd(), cfd.as_raw_fd());
                reset_tcp_fd(cfd.as_raw_fd());
                continue;
            }
            self.tcp_flows.insert(flow_id, TcpFlow {
                guest_fd: cfd, state: TcpState::Minting, guest_events, upstream_events: 0,
                g2u: None, u2g: None, guest_eof: false, upstream_eof: false,
                last_active: Instant::now(), _global_guard: global_guard,
            });
        }
    }

    fn on_tcp_minted(&mut self, flow_id: u64, res: Result<MintReply, String>) {
        if !self.tcp_flows.contains_key(&flow_id) { return; }
        let Ok(reply) = res else { self.remove_tcp_flow(flow_id, true); return; };
        self.note_broker_net_gen(reply.net_gen, None);
        let Some(up_fd) = (reply.status == NET_RELAY_STATUS_OK).then_some(reply.fd).flatten() else {
            self.remove_tcp_flow(flow_id, true);
            return;
        };
        let _ = fcntl_set_nonblocking(up_fd.as_fd());
        configure_tcp_keepalive(up_fd.as_raw_fd());
        let up_events = (libc::EPOLLOUT | libc::EPOLLERR | libc::EPOLLHUP) as u32;
        if epoll_ctl_op(self.ep_fd.as_raw_fd(), libc::EPOLL_CTL_ADD, up_fd.as_raw_fd(), up_events, flow_id | TAG_TCP_UPSTREAM).is_err() {
            self.remove_tcp_flow(flow_id, true);
            return;
        }
        if let Some(flow) = self.tcp_flows.get_mut(&flow_id) {
            flow.upstream_events = up_events;
            flow.state = TcpState::Connecting { upstream_fd: up_fd };
            flow.last_active = Instant::now();
        }
    }

    fn handle_tcp_io(&mut self, flow_id: u64, is_guest: bool, mask: u32, scratch: &mut [u8]) {
        if !is_guest {
            if let Some(TcpFlow { state: TcpState::Connecting { upstream_fd }, .. }) = self.tcp_flows.get(&flow_id) {
                if socket_so_error(upstream_fd.as_raw_fd()) != 0 { self.remove_tcp_flow(flow_id, true); return; }
                if let Some(flow) = self.tcp_flows.get_mut(&flow_id) {
                    if let TcpState::Connecting { upstream_fd } = std::mem::replace(&mut flow.state, TcpState::Minting) {
                        flow.state = TcpState::Established { upstream_fd };
                        flow.last_active = Instant::now();
                    }
                }
                self.refresh_tcp_epoll(flow_id);
                return;
            }
        }
        let Some(flow) = self.tcp_flows.get_mut(&flow_id) else { return };
        let TcpState::Established { ref upstream_fd } = flow.state else {
            if is_guest && (mask & (libc::EPOLLERR | libc::EPOLLHUP) as u32) != 0 {
                self.remove_tcp_flow(flow_id, false);
            }
            return;
        };
        if (mask & libc::EPOLLERR as u32) != 0 { self.remove_tcp_flow(flow_id, !is_guest); return; }
        let (gfd, ufd) = (flow.guest_fd.as_raw_fd(), upstream_fd.as_raw_fd());
        let (src, dst, out_b, in_b, eof_out, eof_in) = if is_guest {
            (gfd, ufd, &mut flow.u2g, &mut flow.g2u, flow.upstream_eof, &mut flow.guest_eof)
        } else {
            (ufd, gfd, &mut flow.g2u, &mut flow.u2g, flow.guest_eof, &mut flow.upstream_eof)
        };
        let mut ok = true;
        if (mask & libc::EPOLLOUT as u32) != 0 { ok = flush_dir(src, out_b, eof_out, &mut flow.last_active); }
        if ok && (mask & (libc::EPOLLIN | libc::EPOLLRDHUP | libc::EPOLLHUP) as u32) != 0 {
            if *eof_in && (mask & libc::EPOLLHUP as u32) != 0 {
                ok = false;
            } else {
                ok = pump_dir(src, dst, in_b, eof_in, &mut flow.last_active, scratch);
            }
        }
        if !ok { self.remove_tcp_flow(flow_id, true); } else { self.refresh_tcp_epoll(flow_id); }
    }

    fn refresh_tcp_epoll(&mut self, flow_id: u64) {
        let done = match self.tcp_flows.get(&flow_id) {
            Some(f) => f.guest_eof && f.g2u.is_none() && f.upstream_eof && f.u2g.is_none(),
            None => return,
        };
        if done { self.remove_tcp_flow(flow_id, false); return; }
        let ep = self.ep_fd.as_raw_fd();
        let Some(flow) = self.tcp_flows.get_mut(&flow_id) else { return };
        let TcpState::Established { ref upstream_fd } = flow.state else { return };
        let (g2u_len, u2g_len) = (flow.g2u.as_ref().map_or(0, PendingBuf::len), flow.u2g.as_ref().map_or(0, PendingBuf::len));
        let base = (libc::EPOLLERR | libc::EPOLLHUP) as u32;
        let rd_ev = (libc::EPOLLIN | libc::EPOLLRDHUP) as u32;
        let want_g = if flow.guest_eof && flow.upstream_eof && u2g_len == 0 {
            0
        } else {
            base
                | if !flow.guest_eof && g2u_len < MAX_DIR_BUF_BYTES { rd_ev } else { 0 }
                | if u2g_len > 0 { libc::EPOLLOUT as u32 } else { 0 }
        };
        let want_u = if flow.guest_eof && flow.upstream_eof && g2u_len == 0 {
            0
        } else {
            base
                | if !flow.upstream_eof && u2g_len < MAX_DIR_BUF_BYTES { rd_ev } else { 0 }
                | if g2u_len > 0 { libc::EPOLLOUT as u32 } else { 0 }
        };
        if want_g != flow.guest_events {
            if want_g == 0 {
                epoll_del(ep, flow.guest_fd.as_raw_fd());
            } else {
                let op = if flow.guest_events == 0 { libc::EPOLL_CTL_ADD } else { libc::EPOLL_CTL_MOD };
                let _ = epoll_ctl_op(ep, op, flow.guest_fd.as_raw_fd(), want_g, flow_id | TAG_TCP_GUEST);
            }
            flow.guest_events = want_g;
        }
        if want_u != flow.upstream_events {
            if want_u == 0 {
                epoll_del(ep, upstream_fd.as_raw_fd());
            } else {
                let op = if flow.upstream_events == 0 { libc::EPOLL_CTL_ADD } else { libc::EPOLL_CTL_MOD };
                let _ = epoll_ctl_op(ep, op, upstream_fd.as_raw_fd(), want_u, flow_id | TAG_TCP_UPSTREAM);
            }
            flow.upstream_events = want_u;
        }
    }

    fn remove_tcp_flow(&mut self, flow_id: u64, rst_guest: bool) {
        if let Some(flow) = self.tcp_flows.remove(&flow_id) {
            let ep = self.ep_fd.as_raw_fd();
            if flow.guest_events != 0 { epoll_del(ep, flow.guest_fd.as_raw_fd()); }
            if flow.upstream_events != 0 {
                if let TcpState::Connecting { ref upstream_fd } | TcpState::Established { ref upstream_fd } = flow.state {
                    epoll_del(ep, upstream_fd.as_raw_fd());
                }
            }
            if rst_guest { reset_tcp_fd(flow.guest_fd.as_raw_fd()); }
        }
    }

    fn recv_tproxy_udp(&mut self, is_v6: bool, scratch: &mut [u8]) {
        let ufd = if is_v6 {
            let Some(ref f) = self.listeners.udp6 else { return };
            f.as_raw_fd()
        } else {
            self.listeners.udp4.as_raw_fd()
        };
        let af = if is_v6 { NET_RELAY_AF_INET6 } else { NET_RELAY_AF_INET };
        for _ in 0..128 {
            let Some((n, guest_src, orig_dst)) = recv_udp_with_origdst(ufd, is_v6, scratch) else { break };
            let payload = &scratch[..n];
            if orig_dst.port() == 53 {
                handle_udp_dns_query(
                    payload, DnsUdpMeta { orig_dst, guest_src, from_lo: false },
                    self.listeners.dns_lo_udp.as_ref(), &self.rt.service_hosts,
                    &self.rt.ipv6_want, &self.rt.dns_pool,
                );
                continue;
            }
            if orig_dst.port() == 0 || self.rt.host_nic_cache.is_disallowed_ip(orig_dst.ip()) { continue; }

            let (key, now) = ((af, guest_src.port()), Instant::now());
            if let Some(&sid) = self.udp_by_key.get(&key) {
                if let Some(sess) = self.udp_sessions.get_mut(&sid) {
                    sess.guest_src = guest_src;
                    sess.last_active = now;
                    match sess.state {
                        UdpState::Ready { ref upstream_fd } => { let _ = sendto_nonblocking(upstream_fd.as_raw_fd(), payload, orig_dst); }
                        UdpState::Minting { ref mut pending } if pending.len() < MAX_UDP_PENDING_PKTS => pending.push_back((orig_dst, payload.to_vec())),
                        UdpState::Minting { .. } => {}
                    }
                    continue;
                }
            }
            if self.udp_sessions.len() >= MAX_UDP_EIM_PER_CT { self.evict_oldest_udp_session(); }
            let Some(global_guard) = try_acquire_global_flow() else { self.evict_oldest_udp_session(); continue; };
            let sid = self.alloc_id();
            if !self.rt.broker.submit(BrokerJob::MintUdpEim { session_id: sid, inst_id: self.rt.inst_id, af }) { continue; }
            let mut pending = VecDeque::with_capacity(MAX_UDP_PENDING_PKTS);
            pending.push_back((orig_dst, payload.to_vec()));
            self.udp_by_key.insert(key, sid);
            self.udp_sessions.insert(sid, UdpEimSession {
                key, guest_src, state: UdpState::Minting { pending }, last_active: now, _global_guard: global_guard,
            });
        }
    }

    fn on_udp_minted(&mut self, sid: u64, res: Result<MintReply, String>) {
        if !self.udp_sessions.contains_key(&sid) { return; }
        let Ok(reply) = res else { self.remove_udp_session(sid); return; };
        self.note_broker_net_gen(reply.net_gen, Some(sid));
        let Some(up_fd) = (reply.status == NET_RELAY_STATUS_OK).then_some(reply.fd).flatten() else {
            self.remove_udp_session(sid);
            return;
        };
        let is_v6 = self.udp_sessions.get(&sid).is_some_and(|s| s.key.0 == NET_RELAY_AF_INET6);
        let _ = fcntl_set_nonblocking(up_fd.as_fd());
        if is_v6 { set_ipv6_v6only(up_fd.as_raw_fd()); }
        if epoll_ctl_op(self.ep_fd.as_raw_fd(), libc::EPOLL_CTL_ADD, up_fd.as_raw_fd(), (libc::EPOLLIN | libc::EPOLLERR) as u32, sid | TAG_UDP_UPSTREAM).is_err() {
            self.remove_udp_session(sid);
            return;
        }
        if let Some(sess) = self.udp_sessions.get_mut(&sid) {
            let prev = std::mem::replace(&mut sess.state, UdpState::Ready { upstream_fd: up_fd });
            if let (UdpState::Minting { pending }, UdpState::Ready { ref upstream_fd }) = (prev, &sess.state) {
                for (dst, pkt) in pending {
                    if !self.rt.host_nic_cache.is_disallowed_ip(dst.ip()) {
                        let _ = sendto_nonblocking(upstream_fd.as_raw_fd(), &pkt, dst);
                    }
                }
            }
            sess.last_active = Instant::now();
        }
    }

    fn handle_udp_upstream_event(&mut self, sid: u64, mask: u32, scratch: &mut [u8]) {
        if (mask & libc::EPOLLERR as u32) != 0 { self.remove_udp_session(sid); return; }
        let (ufd, guest_src) = match self.udp_sessions.get(&sid) {
            Some(UdpEimSession { guest_src, state: UdpState::Ready { upstream_fd }, .. }) => (upstream_fd.as_raw_fd(), *guest_src),
            _ => return,
        };
        for _ in 0..64 {
            let Some((n, remote_src)) = recvfrom_nonblocking(ufd, scratch) else { break };
            if let Some(sess) = self.udp_sessions.get_mut(&sid) { sess.last_active = Instant::now(); }
            send_transparent_udp_reply(remote_src, guest_src, &scratch[..n]);
        }
    }

    fn recv_loopback_dns_udp(&self, scratch: &mut [u8]) {
        let Some(ref lo_fd) = self.listeners.dns_lo_udp else { return };
        let orig_dst = SocketAddr::from(([127, 0, 53, 1], 53));
        for _ in 0..64 {
            let Some((n, guest_src)) = recvfrom_nonblocking(lo_fd.as_raw_fd(), scratch) else { break };
            handle_udp_dns_query(
                &scratch[..n], DnsUdpMeta { orig_dst, guest_src, from_lo: true },
                Some(lo_fd), &self.rt.service_hosts, &self.rt.ipv6_want, &self.rt.dns_pool,
            );
        }
    }

    fn accept_loopback_dns_tcp(&self) {
        let Some(ref lo_fd) = self.listeners.dns_lo_tcp else { return };
        for _ in 0..32 {
            let Some((cfd, _)) = accept_transparent_tcp(lo_fd.as_raw_fd()) else { break };
            self.rt.dns_pool.submit_tcp(cfd);
        }
    }

    fn remove_udp_session(&mut self, sid: u64) {
        if let Some(sess) = self.udp_sessions.remove(&sid) {
            if self.udp_by_key.get(&sess.key) == Some(&sid) { self.udp_by_key.remove(&sess.key); }
            if let UdpState::Ready { ref upstream_fd } = sess.state { epoll_del(self.ep_fd.as_raw_fd(), upstream_fd.as_raw_fd()); }
        }
    }

    fn evict_oldest_udp_session(&mut self) {
        if let Some((&id, _)) = self.udp_sessions.iter().min_by_key(|(_, s)| s.last_active) { self.remove_udp_session(id); }
    }

    fn evict_udp_sessions_except(&mut self, keep_sid: Option<u64>) {
        let ids: Vec<u64> = self.udp_sessions.keys().copied().filter(|&id| Some(id) != keep_sid).collect();
        for sid in ids { self.remove_udp_session(sid); }
    }

    fn sweep_idle(&mut self) {
        let now = Instant::now();
        let dead_tcp: Vec<u64> = self.tcp_flows.iter().filter_map(|(&id, f)| {
            let lim = if matches!(f.state, TcpState::Established { .. }) { TCP_IDLE_TIMEOUT } else { TCP_CONNECT_TIMEOUT };
            (now.saturating_duration_since(f.last_active) >= lim).then_some(id)
        }).collect();
        for id in dead_tcp { self.remove_tcp_flow(id, false); }
        let dead_udp: Vec<u64> = self.udp_sessions.iter().filter_map(|(&id, s)| {
            let lim = if matches!(s.state, UdpState::Ready { .. }) { UDP_IDLE_TIMEOUT } else { UDP_MINT_TIMEOUT };
            (now.saturating_duration_since(s.last_active) >= lim).then_some(id)
        }).collect();
        for id in dead_udp { self.remove_udp_session(id); }
        if !self.udp_sessions.is_empty() { let _ = self.rt.broker.submit(BrokerJob::RefreshNics { force: false }); }
    }

    fn close_all_flows(&mut self) {
        let tcp_ids: Vec<u64> = self.tcp_flows.keys().copied().collect();
        for id in tcp_ids { self.remove_tcp_flow(id, false); }
        self.evict_udp_sessions_except(None);
    }
}
