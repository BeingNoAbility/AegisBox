//! AegisBox Unified Transparent Networking Engine (`C1′ + C4`).
//!
//! Combines isolated `CLONE_NEWNET` + AnyIP-`lo` (`10.88.0.2/32`, live `fd88:ae61::2/128`) +
//! single-table `mangle PREROUTING TPROXY` (rev=1) + persistent 4-connection App FD broker
//! (`SCM_RIGHTS`) + universal `:53` DNS steering (RFC 4074 AAAA suppression & Pod service DNS) +
//! single-threaded container-NetNS `epoll` TCP/UDP-EIM relay + WSL2-style localhost port mirror.

mod broker;
mod dns_steer;
mod ipt_mangle;
mod mirror;
mod netlink;
mod relay;
mod ssrf;
#[cfg(test)]
mod tests;

pub use ssrf::HostNicCache;

use aegis_proto::MirroredPortEntry;
use std::collections::HashSet;
use std::fs::File;
use std::io::Write;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, SocketAddrV4, SocketAddrV6};
use std::os::unix::io::{AsFd, AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};

use crate::sys::{lock_or_recover, setns};
use crate::unix_util::{zeroize_string, WakePipe};

use self::broker::{BrokerJob, BrokerPool};
use self::dns_steer::{recv_udp_with_origdst, sendto_nonblocking, DnsHostPool};
use self::mirror::PortMirror;
use self::relay::{run_epoll_loop, RelayListeners, RelayRuntime};

pub const TUN_GUEST_IPV4: [u8; 4] = [10, 88, 0, 2];
pub const TUN_GUEST_IPV6: [u8; 16] = [0xfd, 0x88, 0xae, 0x61, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2];

#[derive(Clone)]
pub struct NetRelayConfig {
    pub sock_path: String,
    pub token: String,
    pub expected_app_uid: u32,
}

impl Drop for NetRelayConfig {
    fn drop(&mut self) {
        zeroize_string(&mut self.token);
    }
}

#[derive(Clone, Debug, Default)]
pub struct HostNetworkState {
    pub has_ipv6: bool,
    pub network_generation: u64,
    pub system_http_proxy: Option<String>,
}

pub struct TproxyNetnsConfig {
    pub inst_id: u32,
    pub allow_ipv6: bool,
    pub enable_mirror: bool,
    pub leader_pid: i32,
    pub app_dns_port: Arc<AtomicU16>,
    pub host_net_state: Arc<Mutex<HostNetworkState>>,
    pub host_nic_cache: Arc<HostNicCache>,
    pub relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    pub service_hosts: Arc<Mutex<HashSet<String>>>,
}

pub struct TproxyEngine {
    allow_ipv6: bool,
    stop: Arc<AtomicBool>,
    frozen: Arc<AtomicBool>,
    ipv6_want: Arc<AtomicBool>,
    net_gen_want: Arc<AtomicU64>,
    wake_wr: Arc<Mutex<Option<File>>>,
    broker: Arc<BrokerPool>,
    dns_pool: Arc<DnsHostPool>,
    mirror: Mutex<Option<PortMirror>>,
    epoll_thread: Mutex<Option<JoinHandle<()>>>,
}

