//! Pure-Rust `CLONE_NEWNET` Isolation + `setns(net)` Per-Container / Per-Pod Bridge.
//!
//! 1. Zero host `iptables` mutations (Red Line #2).
//! 2. Physical abstract Unix socket isolation (`@jdwp`, `@adbd`, `@property_service`) even on GKI 5.15.
//! 3. Linux socket netns affinity: sockets created inside a single per-container/Pod `setns(net)` thread
//!    permanently belong to the container's network namespace while served from host-netns threads.
//! 4. Non-blocking TCP connect initiation inside `oci-netns` avoids head-of-line blocking across ports.
//! 5. Synchronous teardown via `WakePipe` + `join()` releases published host ports in `< 1ms`.

mod bridge;
mod dns;
mod port_fwd;
#[cfg(test)]
mod tests;

pub use bridge::OciNetBridge;

use aegis_proto::OciPortMapping;
use std::collections::HashSet;
use std::fs::File;
use std::net::TcpStream;
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

pub(super) const MAX_PUBLISHED_PORTS: usize = 32;
pub(super) const MAX_INFLIGHT_DNS_PER_CT: usize = 32;
pub(super) const MAX_CONNS_PER_PORT: usize = 64;
pub(super) const MAX_UDP_SESSIONS_PER_PORT: usize = 64;
pub(super) const UDP_SESSION_IDLE_SECS: u64 = 60;
pub(super) const RELAY_POLL_TIMEOUT_SECS: u64 = 5;
pub(super) const RELAY_IDLE_TIMEOUT_SECS: u64 = 120;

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

impl IfReqFlags {
    const fn zeroed() -> Self {
        Self {
            ifr_name: [0; 16],
            ifr_flags: 0,
            _pad: [0; 22],
        }
    }
}

/// Bring up the loopback (`lo`) interface inside a freshly `unshare(CLONE_NEWNET)`'d namespace
/// via `SIOCGIFFLAGS` / `SIOCSIFFLAGS` (`IFF_UP | IFF_RUNNING`) with zero external `ip` binary!
pub fn bring_up_loopback() -> Result<(), String> {
    // SAFETY: `socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0)` takes scalar constants only.
    let raw_fd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) };
    if raw_fd < 0 {
        return Err(format!(
            "socket(AF_INET) for loopback setup failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: `libc::socket` succeeded and returned a newly created, exclusively owned FD.
    let sock_fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    let mut ifr = IfReqFlags::zeroed();
    ifr.ifr_name[0] = b'l' as libc::c_char;
    ifr.ifr_name[1] = b'o' as libc::c_char;

    // SAFETY: `sock_fd` is a valid `AF_INET` socket FD and `ifr` is an initialized `#[repr(C)]`
    // struct matching Linux's `struct ifreq` layout for `SIOCGIFFLAGS` / `SIOCSIFFLAGS`.
    let rc = unsafe {
        if libc::ioctl(sock_fd.as_raw_fd(), SIOCGIFFLAGS as _, &mut ifr) != 0 {
            -1
        } else {
            ifr.ifr_flags |= IFF_UP | IFF_RUNNING;
            libc::ioctl(sock_fd.as_raw_fd(), SIOCSIFFLAGS as _, &mut ifr)
        }
    };
    if rc != 0 {
        return Err(format!(
            "SIOCSIFFLAGS(lo, IFF_UP) failed: {}",
            std::io::Error::last_os_error()
        ));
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

pub(crate) fn validate_port_slice(ports: &[OciPortMapping]) -> Result<(), String> {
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

/// Initiate a non-blocking TCP `connect(127.0.0.1:<port>)` inside the caller's current NetNS.
/// Returns immediately (0 or `EINPROGRESS`) so the single-threaded `oci-netns` loop never stalls.
pub(super) fn initiate_nonblocking_loopback_connect(port: u16) -> Result<TcpStream, String> {
    // SAFETY: `socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0)` takes scalar constants only.
    let raw_fd = unsafe {
        libc::socket(
            libc::AF_INET,
            libc::SOCK_STREAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
            0,
        )
    };
    if raw_fd < 0 {
        return Err(format!("socket() failed: {}", std::io::Error::last_os_error()));
    }
    // SAFETY: `libc::socket` succeeded and returned a newly created, exclusively owned FD.
    let sock_fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    // SAFETY: `libc::sockaddr_in` is a C POD struct whose all-zero bit pattern is valid.
    let mut sa: libc::sockaddr_in = unsafe { std::mem::zeroed() };
    sa.sin_family = libc::AF_INET as _;
    sa.sin_port = port.to_be();
    sa.sin_addr = libc::in_addr {
        s_addr: u32::from_ne_bytes([127, 0, 0, 1]),
    };
    // SAFETY: `sock_fd` is a valid open stream socket and `sa` is an initialized `sockaddr_in`
    // whose exact byte length is passed as `addrlen`.
    let rc = unsafe {
        libc::connect(
            sock_fd.as_raw_fd(),
            &sa as *const libc::sockaddr_in as *const libc::sockaddr,
            std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
        )
    };
    if rc != 0 {
        let err = std::io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::EINPROGRESS) {
            return Err(format!("connect(127.0.0.1:{port}) failed: {err}"));
        }
    }
    Ok(TcpStream::from(sock_fd))
}

/// Complete a non-blocking TCP connect outside the `oci-netns` worker thread via `poll(POLLOUT)`
/// + `SO_ERROR`, then switch the connected stream back to blocking mode for bidirectional pumping.
pub(super) fn finish_nonblocking_connect(
    stream: TcpStream,
    timeout: Duration,
) -> Result<TcpStream, String> {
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
        // SAFETY: `pfd` points to 1 initialized `libc::pollfd` entry for the live `stream` FD.
        let rc = unsafe {
            libc::poll(
                &mut pfd,
                1,
                rem.as_millis().min(i32::MAX as u128) as libc::c_int,
            )
        };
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
        // SAFETY: `fd` is owned by `stream`, `so_err` is writable `c_int` storage, and `len`
        // holds its exact byte size for `getsockopt(SOL_SOCKET, SO_ERROR)`.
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
            return Err(format!(
                "getsockopt(SO_ERROR) failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        if so_err != 0 {
            return Err(format!(
                "TCP connect failed: {}",
                std::io::Error::from_raw_os_error(so_err)
            ));
        }
        let _ = stream.set_nonblocking(false);
        return Ok(stream);
    }
}

pub(super) struct ConnSlotGuard(Arc<AtomicUsize>);
impl Drop for ConnSlotGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

pub(super) fn try_acquire_conn_slot(
    counter: &Arc<AtomicUsize>,
    limit: usize,
) -> Option<ConnSlotGuard> {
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
pub(super) struct WakeReadEnd(pub(super) File);
impl WakeReadEnd {
    pub(super) fn raw_fd(&self) -> RawFd {
        self.0.as_raw_fd()
    }
}

/// Poll `sock_fd` for `POLLIN` alongside `wake_rd` (returns `false` immediately when bridge stops).
pub(super) fn poll_socket_or_wake(
    sock_fd: RawFd,
    wake_rd: &WakeReadEnd,
    stop: &AtomicBool,
) -> bool {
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
    // SAFETY: `pfds` is a stack-allocated array of 2 initialized `libc::pollfd` entries.
    let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, -1) };
    if stop.load(Ordering::Relaxed) || rc <= 0 {
        return false;
    }
    if (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
        return false;
    }
    (pfds[0].revents & libc::POLLIN) != 0
}
