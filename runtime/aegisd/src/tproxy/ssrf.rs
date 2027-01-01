//! Host-NetNS SSRF guard & 2-second TTL cached host NIC IP registry (`getifaddrs`).
//!
//! Security Policy:
//! - Rejects unspecified (`0/8`, `::`), loopback (`127/8`, `::1`), synthetic AnyIP guest IPs
//!   (`10.88.0.2/32`, `fd88:ae61::2/128`), link-local (`169.254/16`, `fe80::/10`), multicast &
//!   reserved (`224/4..=255/8`, `ff00::/8`), IPv4-mapped `::ffff:a.b.c.d` unwrapped through v4
//!   rules, AND all live Android host NIC interface IPs (preventing container->host local attacks).
//! - Explicitly ALLOWS Clash/Sing-box Fake-IP (`198.18.0.0/15`) and RFC1918 LAN (`10/8`, `172.16/12`,
//!   `192.168/16`, except `10.88.0.2` and the host's own NIC IPs).

use std::net::IpAddr;
use std::ptr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::sys::lock_or_recover;

use super::{TUN_GUEST_IPV4, TUN_GUEST_IPV6};

const NIC_CACHE_TTL: Duration = Duration::from_secs(2);

#[derive(Default)]
struct CachedNics {
    v4: Vec<[u8; 4]>,
    v6: Vec<[u8; 16]>,
    last_refresh: Option<Instant>,
}

/// Thread-safe cache of live Android host NIC addresses refreshed strictly inside Host NetNS.
pub struct HostNicCache {
    inner: Mutex<CachedNics>,
}

struct IfAddrsGuard(*mut libc::ifaddrs);
impl Drop for IfAddrsGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            // SAFETY: `self.0` was returned by a successful `libc::getifaddrs` call and has not
            // yet been freed.
            unsafe {
                libc::freeifaddrs(self.0);
            }
        }
    }
}

type HostNicIps = (Vec<[u8; 4]>, Vec<[u8; 16]>);

fn collect_host_nic_ips() -> Option<HostNicIps> {
    let mut head: *mut libc::ifaddrs = ptr::null_mut();
    // SAFETY: `&mut head` is a valid aligned pointer writable by `getifaddrs(3)`.
    let rc = unsafe { libc::getifaddrs(&mut head) };
    if rc != 0 || head.is_null() {
        return None;
    }
    let _guard = IfAddrsGuard(head);

    let mut v4 = Vec::with_capacity(8);
    let mut v6 = Vec::with_capacity(8);
    let mut cur = head;

    while !cur.is_null() {
        // SAFETY: `cur` is a non-null node in the linked list owned by `_guard`.
        let ifa = unsafe { &*cur };
        if !ifa.ifa_addr.is_null() {
            // SAFETY: `ifa.ifa_addr` is non-null and points to a kernel-populated `sockaddr`.
            let family = unsafe { (*ifa.ifa_addr).sa_family } as libc::c_int;
            if family == libc::AF_INET {
                // SAFETY: `sa_family == AF_INET` guarantees `ifa_addr` points to a `sockaddr_in`;
                // `read_unaligned` avoids alignment assumptions on `sockaddr*`.
                let sin = unsafe { ptr::read_unaligned(ifa.ifa_addr.cast::<libc::sockaddr_in>()) };
                let ip = sin.sin_addr.s_addr.to_ne_bytes();
                if !v4.contains(&ip) {
                    v4.push(ip);
                }
            } else if family == libc::AF_INET6 {
                // SAFETY: `sa_family == AF_INET6` guarantees `ifa_addr` points to a `sockaddr_in6`;
                // `read_unaligned` avoids alignment assumptions on `sockaddr*`.
                let sin6 =
                    unsafe { ptr::read_unaligned(ifa.ifa_addr.cast::<libc::sockaddr_in6>()) };
                let ip = sin6.sin6_addr.s6_addr;
                if !v6.contains(&ip) {
                    v6.push(ip);
                }
            }
        }
        cur = ifa.ifa_next;
    }

    Some((v4, v6))
}

