//! Linux `/dev/tun` `aegis0` ioctl setup & authenticated App `0700` `AF_UNIX` net relay handshake.

use std::fs::{self, File};
use std::io::{Read, Write};
use std::os::unix::io::{AsRawFd, BorrowedFd, FromRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::time::Duration;

use crate::sys::{open_cloexec, write_fd};
use crate::unix_util::{constant_time_eq_bytes, verify_peer_uid, volatile_zeroize_bytes};

use super::{
    NetRelayConfig, RELAY_HANDSHAKE_TIMEOUT_SECS, RELAY_STATUS_CONNECT_ERR, RELAY_STATUS_OK,
    RELAY_STATUS_SSRF_BLOCKED, TUN_GUEST_IP, TUN_GW_IP, TUN_MTU,
};

const TUNSETIFF: libc::c_ulong = 0x4004_54ca;
const IFF_TUN: libc::c_short = 0x0001;
const IFF_NO_PI: libc::c_short = 0x1000;
const SIOCSIFFLAGS: libc::c_ulong = 0x8914;
const SIOCSIFADDR: libc::c_ulong = 0x8916;
const SIOCSIFNETMASK: libc::c_ulong = 0x891c;
const SIOCSIFMTU: libc::c_ulong = 0x8922;
const SIOCADDRT: libc::c_ulong = 0x890b;
const IFF_UP: libc::c_short = 0x1;
const IFF_RUNNING: libc::c_short = 0x40;
const RTF_UP: libc::c_ushort = 0x0001;
const RTF_GATEWAY: libc::c_ushort = 0x0002;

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

#[repr(C)]
struct IfReqAddr {
    ifr_name: [libc::c_char; 16],
    ifr_addr: libc::sockaddr_in,
    _pad: [u8; 8],
}

impl IfReqAddr {
    fn new_v4(name: &[u8], ip: [u8; 4]) -> Self {
        let mut ifr_name = [0 as libc::c_char; 16];
        fill_ifname(&mut ifr_name, name);
        Self {
            ifr_name,
            ifr_addr: sockaddr_in_v4(ip),
            _pad: [0; 8],
        }
    }
}

#[repr(C)]
struct IfReqMtu {
    ifr_name: [libc::c_char; 16],
    ifr_mtu: libc::c_int,
    _pad: [u8; 20],
}

impl IfReqMtu {
    const fn zeroed() -> Self {
        Self {
            ifr_name: [0; 16],
            ifr_mtu: 0,
            _pad: [0; 20],
        }
    }
}

#[repr(C)]
struct RtEntry {
    rt_pad1: libc::c_ulong,
    rt_dst: libc::sockaddr,
    rt_gateway: libc::sockaddr,
    rt_genmask: libc::sockaddr,
    rt_flags: libc::c_ushort,
    rt_pad2: libc::c_short,
    rt_pad3: libc::c_ulong,
    rt_tos: libc::c_uchar,
    rt_class: libc::c_uchar,
    rt_pad4: [libc::c_short; 3],
    rt_metric: libc::c_short,
    rt_dev: *mut libc::c_char,
    rt_mtu: libc::c_ulong,
    rt_window: libc::c_ulong,
    rt_irtt: libc::c_ushort,
}

fn fill_ifname(dst: &mut [libc::c_char; 16], name: &[u8]) {
    for (i, b) in name.iter().take(15).enumerate() {
        dst[i] = *b as libc::c_char;
    }
}

fn sockaddr_in_v4(ip: [u8; 4]) -> libc::sockaddr_in {
    // SAFETY: `libc::sockaddr_in` is a C POD struct whose all-zero bit pattern is valid.
    let mut sa: libc::sockaddr_in = unsafe { std::mem::zeroed() };
    sa.sin_family = libc::AF_INET as _;
    sa.sin_port = 0;
    sa.sin_addr = libc::in_addr {
        s_addr: u32::from_ne_bytes(ip),
    };
    sa
}

/// Create and configure `aegis0` (`10.88.0.2/24`, MTU 1500, default gw `10.88.0.1`) inside the
/// CALLER's current `CLONE_NEWNET` via pure kernel ioctls (zero external `ip` binary!).
pub fn create_netns_tun_aegis0() -> Result<File, String> {
    let (tun_path, tun_c) = if Path::new("/dev/tun").exists() {
        ("/dev/tun", c"/dev/tun")
    } else if Path::new("/dev/net/tun").exists() {
        ("/dev/net/tun", c"/dev/net/tun")
    } else {
        return Err("/dev/tun not present on this kernel".into());
    };
    let tun_fd = open_cloexec(tun_c, libc::O_RDWR | libc::O_NONBLOCK, 0)
        .map_err(|e| format!("open({tun_path}) failed: {e}"))?;
    let tun_file = File::from(tun_fd);

    let mut ifr_tun = IfReqFlags::zeroed();
    fill_ifname(&mut ifr_tun.ifr_name, b"aegis0");
    ifr_tun.ifr_flags = IFF_TUN | IFF_NO_PI;
    // SAFETY: `tun_file` is an open `/dev/tun` FD and `ifr_tun` is an initialized `#[repr(C)]`
    // struct matching Linux's `struct ifreq` layout for `TUNSETIFF`.
    if unsafe { libc::ioctl(tun_file.as_raw_fd(), TUNSETIFF as _, &mut ifr_tun) } != 0 {
        return Err(format!(
            "ioctl(TUNSETIFF, aegis0) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // SAFETY: `socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0)` takes scalar constants only.
    let sfd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) };
    if sfd < 0 {
        return Err(format!(
            "socket(AF_INET) for aegis0 config failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: `libc::socket` succeeded and returned a newly created, exclusively owned FD.
    let sock_guard = unsafe { OwnedFd::from_raw_fd(sfd) };
    let sf = sock_guard.as_raw_fd();

    // 1. Set IPv4 address 10.88.0.2
    let mut ifr_addr = IfReqAddr::new_v4(b"aegis0", TUN_GUEST_IP);
    // SAFETY: `sf` is a valid `AF_INET` socket FD and `ifr_addr` matches Linux's `struct ifreq`.
    if unsafe { libc::ioctl(sf, SIOCSIFADDR as _, &mut ifr_addr) } != 0 {
        return Err(format!(
            "SIOCSIFADDR(aegis0) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // 2. Set netmask 255.255.255.0
    let mut ifr_mask = IfReqAddr::new_v4(b"aegis0", [255, 255, 255, 0]);
    // SAFETY: `sf` is a valid `AF_INET` socket FD and `ifr_mask` matches Linux's `struct ifreq`.
    if unsafe { libc::ioctl(sf, SIOCSIFNETMASK as _, &mut ifr_mask) } != 0 {
        return Err(format!(
            "SIOCSIFNETMASK(aegis0) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // 3. Set MTU 1500
    let mut ifr_mtu = IfReqMtu::zeroed();
    fill_ifname(&mut ifr_mtu.ifr_name, b"aegis0");
    ifr_mtu.ifr_mtu = TUN_MTU as libc::c_int;
    // SAFETY: `sf` is a valid `AF_INET` socket FD and `ifr_mtu` matches Linux's `struct ifreq`.
    let _ = unsafe { libc::ioctl(sf, SIOCSIFMTU as _, &mut ifr_mtu) };

    // 4. Disable IPv6 on aegis0 before bringing link up (prevents unsolicited IPv6 RS packets!)
    let _ = fs::write("/proc/sys/net/ipv6/conf/aegis0/disable_ipv6", "1");

    // 5. Bring link UP
    let mut ifr_up = IfReqFlags::zeroed();
    fill_ifname(&mut ifr_up.ifr_name, b"aegis0");
    ifr_up.ifr_flags = IFF_UP | IFF_RUNNING;
    // SAFETY: `sf` is a valid `AF_INET` socket FD and `ifr_up` matches Linux's `struct ifreq`.
    if unsafe { libc::ioctl(sf, SIOCSIFFLAGS as _, &mut ifr_up) } != 0 {
        return Err(format!(
            "SIOCSIFFLAGS(aegis0, UP) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // 6. Add IPv4 default route 0.0.0.0/0 via 10.88.0.1 dev aegis0
    let mut dev_name = *b"aegis0\0";
    // SAFETY: `RtEntry` is a `#[repr(C)]` kernel route struct where all-zero bytes are valid.
    let mut rt: RtEntry = unsafe { std::mem::zeroed() };
    let dst_in = sockaddr_in_v4([0, 0, 0, 0]);
    let mask_in = sockaddr_in_v4([0, 0, 0, 0]);
    let gw_in = sockaddr_in_v4(TUN_GW_IP);
    const {
        assert!(std::mem::size_of::<libc::sockaddr_in>() == std::mem::size_of::<libc::sockaddr>());
    }
    // SAFETY: Compile-time assertion guarantees `sockaddr_in` and `sockaddr` have identical byte
    // sizes and all three source/destination stack locals are non-overlapping.
    unsafe {
        std::ptr::copy_nonoverlapping(
            &dst_in as *const libc::sockaddr_in as *const u8,
            &mut rt.rt_dst as *mut libc::sockaddr as *mut u8,
            std::mem::size_of::<libc::sockaddr>(),
        );
        std::ptr::copy_nonoverlapping(
            &mask_in as *const libc::sockaddr_in as *const u8,
            &mut rt.rt_genmask as *mut libc::sockaddr as *mut u8,
            std::mem::size_of::<libc::sockaddr>(),
        );
        std::ptr::copy_nonoverlapping(
            &gw_in as *const libc::sockaddr_in as *const u8,
            &mut rt.rt_gateway as *mut libc::sockaddr as *mut u8,
            std::mem::size_of::<libc::sockaddr>(),
        );
    }
    rt.rt_flags = RTF_UP | RTF_GATEWAY;
    rt.rt_dev = dev_name.as_mut_ptr() as *mut libc::c_char;
    // SAFETY: `sf` is a valid `AF_INET` socket FD, `rt` matches Linux's `struct rtentry` layout,
    // and `rt.rt_dev` points to the live NUL-terminated `dev_name` buffer for this ioctl.
    if unsafe { libc::ioctl(sf, SIOCADDRT as _, &mut rt) } != 0 {
        return Err(format!(
            "SIOCADDRT(default gw 10.88.0.1) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    Ok(tun_file)
}

pub(super) fn write_tun_raw(tun_fd: BorrowedFd<'_>, pkt: &[u8]) {
    if !pkt.is_empty() {
        let _ = write_fd(tun_fd, pkt);
    }
}

/// Connect inward to App's `0700` `net_relay.sock`, verify `SO_PEERCRED == expected_app_uid`,
/// perform mutual 256-bit Keystore token handshake, and open a TCP or UDP relay session!
pub(super) fn open_app_relay_session(
    cfg: &NetRelayConfig,
    op: u8,
    inst_id: u32,
    dst_ip: [u8; 4],
    dst_port: u16,
) -> Result<UnixStream, u8> {
    let mut stream = UnixStream::connect(&cfg.sock_path).map_err(|_| RELAY_STATUS_CONNECT_ERR)?;
    if verify_peer_uid(stream.as_raw_fd(), cfg.expected_app_uid).is_err() {
        return Err(RELAY_STATUS_SSRF_BLOCKED);
    }
    let _ = stream.set_read_timeout(Some(Duration::from_secs(RELAY_HANDSHAKE_TIMEOUT_SECS)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    let tok_bytes = cfg.token.as_bytes();
    if tok_bytes.len() != 64 {
        return Err(RELAY_STATUS_CONNECT_ERR);
    }
    // 1. Send 64-byte token + 11-byte command header in one write
    let mut init = [0u8; 75];
    init[..64].copy_from_slice(tok_bytes);
    init[64] = op;
    init[65..69].copy_from_slice(&inst_id.to_be_bytes());
    init[69..73].copy_from_slice(&dst_ip);
    init[73..75].copy_from_slice(&dst_port.to_be_bytes());
    let write_ok = stream.write_all(&init).is_ok();
    volatile_zeroize_bytes(&mut init);
    if !write_ok {
        return Err(RELAY_STATUS_CONNECT_ERR);
    }

    // 2. Receive mutual 64-byte token echo + 1-byte status
    let mut reply = [0u8; 65];
    if stream.read_exact(&mut reply).is_err() {
        volatile_zeroize_bytes(&mut reply);
        return Err(RELAY_STATUS_CONNECT_ERR);
    }
    let tok_ok = constant_time_eq_bytes(&reply[..64], tok_bytes);
    let status = reply[64];
    volatile_zeroize_bytes(&mut reply);
    if !tok_ok {
        return Err(RELAY_STATUS_SSRF_BLOCKED);
    }
    if status != RELAY_STATUS_OK {
        return Err(status);
    }
    let _ = stream.set_read_timeout(None);
    let _ = stream.set_write_timeout(None);
    let _ = stream.set_nonblocking(true);
    Ok(stream)
}
