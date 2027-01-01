//! Universal Port `:53` DNS steering (UDP & TCP), Pod sibling service resolution,
//! and RFC 4074 empty `NOERROR` `AAAA` suppression when the Android host has no IPv6.
//!
//! All upstream DNS sockets (`127.0.0.1:<app_dns_port>`) are opened strictly on Host-NetNS
//! worker threads spawned BEFORE the container-NetNS thread calls `setns(CLONE_NEWNET)`.

use std::collections::HashSet;
use std::fs::File;
use std::io::{self, Read, Write};
use std::mem::{size_of, MaybeUninit};
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr, SocketAddrV4, SocketAddrV6, TcpStream, UdpSocket};
use std::os::unix::io::{AsFd, AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::dns_fwd::build_servfail;
use crate::sys::lock_or_recover;

use super::sock_util::{set_int_opt, sockaddr_from_std, sockaddr_to_std};

const MAX_INFLIGHT_DNS: usize = 64;
const DNS_QUEUE_CAP: usize = 64;
const DNS_UDP_TIMEOUT: Duration = Duration::from_secs(4);
const DNS_TCP_TIMEOUT: Duration = Duration::from_secs(5);
const DNS_TCP_MAX_QUERIES_PER_CONN: usize = 16;

const QTYPE_A: u16 = 1;
const QTYPE_AAAA: u16 = 28;
const QCLASS_IN: u16 = 1;

const _: () = assert!(std::mem::align_of::<usize>() >= std::mem::align_of::<libc::cmsghdr>());

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct DnsQuestion {
    pub qname: String,
    pub qtype: u16,
    pub qclass: u16,
    pub question_end: usize,
}

/// Parse the single Question section of an incoming DNS wire query.
pub(crate) fn parse_dns_question(query: &[u8]) -> Option<DnsQuestion> {
    if query.len() < 17 || (query[2] & 0x80) != 0 {
        return None;
    }
    if u16::from_be_bytes([query[4], query[5]]) != 1 {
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
        labels.push(std::str::from_utf8(&query[pos..pos + len]).ok()?.to_ascii_lowercase());
        pos += len;
        hops += 1;
    }
    if pos + 4 > query.len() || labels.is_empty() {
        return None;
    }
    Some(DnsQuestion {
        qname: labels.join("."),
        qtype: u16::from_be_bytes([query[pos], query[pos + 1]]),
        qclass: u16::from_be_bytes([query[pos + 2], query[pos + 3]]),
        question_end: pos + 4,
    })
}

/// Build an RFC 4074 compliant empty `NOERROR` (`ANCOUNT=0`, NEVER `NXDOMAIN`) DNS response
/// preserving the original Transaction ID, `RD` bit, and Question section.
pub(crate) fn build_nodata_noerror(query: &[u8], question_end: usize, authoritative: bool) -> Vec<u8> {
    let mut resp = Vec::with_capacity(question_end);
    resp.extend_from_slice(&query[..question_end]);
    resp[2] = (query[2] & 0x01) | if authoritative { 0x84 } else { 0x80 };
    resp[3] = 0x80; // RA=1, RCODE=0 (NOERROR)
    resp[6..12].fill(0); // ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
    resp
}

/// Attempt fast local resolution inside `aegisd`:
/// 1. Pod sibling `service_hosts` (`<name>`, `<name>.local`, `<name>.pod.local`):
///    `A` -> `127.0.0.1` (TTL 5s), any other QTYPE -> authoritative `NOERROR` NODATA.
/// 2. When `!has_ipv6` and `QTYPE == AAAA (28)`: RFC 4074 empty `NOERROR` NODATA (NEVER `NXDOMAIN`).
pub(crate) fn try_resolve_local(
    query: &[u8],
    service_hosts: &HashSet<String>,
    has_ipv6: bool,
) -> Option<Vec<u8>> {
    let q = parse_dns_question(query)?;
    if q.qclass != QCLASS_IN {
        return None;
    }
    let pod_matched = !service_hosts.is_empty()
        && (service_hosts.contains(&q.qname)
            || q.qname.strip_suffix(".local").is_some_and(|s| service_hosts.contains(s))
            || q.qname.strip_suffix(".pod.local").is_some_and(|s| service_hosts.contains(s)));

    if pod_matched {
        if q.qtype == QTYPE_A {
            let mut resp = Vec::with_capacity(q.question_end + 16);
            resp.extend_from_slice(&query[..q.question_end]);
            resp[2] = (query[2] & 0x01) | 0x84; // QR=1, AA=1, preserve RD
            resp[3] = 0x80; // RA=1, RCODE=NOERROR
            resp[6] = 0;
            resp[7] = 1;
            resp[8..12].fill(0);
            resp.extend_from_slice(&[
                0xC0, 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x05, 0x00, 0x04, 127, 0, 0, 1,
            ]);
            return Some(resp);
        }
        return Some(build_nodata_noerror(query, q.question_end, true));
    }
    if !has_ipv6 && q.qtype == QTYPE_AAAA {
        return Some(build_nodata_noerror(query, q.question_end, false));
    }
    None
}

pub(crate) struct DnsUdpReply {
    pub payload: Vec<u8>,
    pub orig_dst: SocketAddr,
    pub guest_src: SocketAddr,
    pub from_loopback_listener: bool,
}

enum DnsJob {
    Udp {
        query: Vec<u8>,
        orig_dst: SocketAddr,
        guest_src: SocketAddr,
        from_loopback_listener: bool,
    },
    Tcp {
        client_fd: OwnedFd,
    },
}

struct InflightGuard(Arc<AtomicUsize>);
impl Drop for InflightGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn try_acquire_dns_slot(inflight: &Arc<AtomicUsize>) -> Option<InflightGuard> {
    let mut cur = inflight.load(Ordering::Acquire);
    loop {
        if cur >= MAX_INFLIGHT_DNS {
            return None;
        }
        match inflight.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(InflightGuard(Arc::clone(inflight))),
            Err(v) => cur = v,
        }
    }
}