impl TproxyEngine {
    /// Synchronously configures AnyIP-lo + single-table mangle PREROUTING TPROXY inside `netns_fd`
    /// and starts the container-NetNS epoll relay + optional WSL2 localhost port mirror.
    /// `excluded_mirror_ports` contains ports explicitly published (e.g. Dropbear SSH) to skip in mirror.
    pub fn start(
        cfg: TproxyNetnsConfig,
        netns_fd: OwnedFd,
        excluded_mirror_ports: Arc<Mutex<HashSet<u16>>>,
    ) -> Result<Self, String> {
        cfg.host_nic_cache.refresh_in_host_netns();
        let mirror_netns_fd = if cfg.enable_mirror && cfg.leader_pid > 1 {
            Some(dup_cloexec(&netns_fd)?)
        } else {
            None
        };

        let (initial_has_ipv6, initial_net_gen) = {
            let guard = lock_or_recover(&cfg.host_net_state);
            (guard.has_ipv6, guard.network_generation)
        };
        let initial_v6_active = cfg.allow_ipv6 && initial_has_ipv6;
        let stop = Arc::new(AtomicBool::new(false));
        let frozen = Arc::new(AtomicBool::new(false));
        let ipv6_want = Arc::new(AtomicBool::new(initial_v6_active));
        let net_gen_want = Arc::new(AtomicU64::new(initial_net_gen));
        let (wake_rd, wake_wr_file) = WakePipe::new()?.into_parts();
        let wake_wr = Arc::new(Mutex::new(Some(wake_wr_file)));

        // Start Host-NetNS BrokerPool and Host-NetNS DnsHostPool BEFORE entering container NetNS.
        let (broker_tx, broker_rx) = mpsc::channel();
        let broker = Arc::new(BrokerPool::start(
            cfg.inst_id, Arc::clone(&cfg.relay_cfg), Arc::clone(&cfg.host_nic_cache),
            broker_tx, Arc::clone(&wake_wr),
        )?);
        let (dns_reply_tx, dns_reply_rx) = mpsc::channel();
        let dns_pool = Arc::new(DnsHostPool::start(
            cfg.inst_id, Arc::clone(&cfg.app_dns_port), Arc::clone(&cfg.service_hosts),
            Arc::clone(&ipv6_want), dns_reply_tx, Arc::clone(&wake_wr),
        )?);

        let (setup_tx, setup_rx) = mpsc::sync_channel::<Result<HashSet<u16>, String>>(1);
        let (ep_inst, ep_allow_v6) = (cfg.inst_id, cfg.allow_ipv6);
        let (ep_stop, ep_v6_want, ep_gen_want) = (Arc::clone(&stop), Arc::clone(&ipv6_want), Arc::clone(&net_gen_want));
        let (ep_nics, ep_hosts, ep_broker, ep_dns) = (
            Arc::clone(&cfg.host_nic_cache), Arc::clone(&cfg.service_hosts),
            Arc::clone(&broker), Arc::clone(&dns_pool),
        );

        let epoll_thread = thread::Builder::new()
            .name(format!("tproxy-ep-{ep_inst}"))
            .spawn(move || {
                let (listeners, internal_ports, v6_capable, active_v6) =
                    match setup_netns_and_listeners(netns_fd, ep_allow_v6, initial_v6_active) {
                        Ok(v) => v,
                        Err(e) => { let _ = setup_tx.send(Err(e)); return; }
                    };
                if setup_tx.send(Ok(internal_ports)).is_err() { return; }
                run_epoll_loop(listeners, RelayRuntime {
                    inst_id: ep_inst, v6_capable, active_v6, active_net_gen: initial_net_gen,
                    ipv6_want: ep_v6_want, net_gen_want: ep_gen_want, stop: ep_stop,
                    host_nic_cache: ep_nics, service_hosts: ep_hosts, broker: ep_broker,
                    broker_rx, dns_pool: ep_dns, dns_reply_rx, wake_rd,
                });
            })
            .map_err(|e| format!("spawn tproxy-ep thread failed: {e}"))?;

        let internal_ports = match setup_rx.recv() {
            Ok(Ok(ports)) => ports,
            other => {
                stop.store(true, Ordering::SeqCst);
                broker.stop();
                dns_pool.stop();
                let _ = epoll_thread.join();
                let msg = match other {
                    Ok(Err(e)) => e,
                    _ => "tproxy setup thread terminated unexpectedly".into(),
                };
                return Err(msg);
            }
        };

        let mirror = mirror_netns_fd.and_then(|m_fd| {
            PortMirror::start(
                cfg.inst_id, cfg.leader_pid, m_fd, internal_ports, excluded_mirror_ports,
                Arc::clone(&stop), Arc::clone(&frozen),
            )
            .map_err(|e| eprintln!("[aegisd] tproxy port mirror disabled ({e})"))
            .ok()
        });

        Ok(Self {
            allow_ipv6: cfg.allow_ipv6, stop, frozen, ipv6_want, net_gen_want, wake_wr,
            broker, dns_pool, mirror: Mutex::new(mirror), epoll_thread: Mutex::new(Some(epoll_thread)),
        })
    }

