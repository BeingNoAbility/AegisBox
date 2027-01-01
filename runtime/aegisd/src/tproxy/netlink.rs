//! Pure-Rust RTNETLINK & loopback setup for isolated `CLONE_NEWNET` AnyIP-`lo` networking.
//!
//! Red-Line Invariant: `assert_not_host_netns()` MUST succeed before EVERY `SIOCSIFFLAGS` or
//! `NETLINK_ROUTE` mutation (and is reused by `ipt_mangle.rs` before `IPT_SO_SET_REPLACE` /
//! `IP6T_SO_SET_REPLACE`), guaranteeing `aegisd` can never mutate Android's host network stack.

use std::ffi::CStr;
use std::io;
use std::mem::{size_of, MaybeUninit};
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};

use super::TUN_GUEST_IPV6;

const SIOCGIFFLAGS: libc::c_ulong = 0x8913;
const SIOCSIFFLAGS: libc::c_ulong = 0x8914;
const IFF_UP: libc::c_short = 0x1;
const IFF_RUNNING: libc::c_short = 0x40;

const NLMSG_ALIGNTO: usize = 4;
const RTA_ALIGNTO: usize = 4;

const NLMSG_ERROR: u16 = 0x02;
const NLM_F_REQUEST: u16 = 0x01;
const NLM_F_ACK: u16 = 0x04;
const NLM_F_REPLACE: u16 = 0x100;
const NLM_F_CREATE: u16 = 0x400;

const RTM_NEWADDR: u16 = 20;
const RTM_NEWROUTE: u16 = 24;
const RTM_DELROUTE: u16 = 25;

const IFA_ADDRESS: u16 = 1;
const IFA_LOCAL: u16 = 2;
const IFA_F_NODAD: u8 = 0x02;

const RTA_OIF: u16 = 4;
const RTA_PREFSRC: u16 = 7;

const RT_TABLE_MAIN: u8 = 254;
const RTPROT_BOOT: u8 = 3;
const RT_SCOPE_UNIVERSE: u8 = 0;
const RT_SCOPE_HOST: u8 = 254;
const RTN_LOCAL: u8 = 2;

const LO_IFINDEX: u32 = 1;