fn wake_epoll(wake_wr: &Arc<Mutex<Option<File>>>) {
    if let Some(ref mut f) = *lock_or_recover(wake_wr) {
        let _ = f.write_all(b"D");
    }
}

/// Host-NetNS DNS forwarding dispatcher (must be started BEFORE container-NetNS `setns`).
pub(crate) struct DnsHostPool {
    tx: Mutex<Option<mpsc::SyncSender<DnsJob>>>,
    dispatcher: Mutex<Option<JoinHandle<()>>>,
}

impl DnsHostPool {
    pub(crate) fn start(
        inst_id: u32,
        app_dns_port: Arc<AtomicU16>,
        service_hosts: Arc<Mutex<HashSet<String>>>,
        ipv6_enabled: Arc<AtomicBool>,
        reply_tx: mpsc::Sender<DnsUdpReply>,
        wake_wr: Arc<Mutex<Option<File>>>,
    ) -> Result<Self, String> {
        let (tx, rx) = mpsc::sync_channel::<DnsJob>(DNS_QUEUE_CAP);
        let inflight = Arc::new(AtomicUsize::new(0));

        let handle = thread::Builder::new()
            .name(format!("tproxy-dns-{inst_id}"))
            .spawn(move || {
                while let Ok(job) = rx.recv() {
                    match job {
                        DnsJob::Udp { query, orig_dst, guest_src, from_loopback_listener } => {
                            let port = app_dns_port.load(Ordering::Relaxed);
                            let slot = (port != 0).then(|| try_acquire_dns_slot(&inflight)).flatten();
                            let Some(slot) = slot else {
                                let sf = build_servfail(&query);
                                if !sf.is_empty()
                                    && reply_tx.send(DnsUdpReply { payload: sf, orig_dst, guest_src, from_loopback_listener }).is_ok()
                                {
                                    wake_epoll(&wake_wr);
                                }
                                continue;
                            };
                            let (rtx, wk) = (reply_tx.clone(), Arc::clone(&wake_wr));
                            let _ = thread::Builder::new().name("tproxy-du".into()).spawn(move || {
                                let _guard = slot;
                                let payload = forward_udp_in_host_netns(&query, port)
                                    .unwrap_or_else(|| build_servfail(&query));
                                if !payload.is_empty()
                                    && rtx.send(DnsUdpReply { payload, orig_dst, guest_src, from_loopback_listener }).is_ok()
                                {
                                    wake_epoll(&wk);
                                }
                            });
                        }
                        DnsJob::Tcp { client_fd } => {
                            let Some(slot) = try_acquire_dns_slot(&inflight) else {
                                drop(client_fd);
                                continue;
                            };
                            let (port_ref, hosts_ref, v6_ref) = (
                                Arc::clone(&app_dns_port),
                                Arc::clone(&service_hosts),
                                Arc::clone(&ipv6_enabled),
                            );
                            let _ = thread::Builder::new().name("tproxy-dt".into()).spawn(move || {
                                let _guard = slot;
                                serve_tcp_dns_client(client_fd, &port_ref, &hosts_ref, &v6_ref);
                            });
                        }
                    }
                }
            })
            .map_err(|e| format!("spawn tproxy-dns dispatcher failed: {e}"))?;

        Ok(Self { tx: Mutex::new(Some(tx)), dispatcher: Mutex::new(Some(handle)) })
    }