    pub fn notify_host_network_state(&self, has_ipv6: bool, network_generation: u64) {
        self.ipv6_want.store(self.allow_ipv6 && has_ipv6, Ordering::Release);
        if self.net_gen_want.swap(network_generation, Ordering::AcqRel) != network_generation {
            let _ = self.broker.submit(BrokerJob::RefreshNics { force: true });
        }
        if let Some(ref mut f) = *lock_or_recover(&self.wake_wr) {
            let _ = f.write_all(b"N");
        }
    }

    pub fn set_frozen(&self, frozen: bool) {
        self.frozen.store(frozen, Ordering::Release);
    }

    pub fn mirrored_ports(&self) -> Vec<MirroredPortEntry> {
        lock_or_recover(&self.mirror)
            .as_ref()
            .map_or_else(Vec::new, PortMirror::snapshot)
    }

    pub fn sync_mirror_exclusions(&self) {
        if let Some(ref m) = *lock_or_recover(&self.mirror) {
            m.sync_excluded_now();
        }
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(m) = lock_or_recover(&self.mirror).take() {
            m.stop();
        }
        WakePipe::signal_and_close(&mut lock_or_recover(&self.wake_wr));
        if let Some(h) = lock_or_recover(&self.epoll_thread).take() {
            let _ = h.join();
        }
        self.broker.stop();
        self.dns_pool.stop();
    }
}

impl Drop for TproxyEngine {
    fn drop(&mut self) {
        self.stop();
    }
}

fn dup_cloexec(fd: &OwnedFd) -> Result<OwnedFd, String> {
    // SAFETY: `fd` is a valid owned FD; `F_DUPFD_CLOEXEC` duplicates it atomically with CLOEXEC.
    let new_fd = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0) };
    if new_fd < 0 {
        return Err(format!("fcntl(F_DUPFD_CLOEXEC) failed: {}", std::io::Error::last_os_error()));
    }
    // SAFETY: `new_fd >= 0` is a newly created exclusively owned FD.
    Ok(unsafe { OwnedFd::from_raw_fd(new_fd) })
}