#[repr(C)]
struct IfReqFlags {
    ifr_name: [libc::c_char; 16],
    ifr_flags: libc::c_short,
    _pad: [u8; 22],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct NlMsgHdr {
    pub nlmsg_len: u32,
    pub nlmsg_type: u16,
    pub nlmsg_flags: u16,
    pub nlmsg_seq: u32,
    pub nlmsg_pid: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct IfAddrMsg {
    pub ifa_family: u8,
    pub ifa_prefixlen: u8,
    pub ifa_flags: u8,
    pub ifa_scope: u8,
    pub ifa_index: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct RtMsg {
    pub rtm_family: u8,
    pub rtm_dst_len: u8,
    pub rtm_src_len: u8,
    pub rtm_tos: u8,
    pub rtm_table: u8,
    pub rtm_protocol: u8,
    pub rtm_scope: u8,
    pub rtm_type: u8,
    pub rtm_flags: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct RtAttr {
    pub rta_len: u16,
    pub rta_type: u16,
}

const _: () = {
    assert!(size_of::<NlMsgHdr>() == 16);
    assert!(size_of::<IfAddrMsg>() == 8);
    assert!(size_of::<RtMsg>() == 12);
    assert!(size_of::<RtAttr>() == 4);
};

#[inline]
const fn nlmsg_align(len: usize) -> usize {
    (len + NLMSG_ALIGNTO - 1) & !(NLMSG_ALIGNTO - 1)
}

#[inline]
const fn rta_align(len: usize) -> usize {
    (len + RTA_ALIGNTO - 1) & !(RTA_ALIGNTO - 1)
}

fn stat_ns_id(path: &CStr) -> io::Result<(u64, u64)> {
    let mut st = MaybeUninit::<libc::stat>::uninit();
    // SAFETY: `path` is a valid NUL-terminated C string and `st` points to writable `libc::stat`.
    if unsafe { libc::stat(path.as_ptr(), st.as_mut_ptr()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `libc::stat` returned 0 so `st` is fully initialized.
    let st = unsafe { st.assume_init() };
    #[allow(clippy::unnecessary_cast)]
    Ok((st.st_dev as u64, st.st_ino as u64))
}

fn is_single_threaded_process() -> bool {
    std::fs::read_to_string("/proc/self/status")
        .ok()
        .and_then(|txt| {
            txt.lines()
                .find(|l| l.starts_with("Threads:"))
                .and_then(|l| l.split_whitespace().nth(1))
                .and_then(|n| n.parse::<u32>().ok())
        })
        == Some(1)
}

/// Pure helper comparing `(st_dev, st_ino)` of PID 1's NetNS vs the calling thread's NetNS.
pub(crate) fn netns_id_differs(init_ns: (u64, u64), cur_ns: (u64, u64)) -> Result<(), String> {
    if init_ns == cur_ns {
        return Err(format!(
            "REDLINE ABORT: current thread netns ({}:{}) matches /proc/1/ns/net",
            cur_ns.0, cur_ns.1
        ));
    }
    Ok(())
}

/// Red-Line Guard: refuses ANY network mutation unless the calling thread's network namespace
/// `(st_dev, st_ino)` strictly differs from `/proc/1/ns/net`.
/// Queries `/proc/thread-self/ns/net` first (and falls back to `/proc/self/ns/net` ONLY when the
/// current process is proven single-threaded).
pub(crate) fn assert_not_host_netns() -> Result<(), String> {
    let init_ns = stat_ns_id(c"/proc/1/ns/net")
        .map_err(|e| format!("REDLINE ABORT: stat(/proc/1/ns/net) failed: {e}"))?;
    let cur_ns = match stat_ns_id(c"/proc/thread-self/ns/net") {
        Ok(id) => id,
        Err(err) if err.raw_os_error() == Some(libc::ENOENT) && is_single_threaded_process() => {
            stat_ns_id(c"/proc/self/ns/net")
                .map_err(|e| format!("REDLINE ABORT: stat(/proc/self/ns/net) failed: {e}"))?
        }
        Err(err) => {
            return Err(format!(
                "REDLINE ABORT: stat(/proc/thread-self/ns/net) failed: {err}"
            ));
        }
    };
    netns_id_differs(init_ns, cur_ns)
}

/// Stack-allocated, 4-byte-aligned RTNETLINK request builder (zero heap allocations).
pub(crate) struct NetlinkBuf {
    words: [u32; 64],
    len: usize,
}

impl NetlinkBuf {
    fn new(msg_type: u16, flags: u16, seq: u32) -> Self {
        let mut buf = Self {
            words: [0u32; 64],
            len: 0,
        };
        buf.push_struct(&NlMsgHdr {
            nlmsg_len: size_of::<NlMsgHdr>() as u32,
            nlmsg_type: msg_type,
            nlmsg_flags: flags,
            nlmsg_seq: seq,
            nlmsg_pid: 0,
        });
        buf
    }

    pub(crate) fn as_bytes(&self) -> &[u8] {
        // SAFETY: `self.words` is a live `[u32; 64]` (256 bytes) and `self.len <= 256`.
        unsafe { std::slice::from_raw_parts(self.words.as_ptr().cast::<u8>(), self.len) }
    }

    fn as_bytes_mut(&mut self) -> &mut [u8] {
        // SAFETY: `self.words` is exclusively borrowed `[u32; 64]` (256 bytes).
        unsafe { std::slice::from_raw_parts_mut(self.words.as_mut_ptr().cast::<u8>(), 256) }
    }

    fn push_struct<T: Copy>(&mut self, val: &T) {
        let start = nlmsg_align(self.len);
        let sz = size_of::<T>();
        if start + sz > 256 {
            return;
        }
        // SAFETY: `val` is a `Copy` `#[repr(C)]` struct with no uninit padding holes, and
        // `self.words` provides disjoint writable storage at `start..start + sz`.
        unsafe {
            std::ptr::copy_nonoverlapping(
                (val as *const T).cast::<u8>(),
                self.as_bytes_mut().as_mut_ptr().add(start),
                sz,
            );
        }
        self.len = start + sz;
        self.sync_header_len();
    }

    fn push_rta(&mut self, rta_type: u16, data: &[u8]) {
        let start = nlmsg_align(self.len);
        let rta_len = size_of::<RtAttr>() + data.len();
        let total = rta_align(rta_len);
        if start + total > 256 {
            return;
        }
        let attr = RtAttr {
            rta_len: rta_len as u16,
            rta_type,
        };
        let dst = self.as_bytes_mut();
        // SAFETY: `attr` is a packed 4-byte `#[repr(C)]` struct; `dst[start..start + 4]` is valid.
        unsafe {
            std::ptr::copy_nonoverlapping(
                (&attr as *const RtAttr).cast::<u8>(),
                dst.as_mut_ptr().add(start),
                size_of::<RtAttr>(),
            );
        }
        dst[start + size_of::<RtAttr>()..start + rta_len].copy_from_slice(data);
        self.len = start + total;
        self.sync_header_len();
    }

    fn sync_header_len(&mut self) {
        let bytes = (self.len as u32).to_ne_bytes();
        self.as_bytes_mut()[0..4].copy_from_slice(&bytes);
    }
}

pub(crate) fn build_add_addr_msg(family: u8, addr: &[u8], prefixlen: u8) -> NetlinkBuf {
    let flags = NLM_F_REQUEST | NLM_F_ACK | NLM_F_CREATE | NLM_F_REPLACE;
    let mut buf = NetlinkBuf::new(RTM_NEWADDR, flags, 1);
    let is_v6 = family == libc::AF_INET6 as u8;
    buf.push_struct(&IfAddrMsg {
        ifa_family: family,
        ifa_prefixlen: prefixlen,
        ifa_flags: if is_v6 { IFA_F_NODAD } else { 0 },
        ifa_scope: if is_v6 { RT_SCOPE_UNIVERSE } else { RT_SCOPE_HOST },
        ifa_index: LO_IFINDEX,
    });
    buf.push_rta(IFA_LOCAL, addr);
    buf.push_rta(IFA_ADDRESS, addr);
    buf
}

pub(crate) fn build_route_msg(nlmsg_type: u16, family: u8, prefsrc: Option<&[u8]>) -> NetlinkBuf {
    let mut flags = NLM_F_REQUEST | NLM_F_ACK;
    if nlmsg_type == RTM_NEWROUTE {
        flags |= NLM_F_CREATE | NLM_F_REPLACE;
    }
    let mut buf = NetlinkBuf::new(nlmsg_type, flags, 2);
    let is_v6 = family == libc::AF_INET6 as u8;
    buf.push_struct(&RtMsg {
        rtm_family: family,
        rtm_dst_len: 0,
        rtm_src_len: 0,
        rtm_tos: 0,
        rtm_table: RT_TABLE_MAIN,
        rtm_protocol: RTPROT_BOOT,
        // CRITICAL (Stage 0 live-verified): IPv6 RTN_LOCAL ::/0 MUST use RT_SCOPE_UNIVERSE (0);
        // RT_SCOPE_HOST fails with -EINVAL on GKI kernels!
        rtm_scope: if is_v6 { RT_SCOPE_UNIVERSE } else { RT_SCOPE_HOST },
        rtm_type: RTN_LOCAL,
        rtm_flags: 0,
    });
    buf.push_rta(RTA_OIF, &LO_IFINDEX.to_ne_bytes());
    if let Some(src) = prefsrc {
        buf.push_rta(RTA_PREFSRC, src);
    }
    buf
}

fn send_netlink_route(req: &NetlinkBuf) -> Result<i32, String> {
    assert_not_host_netns()?;
    // SAFETY: `socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE)` takes scalar constants.
    let raw_fd = unsafe {
        libc::socket(
            libc::AF_NETLINK,
            libc::SOCK_RAW | libc::SOCK_CLOEXEC,
            libc::NETLINK_ROUTE,
        )
    };
    if raw_fd < 0 {
        return Err(format!("socket(AF_NETLINK) failed: {}", io::Error::last_os_error()));
    }
    // SAFETY: `raw_fd >= 0` is a newly created exclusively owned socket FD.
    let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    // SAFETY: `libc::sockaddr_nl` is a C POD struct where all-zeroes is valid.
    let mut sa: libc::sockaddr_nl = unsafe { MaybeUninit::zeroed().assume_init() };
    sa.nl_family = libc::AF_NETLINK as _;

    // SAFETY: `fd` is valid and `sa` has exact size `size_of::<sockaddr_nl>()`.
    if unsafe {
        libc::bind(
            fd.as_raw_fd(),
            (&sa as *const libc::sockaddr_nl).cast::<libc::sockaddr>(),
            size_of::<libc::sockaddr_nl>() as libc::socklen_t,
        )
    } != 0
    {
        return Err(format!("bind(AF_NETLINK) failed: {}", io::Error::last_os_error()));
    }

    let payload = req.as_bytes();
    let mut iov = libc::iovec {
        iov_base: payload.as_ptr() as *mut libc::c_void,
        iov_len: payload.len(),
    };
    // SAFETY: `libc::msghdr` is a C POD struct where all-zeroes is valid.
    let mut msg: libc::msghdr = unsafe { MaybeUninit::zeroed().assume_init() };
    msg.msg_name = (&mut sa as *mut libc::sockaddr_nl).cast::<libc::c_void>();
    msg.msg_namelen = size_of::<libc::sockaddr_nl>() as libc::socklen_t;
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1 as _;

    loop {
        // SAFETY: `fd` is valid and `msg`/`iov`/`sa`/`payload` remain live during `sendmsg`.
        let rc = unsafe { libc::sendmsg(fd.as_raw_fd(), &msg, 0) };
        if rc >= 0 {
            break;
        }
        let err = io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::EINTR) {
            return Err(format!("sendmsg(NETLINK_ROUTE) failed: {err}"));
        }
    }

    let mut reply_words = [0u32; 1024];
    let n = loop {
        // SAFETY: `reply_words` is 4096 writable bytes; `recv` bounds writes to that length.
        let rc = unsafe {
            libc::recv(
                fd.as_raw_fd(),
                reply_words.as_mut_ptr().cast::<libc::c_void>(),
                size_of::<[u32; 1024]>(),
                0,
            )
        };
        if rc >= 0 {
            break rc;
        }
        let err = io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::EINTR) {
            return Err(format!("recv(NETLINK_ROUTE) short/err: {err}"));
        }
    };
    if n < size_of::<NlMsgHdr>() as isize {
        return Err(format!("recv(NETLINK_ROUTE) short reply: {n} bytes"));
    }
    // SAFETY: `reply_words` is 4-byte aligned and `n >= size_of::<NlMsgHdr>()`.
    let rb = unsafe { std::slice::from_raw_parts(reply_words.as_ptr().cast::<u8>(), n as usize) };
    let nlmsg_type = u16::from_ne_bytes([rb[4], rb[5]]);
    if nlmsg_type == NLMSG_ERROR && rb.len() >= size_of::<NlMsgHdr>() + 4 {
        return Ok(i32::from_ne_bytes([rb[16], rb[17], rb[18], rb[19]]));
    }
    Ok(0)
}

/// Bring `lo` UP (`IFF_UP | IFF_RUNNING`) inside the current isolated NetNS.
pub(crate) fn bring_up_lo() -> Result<(), String> {
    assert_not_host_netns()?;
    // SAFETY: `socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0)` takes scalar constants only.
    let raw_fd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) };
    if raw_fd < 0 {
        return Err(format!("socket(AF_INET) for bring_up_lo failed: {}", io::Error::last_os_error()));
    }
    // SAFETY: `raw_fd >= 0` is a newly created exclusively owned socket FD.
    let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    let mut ifr = IfReqFlags {
        ifr_name: [0; 16],
        ifr_flags: 0,
        _pad: [0; 22],
    };
    ifr.ifr_name[0] = b'l' as libc::c_char;
    ifr.ifr_name[1] = b'o' as libc::c_char;

    // SAFETY: `fd` is an open `AF_INET` socket and `ifr` matches Linux `struct ifreq`.
    let rc = unsafe {
        if libc::ioctl(fd.as_raw_fd(), SIOCGIFFLAGS as _, &mut ifr) != 0 {
            -1
        } else {
            ifr.ifr_flags |= IFF_UP | IFF_RUNNING;
            libc::ioctl(fd.as_raw_fd(), SIOCSIFFLAGS as _, &mut ifr)
        }
    };
    if rc != 0 {
        return Err(format!("SIOCSIFFLAGS(lo, IFF_UP) failed: {}", io::Error::last_os_error()));
    }
    Ok(())
}

/// Add `10.88.0.2/32` (`RT_SCOPE_HOST`) to `lo` (`ifindex = 1`).
pub(crate) fn add_lo_ipv4(addr: [u8; 4]) -> Result<(), String> {
    let rc = send_netlink_route(&build_add_addr_msg(libc::AF_INET as u8, &addr, 32))?;
    if rc == 0 || rc == -libc::EEXIST {
        Ok(())
    } else {
        Err(format!("RTM_NEWADDR IPv4 on lo failed: {} ({rc})", io::Error::from_raw_os_error(-rc)))
    }
}

/// Add `fd88:ae61::2/128` (`IFA_F_NODAD`, `RT_SCOPE_UNIVERSE`) to `lo` (`ifindex = 1`).
pub(crate) fn add_lo_ipv6(addr: [u8; 16]) -> Result<(), String> {
    let rc = send_netlink_route(&build_add_addr_msg(libc::AF_INET6 as u8, &addr, 128))?;
    if rc == 0 || rc == -libc::EEXIST {
        Ok(())
    } else {
        Err(format!("RTM_NEWADDR IPv6 on lo failed: {} ({rc})", io::Error::from_raw_os_error(-rc)))
    }
}

/// Install `RTN_LOCAL 0.0.0.0/0 dev lo RTA_PREFSRC=<prefsrc>` (`RT_SCOPE_HOST`, `RT_TABLE_MAIN`).
pub(crate) fn add_ipv4_anyip_route(prefsrc: [u8; 4]) -> Result<(), String> {
    let rc = send_netlink_route(&build_route_msg(RTM_NEWROUTE, libc::AF_INET as u8, Some(&prefsrc)))?;
    if rc == 0 || rc == -libc::EEXIST {
        Ok(())
    } else {
        Err(format!("RTM_NEWROUTE IPv4 AnyIP-lo failed: {} ({rc})", io::Error::from_raw_os_error(-rc)))
    }
}

/// Live-toggle IPv6 AnyIP-`lo` route (`RTN_LOCAL ::/0 dev lo RTA_PREFSRC=fd88:ae61::2`,
/// `rtm_scope = RT_SCOPE_UNIVERSE`). Falls back to omitting `RTA_PREFSRC` if rejected with `-EINVAL`.
pub(crate) fn set_ipv6_anyip_route(enabled: bool) -> Result<(), String> {
    let nltype = if enabled { RTM_NEWROUTE } else { RTM_DELROUTE };
    let rc = send_netlink_route(&build_route_msg(nltype, libc::AF_INET6 as u8, Some(&TUN_GUEST_IPV6)))?;
    if enabled {
        if rc == 0 || rc == -libc::EEXIST {
            return Ok(());
        }
        if rc == -libc::EINVAL {
            let rc2 = send_netlink_route(&build_route_msg(RTM_NEWROUTE, libc::AF_INET6 as u8, None))?;
            if rc2 == 0 || rc2 == -libc::EEXIST {
                return Ok(());
            }
            return Err(format!("RTM_NEWROUTE IPv6 AnyIP-lo fallback failed: {rc2}"));
        }
        Err(format!("RTM_NEWROUTE IPv6 AnyIP-lo failed: {} ({rc})", io::Error::from_raw_os_error(-rc)))
    } else {
        if rc == 0 || rc == -libc::ESRCH || rc == -libc::ENOENT {
            return Ok(());
        }
        let rc2 = send_netlink_route(&build_route_msg(RTM_DELROUTE, libc::AF_INET6 as u8, None))?;
        if rc2 == 0 || rc2 == -libc::ESRCH || rc2 == -libc::ENOENT {
            Ok(())
        } else {
            Err(format!("RTM_DELROUTE IPv6 AnyIP-lo failed: {} ({rc2})", io::Error::from_raw_os_error(-rc2)))
        }
    }
}