    pub(crate) fn submit_udp(
        &self,
        query: Vec<u8>,
        orig_dst: SocketAddr,
        guest_src: SocketAddr,
        from_loopback_listener: bool,
    ) -> bool {
        lock_or_recover(&self.tx).as_ref().is_some_and(|tx| {
            tx.try_send(DnsJob::Udp { query, orig_dst, guest_src, from_loopback_listener }).is_ok()
        })
    }

    pub(crate) fn submit_tcp(&self, client_fd: OwnedFd) {
        if let Some(tx) = lock_or_recover(&self.tx).as_ref() {
            let _ = tx.try_send(DnsJob::Tcp { client_fd });
        }
    }

    pub(crate) fn stop(&self) {
        lock_or_recover(&self.tx).take();
        if let Some(h) = lock_or_recover(&self.dispatcher).take() {
            let _ = h.join();
        }
    }
}

impl Drop for DnsHostPool {
    fn drop(&mut self) {
        self.stop();
    }
}

pub(crate) struct DnsUdpMeta {
    pub orig_dst: SocketAddr,
    pub guest_src: SocketAddr,
    pub from_lo: bool,
}

/// Dispatch an intercepted or loopback UDP `:53` query locally or asynchronously via `DnsHostPool`.
pub(crate) fn handle_udp_dns_query(
    query: &[u8],
    meta: DnsUdpMeta,
    lo_udp: Option<&OwnedFd>,
    service_hosts: &Arc<Mutex<HashSet<String>>>,
    ipv6_want: &Arc<AtomicBool>,
    dns_pool: &Arc<DnsHostPool>,
) {
    if query.len() < 12 {
        return;
    }
    let has_ipv6 = ipv6_want.load(Ordering::Relaxed);
    let local_resp = try_resolve_local(query, &lock_or_recover(service_hosts), has_ipv6);
    if let Some(resp) = local_resp {
        deliver_udp_dns_reply(
            DnsUdpReply {
                payload: resp,
                orig_dst: meta.orig_dst,
                guest_src: meta.guest_src,
                from_loopback_listener: meta.from_lo,
            },
            lo_udp,
        );
        return;
    }
    if !dns_pool.submit_udp(query.to_vec(), meta.orig_dst, meta.guest_src, meta.from_lo) {
        let sf = build_servfail(query);
        if !sf.is_empty() {
            deliver_udp_dns_reply(
                DnsUdpReply {
                    payload: sf,
                    orig_dst: meta.orig_dst,
                    guest_src: meta.guest_src,
                    from_loopback_listener: meta.from_lo,
                },
                lo_udp,
            );
        }
    }
}