/// Atomic order: bind ephemeral `IP_TRANSPARENT` TCP/UDP listeners -> install `mangle PREROUTING`
/// -> ONLY THEN add AnyIP-`lo` route(s).
fn setup_netns_and_listeners(
    netns_fd: OwnedFd,
    allow_ipv6: bool,
    initial_v6_active: bool,
) -> Result<(RelayListeners, HashSet<u16>, bool, bool), String> {
    setns(netns_fd.as_fd(), libc::CLONE_NEWNET)
        .map_err(|e| format!("tproxy setns(CLONE_NEWNET) failed: {e}"))?;
    drop(netns_fd);

    netlink::assert_not_host_netns()?;
    netlink::bring_up_lo()?;
    netlink::add_lo_ipv4(TUN_GUEST_IPV4)?;

    let mut v6_capable = allow_ipv6 && netlink::add_lo_ipv6(TUN_GUEST_IPV6).is_ok();
    let (tcp4, tcp4_p) = sock_util::bind_transparent_sock(false, false)?;
    let (udp4, udp4_p) = sock_util::bind_transparent_sock(false, true)?;
    let mut internal_ports = HashSet::from([tcp4_p, udp4_p]);

    let (mut tcp6, mut udp6, mut tcp6_p, mut udp6_p) = (None, None, 0u16, 0u16);
    if v6_capable {
        match (sock_util::bind_transparent_sock(true, false), sock_util::bind_transparent_sock(true, true)) {
            (Ok((t6, tp6)), Ok((u6, up6))) => {
                internal_ports.insert(tp6);
                internal_ports.insert(up6);
                (tcp6, udp6, tcp6_p, udp6_p) = (Some(t6), Some(u6), tp6, up6);
            }
            _ => v6_capable = false,
        }
    }

    ipt_mangle::install_mangle_tproxy_v4(tcp4_p, udp4_p)?;
    if v6_capable && ipt_mangle::install_mangle_tproxy_v6(tcp6_p, udp6_p).is_err() {
        v6_capable = false;
        tcp6 = None;
        udp6 = None;
    }

    netlink::add_ipv4_anyip_route(TUN_GUEST_IPV4)?;
    let active_v6 = v6_capable && initial_v6_active && netlink::set_ipv6_anyip_route(true).is_ok();
    let (dns_lo_udp, dns_lo_tcp) = sock_util::bind_loopback_dns();

    Ok((
        RelayListeners { tcp4, udp4, tcp6, udp6, dns_lo_udp, dns_lo_tcp },
        internal_ports,
        v6_capable,
        active_v6,
    ))
}

/// Disposable forked `CLONE_NEWNET` runtime probe verifying AnyIP-`lo` + `mangle PREROUTING TPROXY`
/// rev=1 for IPv4 and IPv6 as UID 8001 (`aegis_proto::instance_uid(1)`). Returns `(has_v4, has_v6)`.
pub fn probe_netns_tproxy_live() -> (bool, bool) {
    // SAFETY: Forked probe child runs strictly in a fresh `CLONE_NEWNET` and exits via `_exit(2)`.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return (false, false);
    }
    if pid == 0 {
        let code = run_live_probe_child();
        // SAFETY: Disposable probe child exits immediately without running destructors.
        unsafe { libc::_exit(code) };
    }
    match crate::sys::waitpid_status(pid, 0) {
        Ok((_, status)) if libc::WIFEXITED(status) => {
            let code = libc::WEXITSTATUS(status);
            ((code & 1) != 0, (code & 2) != 0)
        }
        _ => (false, false),
    }
}