impl HostNicCache {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(CachedNics::default()),
        })
    }

    /// MUST only be called from Host NetNS (2s TTL cached `getifaddrs()`).
    pub fn refresh_in_host_netns(&self) {
        let now = Instant::now();
        {
            let guard = lock_or_recover(&self.inner);
            if let Some(prev) = guard.last_refresh {
                if now.saturating_duration_since(prev) < NIC_CACHE_TTL {
                    return;
                }
            }
        }
        if let Some((v4, v6)) = collect_host_nic_ips() {
            let mut guard = lock_or_recover(&self.inner);
            guard.v4 = v4;
            guard.v6 = v6;
            guard.last_refresh = Some(now);
        }
    }

    /// Force-refresh regardless of TTL (called from Host NetNS on `network_generation` change).
    pub(crate) fn force_refresh_in_host_netns(&self) {
        if let Some((v4, v6)) = collect_host_nic_ips() {
            let mut guard = lock_or_recover(&self.inner);
            guard.v4 = v4;
            guard.v6 = v6;
            guard.last_refresh = Some(Instant::now());
        }
    }

    /// Returns `true` when `ip` must be blocked from outbound proxying / `sendto()`.
    pub fn is_disallowed_v4(&self, ip: [u8; 4]) -> bool {
        if is_static_disallowed_v4(ip) {
            return true;
        }
        let guard = lock_or_recover(&self.inner);
        guard.v4.contains(&ip)
    }

    /// Returns `true` when `ip` must be blocked from outbound proxying / `sendto()`.
    pub fn is_disallowed_v6(&self, ip: [u8; 16]) -> bool {
        if let Some(mapped) = unwrap_ipv4_mapped(ip) {
            return self.is_disallowed_v4(mapped);
        }
        if is_static_disallowed_v6(ip) {
            return true;
        }
        let guard = lock_or_recover(&self.inner);
        guard.v6.contains(&ip)
    }

    pub(crate) fn is_disallowed_ip(&self, ip: IpAddr) -> bool {
        match ip {
            IpAddr::V4(v4) => self.is_disallowed_v4(v4.octets()),
            IpAddr::V6(v6) => self.is_disallowed_v6(v6.octets()),
        }
    }

    #[cfg(test)]
    pub(crate) fn set_test_nics(&self, v4: Vec<[u8; 4]>, v6: Vec<[u8; 16]>) {
        let mut guard = lock_or_recover(&self.inner);
        guard.v4 = v4;
        guard.v6 = v6;
        guard.last_refresh = Some(Instant::now());
    }
}

/// Static IPv4 SSRF deny ranges (`0/8`, `127/8`, `10.88.0.2/32`, `169.254/16`, `224/4..=255/8`).
/// Explicitly permits Clash Fake-IP `198.18.0.0/15` and RFC1918 LAN.
#[inline]
pub(crate) fn is_static_disallowed_v4(ip: [u8; 4]) -> bool {
    ip[0] == 0
        || ip[0] == 127
        || ip == TUN_GUEST_IPV4
        || (ip[0] == 169 && ip[1] == 254)
        || ip[0] >= 224
}

/// Unwrap IPv4-mapped IPv6 (`::ffff:a.b.c.d`) into `[a, b, c, d]`.
#[inline]
pub(crate) fn unwrap_ipv4_mapped(ip: [u8; 16]) -> Option<[u8; 4]> {
    if ip[0..10] == [0u8; 10] && ip[10] == 0xff && ip[11] == 0xff {
        Some([ip[12], ip[13], ip[14], ip[15]])
    } else {
        None
    }
}

/// Static IPv6 SSRF deny ranges (`::`, `::1`, `fd88:ae61::2/128`, `fe80::/10`, `ff00::/8`).
#[inline]
pub(crate) fn is_static_disallowed_v6(ip: [u8; 16]) -> bool {
    let is_unspec = ip == [0u8; 16];
    let is_loopback = ip[0..15] == [0u8; 15] && ip[15] == 1;
    let is_guest = ip == TUN_GUEST_IPV6;
    let is_link_local = ip[0] == 0xfe && (ip[1] & 0xc0) == 0x80;
    let is_multicast = ip[0] == 0xff;
    is_unspec || is_loopback || is_guest || is_link_local || is_multicast
}

/// Fast-path loopback/self check used on accepted TCP `orig_dst` before minting.
#[inline]
pub(crate) fn is_loopback_or_self_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let b = v4.octets();
            b[0] == 127 || b[0] == 0 || b == TUN_GUEST_IPV4
        }
        IpAddr::V6(v6) => {
            let b = v6.octets();
            if let Some(m) = unwrap_ipv4_mapped(b) {
                return m[0] == 127 || m[0] == 0 || m == TUN_GUEST_IPV4;
            }
            b == [0u8; 16] || (b[0..15] == [0u8; 15] && b[15] == 1) || b == TUN_GUEST_IPV6
        }
    }
}