pub(crate) fn deliver_udp_dns_reply(reply: DnsUdpReply, lo_udp: Option<&OwnedFd>) {
    if reply.from_loopback_listener {
        if let Some(lo_fd) = lo_udp {
            let _ = sendto_nonblocking(lo_fd.as_raw_fd(), &reply.payload, reply.guest_src);
        }
    } else {
        send_transparent_udp_reply(reply.orig_dst, reply.guest_src, &reply.payload);
    }
}

/// Receive a TPROXY-intercepted UDP datagram alongside `IP_ORIGDSTADDR` / `IPV6_ORIGDSTADDR`.
pub(crate) fn recv_udp_with_origdst(
    ufd: RawFd,
    is_v6: bool,
    buf: &mut [u8],
) -> Option<(usize, SocketAddr, SocketAddr)> {
    // SAFETY: `sockaddr_storage` is a C POD struct where all-zeroes is valid.
    let mut peer: libc::sockaddr_storage = unsafe { MaybeUninit::zeroed().assume_init() };
    let mut cmsg_buf = [0usize; 32];
    let mut iov = libc::iovec { iov_base: buf.as_mut_ptr().cast(), iov_len: buf.len() };
    // SAFETY: `libc::msghdr` is a C POD struct where all-zeroes is valid.
    let mut msg: libc::msghdr = unsafe { MaybeUninit::zeroed().assume_init() };
    msg.msg_name = (&mut peer as *mut libc::sockaddr_storage).cast();
    msg.msg_namelen = size_of::<libc::sockaddr_storage>() as _;
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1 as _;
    msg.msg_control = cmsg_buf.as_mut_ptr().cast();
    msg.msg_controllen = size_of::<[usize; 32]>() as _;
    // SAFETY: `ufd` is an open non-blocking UDP socket and `msg` points to live stack buffers.
    let n = unsafe { libc::recvmsg(ufd, &mut msg, libc::MSG_DONTWAIT) };
    if n <= 0 {
        return None;
    }
    let guest_src = sockaddr_to_std(&peer)?;
    let mut orig_dst: Option<SocketAddr> = None;
    // SAFETY: `cmsg_buf` is `[usize; 32]` (aligned >= `cmsghdr`) and kernel bounded `msg_controllen`.
    unsafe {
        let mut cm = libc::CMSG_FIRSTHDR(&msg);
        while !cm.is_null() {
            if !is_v6
                && (*cm).cmsg_level == libc::SOL_IP
                && (*cm).cmsg_type == libc::IP_ORIGDSTADDR
                && (*cm).cmsg_len as usize >= libc::CMSG_LEN(size_of::<libc::sockaddr_in>() as _) as usize
            {
                let sin = std::ptr::read_unaligned(libc::CMSG_DATA(cm).cast::<libc::sockaddr_in>());
                orig_dst = Some(SocketAddr::V4(SocketAddrV4::new(
                    Ipv4Addr::from(sin.sin_addr.s_addr.to_ne_bytes()),
                    u16::from_be(sin.sin_port),
                )));
                break;
            }
            if is_v6
                && (*cm).cmsg_level == libc::SOL_IPV6
                && (*cm).cmsg_type == libc::IPV6_ORIGDSTADDR
                && (*cm).cmsg_len as usize >= libc::CMSG_LEN(size_of::<libc::sockaddr_in6>() as _) as usize
            {
                let sin6 = std::ptr::read_unaligned(libc::CMSG_DATA(cm).cast::<libc::sockaddr_in6>());
                orig_dst = Some(SocketAddr::V6(SocketAddrV6::new(
                    Ipv6Addr::from(sin6.sin6_addr.s6_addr),
                    u16::from_be(sin6.sin6_port),
                    sin6.sin6_flowinfo,
                    sin6.sin6_scope_id,
                )));
                break;
            }
            cm = libc::CMSG_NXTHDR(&msg, cm);
        }
    }
    Some((n as usize, guest_src, orig_dst?))
}