fn run_live_probe_child() -> i32 {
    if crate::sys::unshare(libc::CLONE_NEWNET).is_err()
        || netlink::assert_not_host_netns().is_err()
        || netlink::bring_up_lo().is_err()
        || netlink::add_lo_ipv4(TUN_GUEST_IPV4).is_err()
    {
        return 0;
    }
    let mut v6_ready = netlink::add_lo_ipv6(TUN_GUEST_IPV6).is_ok();
    let (Ok((tcp4, tcp4_p)), Ok((udp4, udp4_p))) = (
        sock_util::bind_transparent_sock(false, false),
        sock_util::bind_transparent_sock(false, true),
    ) else {
        return 0;
    };
    let (tcp6, udp6) = match (
        v6_ready.then(|| sock_util::bind_transparent_sock(true, false)),
        v6_ready.then(|| sock_util::bind_transparent_sock(true, true)),
    ) {
        (Some(Ok((t6, tp6))), Some(Ok((u6, up6)))) if ipt_mangle::install_mangle_tproxy_v6(tp6, up6).is_ok() => {
            (Some(t6), Some(u6))
        }
        _ => {
            v6_ready = false;
            (None, None)
        }
    };
    if ipt_mangle::install_mangle_tproxy_v4(tcp4_p, udp4_p).is_err()
        || netlink::add_ipv4_anyip_route(TUN_GUEST_IPV4).is_err()
    {
        return 0;
    }
    if v6_ready && netlink::set_ipv6_anyip_route(true).is_err() {
        v6_ready = false;
    }

    let probe_uid = aegis_proto::instance_uid(1);
    let target4 = SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::new(1, 1, 1, 1), 443));
    let target6 = SocketAddr::V6(SocketAddrV6::new(
        Ipv6Addr::new(0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111),
        443, 0, 0,
    ));

    // SAFETY: Grandchild runs single-threaded inside the same isolated NetNS as UID 8001.
    let gpid = unsafe { libc::fork() };
    if gpid < 0 { return 0; }
    if gpid == 0 {
        let gids: [libc::gid_t; 2] = [probe_uid as _, aegis_proto::AID_INET_GID as _];
        if crate::sys::set_supplementary_groups(&gids).is_err()
            || crate::sys::setresgid_all(probe_uid).is_err()
            || crate::sys::setresuid_all(probe_uid).is_err()
        {
            // SAFETY: Exit grandchild immediately on credential failure.
            unsafe { libc::_exit(1) };
        }
        let _keep = (
            sock_util::probe_fire(target4, false),
            sock_util::probe_fire(target4, true),
            v6_ready.then(|| sock_util::probe_fire(target6, false)),
            v6_ready.then(|| sock_util::probe_fire(target6, true)),
        );
        let mut dummy = libc::pollfd { fd: -1, events: 0, revents: 0 };
        // SAFETY: `poll` with `fd = -1` sleeps 150ms safely without touching parent state.
        let _ = unsafe { libc::poll(&mut dummy, 1, 150) };
        // SAFETY: Exit disposable probe grandchild immediately.
        unsafe { libc::_exit(0) };
    }

    let (mut t4, mut u4, mut t6, mut u6) = (false, false, false, false);
    let mut buf = [0u8; 64];
    for _ in 0..8 {
        let mut pfds = [
            libc::pollfd { fd: tcp4.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: udp4.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: tcp6.as_ref().map_or(-1, AsRawFd::as_raw_fd), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: udp6.as_ref().map_or(-1, AsRawFd::as_raw_fd), events: libc::POLLIN, revents: 0 },
        ];
        // SAFETY: `pfds` is a stack array of 4 initialized `pollfd` entries.
        if unsafe { libc::poll(pfds.as_mut_ptr(), 4, 120) } <= 0 { break; }
        if (pfds[0].revents & libc::POLLIN) != 0 {
            t4 |= sock_util::accept_transparent_tcp(tcp4.as_raw_fd()).is_some_and(|(_, o)| o == target4);
        }
        if (pfds[1].revents & libc::POLLIN) != 0 {
            u4 |= recv_udp_with_origdst(udp4.as_raw_fd(), false, &mut buf).is_some_and(|(_, _, o)| o == target4);
        }
        if (pfds[2].revents & libc::POLLIN) != 0 {
            t6 |= tcp6.as_ref().and_then(|f| sock_util::accept_transparent_tcp(f.as_raw_fd())).is_some_and(|(_, o)| o == target6);
        }
        if (pfds[3].revents & libc::POLLIN) != 0 {
            u6 |= udp6.as_ref().and_then(|f| recv_udp_with_origdst(f.as_raw_fd(), true, &mut buf)).is_some_and(|(_, _, o)| o == target6);
        }
        if t4 && u4 && (!v6_ready || (t6 && u6)) { break; }
    }
    let _ = crate::sys::waitpid_status(gpid, 0);
    ((t4 && u4) as i32) | (((v6_ready && t6 && u6) as i32) << 1)
}

/// Core transparent socket, `sockaddr`, and `SO_LINGER` helpers shared across `tproxy`.
pub(crate) mod sock_util {
    use super::*;
    use std::io;
    use std::mem::{size_of, MaybeUninit};
    use std::os::unix::io::RawFd;