pub(crate) fn recvfrom_nonblocking(fd: RawFd, buf: &mut [u8]) -> Option<(usize, SocketAddr)> {
    // SAFETY: `sockaddr_storage` is a C POD struct where all-zeroes is valid.
    let mut src: libc::sockaddr_storage = unsafe { MaybeUninit::zeroed().assume_init() };
    let mut slen = size_of::<libc::sockaddr_storage>() as libc::socklen_t;
    // SAFETY: `fd` is a valid non-blocking UDP socket and `buf`/`src` are writable.
    let n = unsafe {
        libc::recvfrom(fd, buf.as_mut_ptr().cast(), buf.len(), libc::MSG_DONTWAIT, (&mut src as *mut libc::sockaddr_storage).cast(), &mut slen)
    };
    if n <= 0 { None } else { Some((n as usize, sockaddr_to_std(&src)?)) }
}

pub(crate) fn sendto_nonblocking(fd: RawFd, payload: &[u8], dst: SocketAddr) -> io::Result<usize> {
    let (sa, slen) = sockaddr_from_std(dst);
    // SAFETY: `fd` is valid, `payload` has `payload.len()` readable bytes, `sa` has length `slen`.
    let n = unsafe {
        libc::sendto(fd, payload.as_ptr().cast(), payload.len(), libc::MSG_DONTWAIT | libc::MSG_NOSIGNAL, (&sa as *const libc::sockaddr_storage).cast(), slen)
    };
    if n < 0 { Err(io::Error::last_os_error()) } else { Ok(n as usize) }
}

/// Spoof-bind `spoof_src` via `IP_TRANSPARENT` / `IPV6_TRANSPARENT` in container NetNS so clients
/// querying external resolvers (`8.8.8.8:53`) or QUIC peers accept the reply seamlessly.
pub(crate) fn send_transparent_udp_reply(spoof_src: SocketAddr, guest_dst: SocketAddr, payload: &[u8]) {
    if spoof_src.is_ipv6() != guest_dst.is_ipv6() {
        return;
    }
    let is_v6 = spoof_src.is_ipv6();
    // SAFETY: `socket` takes scalar constants only.
    let raw = unsafe {
        libc::socket(if is_v6 { libc::AF_INET6 } else { libc::AF_INET }, libc::SOCK_DGRAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0)
    };
    if raw < 0 {
        return;
    }
    // SAFETY: `raw >= 0` is newly created and owned by `fd`.
    let fd = unsafe { OwnedFd::from_raw_fd(raw) };
    let _ = set_int_opt(fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_REUSEADDR, 1);
    if is_v6 {
        let _ = set_int_opt(fd.as_raw_fd(), libc::SOL_IPV6, libc::IPV6_V6ONLY, 1);
        let _ = set_int_opt(fd.as_raw_fd(), libc::SOL_IPV6, libc::IPV6_TRANSPARENT, 1);
    } else {
        let _ = set_int_opt(fd.as_raw_fd(), libc::SOL_IP, libc::IP_TRANSPARENT, 1);
    }
    let (sa, slen) = sockaddr_from_std(spoof_src);
    // SAFETY: `fd` is open and `sa` has exact size `slen`.
    if unsafe { libc::bind(fd.as_raw_fd(), (&sa as *const libc::sockaddr_storage).cast(), slen) } == 0 {
        let _ = sendto_nonblocking(fd.as_raw_fd(), payload, guest_dst);
    }
}