    pub(crate) fn set_int_opt(fd: RawFd, level: libc::c_int, opt: libc::c_int, val: libc::c_int) -> io::Result<()> {
        // SAFETY: `fd` is an open socket FD and `&val` points to a live `c_int`.
        let rc = unsafe { libc::setsockopt(fd, level, opt, (&val as *const libc::c_int).cast(), size_of::<libc::c_int>() as _) };
        if rc == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
    }

    pub(crate) fn set_ipv6_v6only(fd: RawFd) {
        let _ = set_int_opt(fd, libc::SOL_IPV6, libc::IPV6_V6ONLY, 1);
    }

    pub(crate) fn reset_tcp_fd(fd: RawFd) {
        let lg = libc::linger { l_onoff: 1, l_linger: 0 };
        // SAFETY: `fd` is an open TCP socket and `&lg` points to a live `libc::linger`.
        let _ = unsafe { libc::setsockopt(fd, libc::SOL_SOCKET, libc::SO_LINGER, (&lg as *const libc::linger).cast(), size_of::<libc::linger>() as _) };
    }

    pub(crate) fn configure_tcp_keepalive(fd: RawFd) {
        let _ = set_int_opt(fd, libc::IPPROTO_TCP, libc::TCP_NODELAY, 1);
        let _ = set_int_opt(fd, libc::SOL_SOCKET, libc::SO_KEEPALIVE, 1);
        let _ = set_int_opt(fd, libc::IPPROTO_TCP, libc::TCP_KEEPIDLE, 60);
        let _ = set_int_opt(fd, libc::IPPROTO_TCP, libc::TCP_KEEPINTVL, 15);
        let _ = set_int_opt(fd, libc::IPPROTO_TCP, libc::TCP_KEEPCNT, 4);
    }

    pub(crate) fn socket_so_error(fd: RawFd) -> i32 {
        let mut so_err: libc::c_int = 0;
        let mut len = size_of::<libc::c_int>() as libc::socklen_t;
        // SAFETY: `fd` is a valid socket FD and `so_err` is writable `c_int` storage.
        let rc = unsafe { libc::getsockopt(fd, libc::SOL_SOCKET, libc::SO_ERROR, (&mut so_err as *mut libc::c_int).cast(), &mut len) };
        if rc != 0 { -1 } else { so_err }
    }

    pub(crate) fn sockaddr_from_std(addr: SocketAddr) -> (libc::sockaddr_storage, libc::socklen_t) {
        // SAFETY: `sockaddr_storage` is a C POD struct where all-zeroes is valid.
        let mut st: libc::sockaddr_storage = unsafe { MaybeUninit::zeroed().assume_init() };
        match addr {
            SocketAddr::V4(v4) => {
                // SAFETY: `sockaddr_in` fits inside `sockaddr_storage` with compatible alignment.
                let sin = unsafe { &mut *(&mut st as *mut _ as *mut libc::sockaddr_in) };
                sin.sin_family = libc::AF_INET as _;
                sin.sin_port = v4.port().to_be();
                sin.sin_addr.s_addr = u32::from_ne_bytes(v4.ip().octets());
                (st, size_of::<libc::sockaddr_in>() as _)
            }
            SocketAddr::V6(v6) => {
                // SAFETY: `sockaddr_in6` fits inside `sockaddr_storage` with compatible alignment.
                let sin6 = unsafe { &mut *(&mut st as *mut _ as *mut libc::sockaddr_in6) };
                sin6.sin6_family = libc::AF_INET6 as _;
                sin6.sin6_port = v6.port().to_be();
                sin6.sin6_flowinfo = v6.flowinfo();
                sin6.sin6_addr.s6_addr = v6.ip().octets();
                sin6.sin6_scope_id = v6.scope_id();
                (st, size_of::<libc::sockaddr_in6>() as _)
            }
        }
    }

    pub(crate) fn sockaddr_to_std(st: &libc::sockaddr_storage) -> Option<SocketAddr> {
        match st.ss_family as libc::c_int {
            libc::AF_INET => {
                // SAFETY: `ss_family == AF_INET` guarantees valid `sockaddr_in` bytes in `st`.
                let sin = unsafe { &*(st as *const _ as *const libc::sockaddr_in) };
                Some(SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::from(sin.sin_addr.s_addr.to_ne_bytes()), u16::from_be(sin.sin_port))))
            }
            libc::AF_INET6 => {
                // SAFETY: `ss_family == AF_INET6` guarantees valid `sockaddr_in6` bytes in `st`.
                let sin6 = unsafe { &*(st as *const _ as *const libc::sockaddr_in6) };
                Some(SocketAddr::V6(SocketAddrV6::new(Ipv6Addr::from(sin6.sin6_addr.s6_addr), u16::from_be(sin6.sin6_port), sin6.sin6_flowinfo, sin6.sin6_scope_id)))
            }
            _ => None,
        }
    }

    fn getsockname_std(fd: RawFd) -> Option<SocketAddr> {
        // SAFETY: `sockaddr_storage` is a C POD struct where all-zeroes is valid.
        let mut st: libc::sockaddr_storage = unsafe { MaybeUninit::zeroed().assume_init() };
        let mut len = size_of::<libc::sockaddr_storage>() as libc::socklen_t;
        // SAFETY: `fd` is a valid socket and `st` has writable size `len`.
        if unsafe { libc::getsockname(fd, (&mut st as *mut libc::sockaddr_storage).cast(), &mut len) } == 0 {
            sockaddr_to_std(&st)
        } else {
            None
        }
    }

    pub(crate) fn bind_transparent_sock(is_v6: bool, is_udp: bool) -> Result<(OwnedFd, u16), String> {
        let family = if is_v6 { libc::AF_INET6 } else { libc::AF_INET };
        let stype = if is_udp { libc::SOCK_DGRAM } else { libc::SOCK_STREAM };
        // SAFETY: `socket` takes scalar constants only.
        let raw = unsafe { libc::socket(family, stype | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0) };
        if raw < 0 {
            return Err(format!("transparent socket failed: {}", io::Error::last_os_error()));
        }
        // SAFETY: `raw >= 0` is a newly created exclusively owned socket FD.
        let fd = unsafe { OwnedFd::from_raw_fd(raw) };
        set_int_opt(fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_REUSEADDR, 1).map_err(|e| e.to_string())?;
        if is_v6 {
            set_int_opt(fd.as_raw_fd(), libc::SOL_IPV6, libc::IPV6_V6ONLY, 1).map_err(|e| e.to_string())?;
            set_int_opt(fd.as_raw_fd(), libc::SOL_IPV6, libc::IPV6_TRANSPARENT, 1).map_err(|e| e.to_string())?;
            if is_udp {
                set_int_opt(fd.as_raw_fd(), libc::SOL_IPV6, libc::IPV6_RECVORIGDSTADDR, 1).map_err(|e| e.to_string())?;
            }
        } else {
            set_int_opt(fd.as_raw_fd(), libc::SOL_IP, libc::IP_TRANSPARENT, 1).map_err(|e| e.to_string())?;
            if is_udp {
                set_int_opt(fd.as_raw_fd(), libc::SOL_IP, libc::IP_RECVORIGDSTADDR, 1).map_err(|e| e.to_string())?;
            }
        }
        let bind_ip = if is_v6 { IpAddr::V6(Ipv6Addr::LOCALHOST) } else { IpAddr::V4(Ipv4Addr::LOCALHOST) };
        let (sa, slen) = sockaddr_from_std(SocketAddr::new(bind_ip, 0));
        // SAFETY: `fd` is open and `sa` has exact length `slen`.
        if unsafe { libc::bind(fd.as_raw_fd(), (&sa as *const libc::sockaddr_storage).cast(), slen) } != 0 {
            return Err(format!("transparent bind failed: {}", io::Error::last_os_error()));
        }
        // SAFETY: `fd` is a bound stream socket when `!is_udp`.
        if !is_udp && unsafe { libc::listen(fd.as_raw_fd(), 256) } != 0 {
            return Err(format!("transparent listen failed: {}", io::Error::last_os_error()));
        }
        let port = getsockname_std(fd.as_raw_fd())
            .map(|a| a.port())
            .ok_or_else(|| "getsockname on transparent socket failed".to_string())?;
        Ok((fd, port))
    }

    pub(crate) fn bind_loopback_dns() -> (Option<OwnedFd>, Option<OwnedFd>) {
        let (sa, slen) = sockaddr_from_std(SocketAddr::from(([127, 0, 53, 1], 53)));
        let make = |is_udp: bool| -> Option<OwnedFd> {
            let stype = if is_udp { libc::SOCK_DGRAM } else { libc::SOCK_STREAM };
            // SAFETY: `socket` takes scalar constants only.
            let raw = unsafe { libc::socket(libc::AF_INET, stype | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0) };
            if raw < 0 { return None; }
            // SAFETY: `raw >= 0` is newly owned.
            let fd = unsafe { OwnedFd::from_raw_fd(raw) };
            let _ = set_int_opt(fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_REUSEADDR, 1);
            // SAFETY: `fd` is open and `sa` has length `slen`.
            if unsafe { libc::bind(fd.as_raw_fd(), (&sa as *const libc::sockaddr_storage).cast(), slen) } != 0 {
                return None;
            }
            // SAFETY: `fd` is a bound stream socket when `!is_udp`.
            if !is_udp && unsafe { libc::listen(fd.as_raw_fd(), 64) } != 0 {
                return None;
            }
            Some(fd)
        };
        (make(true), make(false))
    }

    pub(crate) fn accept_transparent_tcp(lfd: RawFd) -> Option<(OwnedFd, SocketAddr)> {
        // SAFETY: `sockaddr_storage` is a C POD struct where all-zeroes is valid.
        let mut peer: libc::sockaddr_storage = unsafe { MaybeUninit::zeroed().assume_init() };
        let mut plen = size_of::<libc::sockaddr_storage>() as libc::socklen_t;
        // SAFETY: `lfd` is a listening socket and `peer` is writable storage of size `plen`.
        let cfd = unsafe {
            libc::accept4(lfd, (&mut peer as *mut libc::sockaddr_storage).cast(), &mut plen, libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC)
        };
        if cfd < 0 { return None; }
        // SAFETY: `cfd >= 0` is a newly accepted exclusively owned socket FD.
        let owned = unsafe { OwnedFd::from_raw_fd(cfd) };
        let orig_dst = getsockname_std(owned.as_raw_fd())?;
        Some((owned, orig_dst))
    }

    pub(crate) fn probe_fire(dst: SocketAddr, is_udp: bool) -> Option<OwnedFd> {
        let family = if dst.is_ipv6() { libc::AF_INET6 } else { libc::AF_INET };
        let stype = if is_udp { libc::SOCK_DGRAM } else { libc::SOCK_STREAM };
        // SAFETY: `socket` takes scalar constants only.
        let raw = unsafe { libc::socket(family, stype | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0) };
        if raw < 0 { return None; }
        // SAFETY: `raw >= 0` is newly owned.
        let fd = unsafe { OwnedFd::from_raw_fd(raw) };
        if is_udp {
            let _ = sendto_nonblocking(fd.as_raw_fd(), b"PR", dst);
        } else {
            let (sa, slen) = sockaddr_from_std(dst);
            // SAFETY: `fd` is open and `sa` has exact size `slen`.
            let _ = unsafe { libc::connect(fd.as_raw_fd(), (&sa as *const libc::sockaddr_storage).cast(), slen) };
        }
        Some(fd)
    }
}