fn forward_udp_in_host_netns(query: &[u8], app_port: u16) -> Option<Vec<u8>> {
    let upstream = UdpSocket::bind("127.0.0.1:0").ok()?;
    let _ = upstream.set_read_timeout(Some(DNS_UDP_TIMEOUT));
    let _ = upstream.set_write_timeout(Some(DNS_UDP_TIMEOUT));
    upstream.send_to(query, SocketAddr::from(([127, 0, 0, 1], app_port))).ok()?;
    let mut rbuf = [0u8; 4096];
    let (n, _) = upstream.recv_from(&mut rbuf).ok()?;
    (n >= 12).then(|| rbuf[..n].to_vec())
}

fn clear_nonblocking(fd: &OwnedFd) {
    let raw = fd.as_raw_fd();
    // SAFETY: `fd` is a valid owned socket descriptor.
    let flags = unsafe { libc::fcntl(raw, libc::F_GETFL) };
    if flags >= 0 {
        // SAFETY: `fd` is valid and `flags & !O_NONBLOCK` is a valid flag mask.
        let _ = unsafe { libc::fcntl(raw, libc::F_SETFL, flags & !libc::O_NONBLOCK) };
    }
}

fn serve_tcp_dns_client(
    client_fd: OwnedFd,
    app_dns_port: &Arc<AtomicU16>,
    service_hosts: &Arc<Mutex<HashSet<String>>>,
    ipv6_enabled: &Arc<AtomicBool>,
) {
    let _ = client_fd.as_fd();
    clear_nonblocking(&client_fd);
    let mut client = TcpStream::from(client_fd);
    let _ = client.set_nodelay(true);
    let _ = client.set_read_timeout(Some(DNS_TCP_TIMEOUT));
    let _ = client.set_write_timeout(Some(DNS_TCP_TIMEOUT));

    for _ in 0..DNS_TCP_MAX_QUERIES_PER_CONN {
        let mut len_buf = [0u8; 2];
        if client.read_exact(&mut len_buf).is_err() {
            break;
        }
        let qlen = u16::from_be_bytes(len_buf) as usize;
        if qlen < 12 {
            break;
        }
        let mut query = vec![0u8; qlen];
        if client.read_exact(&mut query).is_err() {
            break;
        }
        let local_resp = try_resolve_local(
            &query,
            &lock_or_recover(service_hosts),
            ipv6_enabled.load(Ordering::Relaxed),
        );
        if let Some(resp) = local_resp {
            if write_tcp_dns_frame(&mut client, &resp).is_err() {
                break;
            }
            continue;
        }
        let port = app_dns_port.load(Ordering::Relaxed);
        let resp = if port == 0 {
            build_servfail(&query)
        } else {
            forward_tcp_in_host_netns(&len_buf, &query, port)
                .unwrap_or_else(|| build_servfail(&query))
        };
        if resp.is_empty() || write_tcp_dns_frame(&mut client, &resp).is_err() {
            break;
        }
    }
}

fn write_tcp_dns_frame(stream: &mut TcpStream, resp: &[u8]) -> io::Result<()> {
    let rlen = u16::try_from(resp.len())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "DNS reply > 65535"))?;
    stream.write_all(&rlen.to_be_bytes())?;
    stream.write_all(resp)
}

fn forward_tcp_in_host_netns(len_buf: &[u8; 2], query: &[u8], app_port: u16) -> Option<Vec<u8>> {
    let mut upstream = TcpStream::connect_timeout(&SocketAddr::from(([127, 0, 0, 1], app_port)), DNS_UDP_TIMEOUT).ok()?;
    let _ = upstream.set_nodelay(true);
    let _ = upstream.set_read_timeout(Some(DNS_TCP_TIMEOUT));
    let _ = upstream.set_write_timeout(Some(DNS_TCP_TIMEOUT));
    upstream.write_all(len_buf).ok()?;
    upstream.write_all(query).ok()?;
    let mut rlen_buf = [0u8; 2];
    upstream.read_exact(&mut rlen_buf).ok()?;
    let rlen = u16::from_be_bytes(rlen_buf) as usize;
    if rlen < 12 {
        return None;
    }
    let mut resp = vec![0u8; rlen];
    upstream.read_exact(&mut resp).ok()?;
    Some(resp)
}
