//! M5a (v1.2a): Pure-Rust `smoltcp` Transparent `aegis0` TUN Engine inside Private `CLONE_NEWNET`.
//!
//! Architecture & Security Invariants:
//! 1. **Zero `iptables`, zero `pasta`/`passt`, zero `USER_NS`, zero loopback UDP sockets**:
//!    `aegis0` (`10.88.0.2/24`, gw `10.88.0.1`, MTU 1500) lives strictly inside the container/Pod's
//!    private `CLONE_NEWNET` and is destroyed automatically by the kernel when `tun_fd` closes.
//! 2. **App-UID `VpnService` Transparency**: every outbound TCP & UDP session connects inward to
//!    the unprivileged Android App's `0700` `AF_UNIX` `net_relay.sock` (mode `0600`, `SO_PEERCRED == app_uid`,
//!    mutual 256-bit Keystore token auth), so `netd` routes traffic seamlessly through Android's
//!    active network / `VpnService` (`uidrange 10xxx`).
//! 3. **Bounded Memory, Sockets & Zero Idle Wakeups**:
//!    - Max 64 concurrent `smoltcp` TCP sockets (32 KiB RX + 32 KiB TX each -> <= 4 MiB worst-case).
//!    - Max 64 concurrent UDP NAT sessions (60s LRU eviction).
//!    - `poll(..., -1)` sleeps at 0% CPU whenever no tunnel or UDP session is active.
//! 4. **Authentic `ECONNREFUSED` on Anti-SSRF / Refusal**:
//!    Initial TCP SYN packets are held until App confirms `0x00 OK`; if App rejects (anti-SSRF /
//!    quota / connect error), we synthesize a valid IPv4 TCP `RST+ACK` back into `aegis0`.

use smoltcp::iface::{Config, Interface, SocketHandle, SocketSet};
use smoltcp::phy::{Device, DeviceCapabilities, Medium, RxToken, TxToken};
use smoltcp::socket::tcp::{self, State as TcpState};
use smoltcp::time::Instant as SmolInstant;
use smoltcp::wire::{HardwareAddress, IpAddress, IpCidr, IpListenEndpoint, Ipv4Address};
use std::collections::{HashMap, VecDeque};
use std::ffi::CString;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::os::unix::io::{AsRawFd, FromRawFd, RawFd};
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use crate::container::{verify_peer_uid, zeroize_string};

pub const TUN_GUEST_IP: [u8; 4] = [10, 88, 0, 2];
pub const TUN_GW_IP: [u8; 4] = [10, 88, 0, 1];
pub const TUN_MTU: usize = 1500;

const MAX_TUN_TCP_SOCKETS: usize = 64;
const MAX_TUN_UDP_SESSIONS: usize = 64;
const MAX_PENDING_CONNECTS: usize = 64;
const MAX_UDP_BUFFERED_PKTS: usize = 4;
const TCP_RING_BYTES: usize = 32 * 1024;
const TCP_IDLE_TIMEOUT_SECS: u64 = 120;
const UDP_IDLE_TIMEOUT_SECS: u64 = 60;
const RELAY_HANDSHAKE_TIMEOUT_SECS: u64 = 10;

pub const RELAY_OP_TCP_OPEN: u8 = 0x01;
pub const RELAY_OP_UDP_SESSION: u8 = 0x02;
pub const RELAY_STATUS_OK: u8 = 0x00;
pub const RELAY_STATUS_SSRF_BLOCKED: u8 = 0x01;
pub const RELAY_STATUS_QUOTA_EXCEEDED: u8 = 0x02;
pub const RELAY_STATUS_CONNECT_ERR: u8 = 0x03;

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

#[repr(C)]
struct IfReqAddr {
    ifr_name: [libc::c_char; 16],
    ifr_addr: libc::sockaddr_in,
    _pad: [u8; 8],
}

#[repr(C)]
struct IfReqMtu {
    ifr_name: [libc::c_char; 16],
    ifr_mtu: libc::c_int,
    _pad: [u8; 20],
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

fn fill_ifname(dst: &mut [libc::c_char; 16], name: &[u8]) {
    for (i, b) in name.iter().take(15).enumerate() {
        dst[i] = *b as libc::c_char;
    }
}

fn sockaddr_in_v4(ip: [u8; 4]) -> libc::sockaddr_in {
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
    let tun_path = if Path::new("/dev/tun").exists() {
        "/dev/tun"
    } else if Path::new("/dev/net/tun").exists() {
        "/dev/net/tun"
    } else {
        return Err("/dev/tun not present on this kernel".into());
    };
    let tun_c = CString::new(tun_path).unwrap();
    let tfd = unsafe {
        libc::open(
            tun_c.as_ptr(),
            libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC,
        )
    };
    if tfd < 0 {
        return Err(format!(
            "open({tun_path}) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let tun_file = unsafe { File::from_raw_fd(tfd) };

    let mut ifr_tun: IfReqFlags = unsafe { std::mem::zeroed() };
    fill_ifname(&mut ifr_tun.ifr_name, b"aegis0");
    ifr_tun.ifr_flags = IFF_TUN | IFF_NO_PI;
    if unsafe { libc::ioctl(tun_file.as_raw_fd(), TUNSETIFF as _, &mut ifr_tun) } != 0 {
        return Err(format!(
            "ioctl(TUNSETIFF, aegis0) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    let sfd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) };
    if sfd < 0 {
        return Err(format!(
            "socket(AF_INET) for aegis0 config failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let sock_guard = unsafe { File::from_raw_fd(sfd) };
    let sf = sock_guard.as_raw_fd();

    // 1. Set IPv4 address 10.88.0.2
    let mut ifr_addr: IfReqAddr = unsafe { std::mem::zeroed() };
    fill_ifname(&mut ifr_addr.ifr_name, b"aegis0");
    ifr_addr.ifr_addr = sockaddr_in_v4(TUN_GUEST_IP);
    if unsafe { libc::ioctl(sf, SIOCSIFADDR as _, &mut ifr_addr) } != 0 {
        return Err(format!(
            "SIOCSIFADDR(aegis0) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // 2. Set netmask 255.255.255.0
    let mut ifr_mask: IfReqAddr = unsafe { std::mem::zeroed() };
    fill_ifname(&mut ifr_mask.ifr_name, b"aegis0");
    ifr_mask.ifr_addr = sockaddr_in_v4([255, 255, 255, 0]);
    if unsafe { libc::ioctl(sf, SIOCSIFNETMASK as _, &mut ifr_mask) } != 0 {
        return Err(format!(
            "SIOCSIFNETMASK(aegis0) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // 3. Set MTU 1500
    let mut ifr_mtu: IfReqMtu = unsafe { std::mem::zeroed() };
    fill_ifname(&mut ifr_mtu.ifr_name, b"aegis0");
    ifr_mtu.ifr_mtu = TUN_MTU as libc::c_int;
    let _ = unsafe { libc::ioctl(sf, SIOCSIFMTU as _, &mut ifr_mtu) };

    // 4. Disable IPv6 on aegis0 before bringing link up (prevents unsolicited IPv6 RS packets!)
    let _ = fs::write("/proc/sys/net/ipv6/conf/aegis0/disable_ipv6", "1");

    // 5. Bring link UP
    let mut ifr_up: IfReqFlags = unsafe { std::mem::zeroed() };
    fill_ifname(&mut ifr_up.ifr_name, b"aegis0");
    ifr_up.ifr_flags = IFF_UP | IFF_RUNNING;
    if unsafe { libc::ioctl(sf, SIOCSIFFLAGS as _, &mut ifr_up) } != 0 {
        return Err(format!(
            "SIOCSIFFLAGS(aegis0, UP) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // 6. Add IPv4 default route 0.0.0.0/0 via 10.88.0.1 dev aegis0
    let mut dev_name = *b"aegis0\0";
    let mut rt: RtEntry = unsafe { std::mem::zeroed() };
    let dst_in = sockaddr_in_v4([0, 0, 0, 0]);
    let mask_in = sockaddr_in_v4([0, 0, 0, 0]);
    let gw_in = sockaddr_in_v4(TUN_GW_IP);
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
    if unsafe { libc::ioctl(sf, SIOCADDRT as _, &mut rt) } != 0 {
        return Err(format!(
            "SIOCADDRT(default gw 10.88.0.1) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    Ok(tun_file)
}

/// Defense-in-depth anti-SSRF IPv4 filter right inside `aegisd` (mirrored by App `AegisNetRelay.kt`
/// which also checks all dynamic local Android `NetworkInterface` IPs!).
pub fn is_disallowed_tun_ipv4(ip: [u8; 4]) -> bool {
    let [b0, b1, b2, b3] = ip;
    if b0 == 0 || b0 == 127 {
        return true; // 0.0.0.0/8 unspecified, 127.0.0.0/8 loopback
    }
    if b0 == 169 && b1 == 254 {
        return true; // 169.254.0.0/16 link-local / cloud metadata
    }
    if (b0 & 0xF0) == 0xE0 {
        return true; // 224.0.0.0/4 multicast
    }
    if b0 >= 240 {
        return true; // 240.0.0.0/4 reserved & 255.255.255.255 broadcast
    }
    if b0 == 10 && b1 == 88 && b2 == 0 {
        return true; // 10.88.0.0/24 internal AegisBox TUN subnet
    }
    if b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255 {
        return true;
    }
    false
}

/// RFC 1071 ones'-complement internet checksum.
fn internet_checksum(data: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    let mut i = 0;
    while i + 1 < data.len() {
        sum += u16::from_be_bytes([data[i], data[i + 1]]) as u32;
        i += 2;
    }
    if i < data.len() {
        sum += (data[i] as u32) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    !(sum as u16)
}

fn transport_checksum(src: [u8; 4], dst: [u8; 4], proto: u8, payload: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    sum += u16::from_be_bytes([src[0], src[1]]) as u32;
    sum += u16::from_be_bytes([src[2], src[3]]) as u32;
    sum += u16::from_be_bytes([dst[0], dst[1]]) as u32;
    sum += u16::from_be_bytes([dst[2], dst[3]]) as u32;
    sum += proto as u32;
    sum += payload.len() as u32;
    let mut i = 0;
    while i + 1 < payload.len() {
        sum += u16::from_be_bytes([payload[i], payload[i + 1]]) as u32;
        i += 2;
    }
    if i < payload.len() {
        sum += (payload[i] as u32) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    let res = !(sum as u16);
    if proto == 17 && res == 0 {
        0xFFFF
    } else {
        res
    }
}

/// Build an authentic IPv4 TCP RST+ACK packet replying to an outbound SYN so the guest immediately
/// receives `ECONNREFUSED` when App anti-SSRF or upstream rejects the connection!
pub fn build_ipv4_tcp_rst(
    remote_ip: [u8; 4],
    remote_port: u16,
    guest_ip: [u8; 4],
    guest_port: u16,
    syn_seq: u32,
) -> Vec<u8> {
    let mut pkt = vec![0u8; 40];
    // IPv4 header (20 bytes)
    pkt[0] = 0x45;
    pkt[2..4].copy_from_slice(&40u16.to_be_bytes());
    pkt[6] = 0x40; // DF
    pkt[8] = 64;   // TTL
    pkt[9] = 6;    // TCP
    pkt[12..16].copy_from_slice(&remote_ip);
    pkt[16..20].copy_from_slice(&guest_ip);
    let ip_cksum = internet_checksum(&pkt[..20]);
    pkt[10..12].copy_from_slice(&ip_cksum.to_be_bytes());

    // TCP header (20 bytes): RST (0x04) | ACK (0x10)
    pkt[20..22].copy_from_slice(&remote_port.to_be_bytes());
    pkt[22..24].copy_from_slice(&guest_port.to_be_bytes());
    pkt[24..28].copy_from_slice(&0u32.to_be_bytes());
    pkt[28..32].copy_from_slice(&syn_seq.wrapping_add(1).to_be_bytes());
    pkt[32] = 0x50; // data offset = 5 (20 bytes)
    pkt[33] = 0x14; // RST | ACK
    let tcp_cksum = transport_checksum(remote_ip, guest_ip, 6, &pkt[20..40]);
    pkt[36..38].copy_from_slice(&tcp_cksum.to_be_bytes());
    pkt
}

/// Build a valid IPv4 + UDP reply datagram from `(remote_ip:remote_port)` -> `(guest_ip:guest_port)`.
pub fn build_ipv4_udp_packet(
    remote_ip: [u8; 4],
    remote_port: u16,
    guest_ip: [u8; 4],
    guest_port: u16,
    payload: &[u8],
) -> Option<Vec<u8>> {
    let udp_len = 8usize.checked_add(payload.len())?;
    let total_len = 20usize.checked_add(udp_len)?;
    if total_len > 65535 {
        return None;
    }
    let mut pkt = vec![0u8; total_len];
    pkt[0] = 0x45;
    pkt[2..4].copy_from_slice(&(total_len as u16).to_be_bytes());
    pkt[6] = 0x40;
    pkt[8] = 64;
    pkt[9] = 17; // UDP
    pkt[12..16].copy_from_slice(&remote_ip);
    pkt[16..20].copy_from_slice(&guest_ip);
    let ip_cksum = internet_checksum(&pkt[..20]);
    pkt[10..12].copy_from_slice(&ip_cksum.to_be_bytes());

    pkt[20..22].copy_from_slice(&remote_port.to_be_bytes());
    pkt[22..24].copy_from_slice(&guest_port.to_be_bytes());
    pkt[24..26].copy_from_slice(&(udp_len as u16).to_be_bytes());
    pkt[28..].copy_from_slice(payload);
    let udp_cksum = transport_checksum(remote_ip, guest_ip, 17, &pkt[20..]);
    pkt[26..28].copy_from_slice(&udp_cksum.to_be_bytes());
    Some(pkt)
}

/// `smoltcp::phy::Device` backed by an in-memory RX queue (fed selectively by our IPv4 packet
/// classifier) and direct non-blocking writes into `tun_fd`!
struct TunSmolDevice {
    rx_queue: VecDeque<Vec<u8>>,
    tun_fd: RawFd,
}

impl TunSmolDevice {
    fn new(tun_fd: RawFd) -> Self {
        Self {
            rx_queue: VecDeque::with_capacity(64),
            tun_fd,
        }
    }

    fn enqueue_rx(&mut self, pkt: Vec<u8>) {
        if self.rx_queue.len() < 256 {
            self.rx_queue.push_back(pkt);
        }
    }

    fn enqueue_rx_force(&mut self, pkt: Vec<u8>) {
        self.rx_queue.push_back(pkt);
    }
}

struct TunRxToken(Vec<u8>);
impl RxToken for TunRxToken {
    fn consume<R, F>(self, f: F) -> R
    where
        F: FnOnce(&[u8]) -> R,
    {
        f(&self.0)
    }
}

struct TunTxToken {
    tun_fd: RawFd,
}
impl TxToken for TunTxToken {
    fn consume<R, F>(self, len: usize, f: F) -> R
    where
        F: FnOnce(&mut [u8]) -> R,
    {
        let mut buf = vec![0u8; len];
        let res = f(&mut buf);
        if !buf.is_empty() {
            unsafe {
                let _ = libc::write(
                    self.tun_fd,
                    buf.as_ptr() as *const libc::c_void,
                    buf.len(),
                );
            }
        }
        res
    }
}

impl Device for TunSmolDevice {
    type RxToken<'a> = TunRxToken where Self: 'a;
    type TxToken<'a> = TunTxToken where Self: 'a;

    fn receive(&mut self, _timestamp: SmolInstant) -> Option<(Self::RxToken<'_>, Self::TxToken<'_>)> {
        let pkt = self.rx_queue.pop_front()?;
        Some((TunRxToken(pkt), TunTxToken { tun_fd: self.tun_fd }))
    }

    fn transmit(&mut self, _timestamp: SmolInstant) -> Option<Self::TxToken<'_>> {
        Some(TunTxToken { tun_fd: self.tun_fd })
    }

    fn capabilities(&self) -> DeviceCapabilities {
        let mut caps = DeviceCapabilities::default();
        caps.medium = Medium::Ip;
        caps.max_transmission_unit = TUN_MTU;
        caps.max_burst_size = Some(64);
        caps
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
struct FlowKey {
    guest_port: u16,
    dst_ip: [u8; 4],
    dst_port: u16,
}

enum TcpTunnelState {
    Connecting {
        held_syn: Vec<u8>,
        syn_seq: u32,
        started_at: Instant,
    },
    Active {
        handle: SocketHandle,
        relay: UnixStream,
        to_relay: VecDeque<u8>,
        to_guest: VecDeque<u8>,
        relay_eof: bool,
        guest_eof_sent: bool,
        last_active: Instant,
    },
}

struct UdpSession {
    relay: Option<UnixStream>,
    pending_pkts: VecDeque<Vec<u8>>,
    to_relay: VecDeque<u8>,
    rx_buf: Vec<u8>,
    last_active: Instant,
}

enum ConnectOutcome {
    Tcp {
        key: FlowKey,
        res: Result<UnixStream, u8>,
    },
    Udp {
        key: FlowKey,
        res: Result<UnixStream, u8>,
    },
}

fn constant_time_eq_bytes(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn volatile_zeroize_bytes(buf: &mut [u8]) {
    for b in buf.iter_mut() {
        unsafe {
            std::ptr::write_volatile(b, 0);
        }
    }
    std::sync::atomic::compiler_fence(Ordering::SeqCst);
}

/// Connect inward to App's `0700` `net_relay.sock`, verify `SO_PEERCRED == expected_app_uid`,
/// perform mutual 256-bit Keystore token handshake, and open a TCP or UDP relay session!
fn open_app_relay_session(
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

fn write_tun_raw(tun_fd: RawFd, pkt: &[u8]) {
    if !pkt.is_empty() {
        unsafe {
            let _ = libc::write(tun_fd, pkt.as_ptr() as *const libc::c_void, pkt.len());
        }
    }
}

pub struct OciTunEngine {
    stop: Arc<AtomicBool>,
    wake_wr: Mutex<Option<File>>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl OciTunEngine {
    pub fn start(
        inst_id: u32,
        tun_file: File,
        relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    ) -> Result<Self, String> {
        let mut stop_pipe = [-1i32; 2];
        if unsafe { libc::pipe2(stop_pipe.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
            return Err(format!(
                "pipe2 for OciTunEngine stop wake failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        let stop_rd = unsafe { File::from_raw_fd(stop_pipe[0]) };
        let stop_wr = unsafe { File::from_raw_fd(stop_pipe[1]) };

        let mut evt_pipe = [-1i32; 2];
        if unsafe { libc::pipe2(evt_pipe.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
            return Err(format!(
                "pipe2 for OciTunEngine event wake failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        let evt_rd = unsafe { File::from_raw_fd(evt_pipe[0]) };
        let evt_wr = Arc::new(Mutex::new(unsafe { File::from_raw_fd(evt_pipe[1]) }));

        let stop = Arc::new(AtomicBool::new(false));
        let stop_bg = Arc::clone(&stop);

        let handle = thread::Builder::new()
            .name(format!("oci-tun-{inst_id}"))
            .spawn(move || {
                run_tun_event_loop(inst_id, tun_file, stop_rd, evt_rd, evt_wr, relay_cfg, stop_bg);
            })
            .map_err(|e| format!("spawn oci-tun thread failed: {e}"))?;

        Ok(Self {
            stop,
            wake_wr: Mutex::new(Some(stop_wr)),
            thread: Mutex::new(Some(handle)),
        })
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Ok(mut guard) = self.wake_wr.lock() {
            if let Some(mut wr) = guard.take() {
                let _ = wr.write_all(b"S");
                drop(wr);
            }
        }
        if let Ok(mut guard) = self.thread.lock() {
            if let Some(h) = guard.take() {
                let _ = h.join();
            }
        }
    }
}

impl Drop for OciTunEngine {
    fn drop(&mut self) {
        self.stop();
    }
}

fn signal_evt_pipe(evt_wr: &Arc<Mutex<File>>) {
    if let Ok(mut f) = evt_wr.lock() {
        let _ = f.write_all(b"E");
    }
}

fn drain_pipe(fd: RawFd) {
    let mut b = [0u8; 64];
    loop {
        let n = unsafe { libc::read(fd, b.as_mut_ptr() as *mut libc::c_void, b.len()) };
        if n <= 0 {
            break;
        }
    }
}

fn run_tun_event_loop(
    inst_id: u32,
    tun_file: File,
    stop_rd: File,
    evt_rd: File,
    evt_wr: Arc<Mutex<File>>,
    relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    stop: Arc<AtomicBool>,
) {
    let tun_fd = tun_file.as_raw_fd();
    let stop_fd = stop_rd.as_raw_fd();
    let evt_fd = evt_rd.as_raw_fd();

    let epoch = Instant::now();
    let smol_now = |t: Instant| -> SmolInstant {
        SmolInstant::from_millis(t.saturating_duration_since(epoch).as_millis() as i64)
    };

    let mut device = TunSmolDevice::new(tun_fd);
    let mut cfg = Config::new(HardwareAddress::Ip);
    cfg.random_seed = (std::process::id() as u64)
        .wrapping_mul(0x9E37_79B9_7F4A_7C15)
        ^ (inst_id as u64);
    let mut iface = Interface::new(cfg, &mut device, smol_now(Instant::now()));
    iface.update_ip_addrs(|addrs| {
        let _ = addrs.push(IpCidr::new(
            IpAddress::Ipv4(Ipv4Address::from(TUN_GW_IP)),
            24,
        ));
    });
    iface.set_any_ip(true);

    let mut sockets = SocketSet::new(vec![]);
    let mut tcp_tunnels: HashMap<FlowKey, TcpTunnelState> = HashMap::new();
    let mut udp_sessions: HashMap<FlowKey, UdpSession> = HashMap::new();
    let pending_connects = Arc::new(AtomicUsize::new(0));
    let (conn_tx, conn_rx) = mpsc::channel::<ConnectOutcome>();

    let mut pkt_buf = [0u8; 65536];
    let mut io_buf = [0u8; 16384];
    let mut pfds: Vec<libc::pollfd> = Vec::with_capacity(140);
    let mut tcp_poll_map: Vec<(FlowKey, usize)> = Vec::new();
    let mut udp_poll_map: Vec<(FlowKey, usize)> = Vec::new();

    while !stop.load(Ordering::Relaxed) {
        let now = Instant::now();
        let s_now = smol_now(now);

        // 1. Drain completed async connect outcomes from worker threads
        while let Ok(outcome) = conn_rx.try_recv() {
            match outcome {
                ConnectOutcome::Tcp { key, res } => {
                    let Some(state) = tcp_tunnels.remove(&key) else {
                        continue;
                    };
                    match (state, res) {
                        (TcpTunnelState::Connecting { held_syn, syn_seq, .. }, Ok(relay)) => {
                            let rx = tcp::SocketBuffer::new(vec![0u8; TCP_RING_BYTES]);
                            let tx = tcp::SocketBuffer::new(vec![0u8; TCP_RING_BYTES]);
                            let mut sock = tcp::Socket::new(rx, tx);
                            sock.set_keep_alive(Some(smoltcp::time::Duration::from_secs(30)));
                            let ep = IpListenEndpoint {
                                addr: Some(IpAddress::Ipv4(Ipv4Address::from(key.dst_ip))),
                                port: key.dst_port,
                            };
                            if sock.listen(ep).is_ok() {
                                let handle = sockets.add(sock);
                                // Force-enqueue held_syn (never dropped by 256-pkt cap) and IMMEDIATELY
                                // poll smoltcp so this listener binds strictly to `held_syn`'s guest_port!
                                device.enqueue_rx_force(held_syn);
                                let _ = iface.poll(s_now, &mut device, &mut sockets);
                                let bound = sockets.get::<tcp::Socket>(handle).state() != TcpState::Listen;
                                if bound {
                                    tcp_tunnels.insert(
                                        key,
                                        TcpTunnelState::Active {
                                            handle,
                                            relay,
                                            to_relay: VecDeque::new(),
                                            to_guest: VecDeque::new(),
                                            relay_eof: false,
                                            guest_eof_sent: false,
                                            last_active: now,
                                        },
                                    );
                                } else {
                                    sockets.get_mut::<tcp::Socket>(handle).abort();
                                    sockets.remove(handle);
                                    let rst = build_ipv4_tcp_rst(
                                        key.dst_ip,
                                        key.dst_port,
                                        TUN_GUEST_IP,
                                        key.guest_port,
                                        syn_seq,
                                    );
                                    write_tun_raw(tun_fd, &rst);
                                }
                            } else {
                                let rst = build_ipv4_tcp_rst(
                                    key.dst_ip,
                                    key.dst_port,
                                    TUN_GUEST_IP,
                                    key.guest_port,
                                    syn_seq,
                                );
                                write_tun_raw(tun_fd, &rst);
                            }
                        }
                        (TcpTunnelState::Connecting { syn_seq, .. }, Err(code)) => {
                            if code == RELAY_STATUS_QUOTA_EXCEEDED {
                                eprintln!(
                                    "[aegisd] oci-tun-{inst_id}: App net_relay quota exceeded for {}:{}",
                                    Ipv4Address::from(key.dst_ip),
                                    key.dst_port
                                );
                            }
                            let rst = build_ipv4_tcp_rst(
                                key.dst_ip,
                                key.dst_port,
                                TUN_GUEST_IP,
                                key.guest_port,
                                syn_seq,
                            );
                            write_tun_raw(tun_fd, &rst);
                        }
                        _ => {}
                    }
                }
                ConnectOutcome::Udp { key, res } => {
                    if let Some(sess) = udp_sessions.get_mut(&key) {
                        match res {
                            Ok(relay) => {
                                while let Some(dgram) = sess.pending_pkts.pop_front() {
                                    let l = (dgram.len() as u16).to_be_bytes();
                                    sess.to_relay.extend(l);
                                    sess.to_relay.extend(dgram);
                                }
                                sess.relay = Some(relay);
                                sess.last_active = now;
                            }
                            Err(_) => {
                                udp_sessions.remove(&key);
                            }
                        }
                    }
                }
            }
        }

        // 2. Drive smoltcp ingress/egress & pump TCP buffers
        let _ = iface.poll(s_now, &mut device, &mut sockets);
        pump_tcp_tunnels(&mut tcp_tunnels, &mut sockets, now);
        let _ = iface.poll(s_now, &mut device, &mut sockets);

        // 3. Reap closed/TimeWait or idle TCP tunnels & idle UDP sessions
        // NEVER abort() while smoltcp TX buffer is still draining (e.g. half-close / LastAck / FinWait)!
        let mut dead_tcp: Vec<(FlowKey, Option<(SocketHandle, bool)>)> = Vec::new();
        for (&k, st) in &tcp_tunnels {
            match st {
                TcpTunnelState::Connecting { started_at, .. } => {
                    if now.duration_since(*started_at) > Duration::from_secs(RELAY_HANDSHAKE_TIMEOUT_SECS + 2) {
                        dead_tcp.push((k, None));
                    }
                }
                TcpTunnelState::Active {
                    handle,
                    last_active,
                    ..
                } => {
                    let s = sockets.get::<tcp::Socket>(*handle);
                    let finished = matches!(s.state(), TcpState::Closed | TcpState::TimeWait);
                    let idle = now.duration_since(*last_active) >= Duration::from_secs(TCP_IDLE_TIMEOUT_SECS);
                    if finished || idle {
                        dead_tcp.push((k, Some((*handle, idle && !finished))));
                    }
                }
            }
        }
        for (k, h_opt) in dead_tcp {
            tcp_tunnels.remove(&k);
            if let Some((h, should_abort)) = h_opt {
                if should_abort {
                    sockets.get_mut::<tcp::Socket>(h).abort();
                }
                sockets.remove(h);
            }
        }
        udp_sessions.retain(|_, s| now.duration_since(s.last_active) < Duration::from_secs(UDP_IDLE_TIMEOUT_SECS));

        // 4. Build single poll() FD set (ZERO idle wakeups when no active/pending sessions!)
        pfds.clear();
        tcp_poll_map.clear();
        udp_poll_map.clear();
        pfds.push(libc::pollfd {
            fd: tun_fd,
            events: libc::POLLIN,
            revents: 0,
        });
        pfds.push(libc::pollfd {
            fd: stop_fd,
            events: libc::POLLIN,
            revents: 0,
        });
        pfds.push(libc::pollfd {
            fd: evt_fd,
            events: libc::POLLIN,
            revents: 0,
        });

        for (&k, st) in &tcp_tunnels {
            if let TcpTunnelState::Active {
                relay,
                to_relay,
                to_guest,
                relay_eof,
                ..
            } = st
            {
                let mut ev: libc::c_short = 0;
                if !*relay_eof && to_guest.len() < TCP_RING_BYTES {
                    ev |= libc::POLLIN;
                }
                if !to_relay.is_empty() {
                    ev |= libc::POLLOUT;
                }
                if ev != 0 {
                    let idx = pfds.len();
                    pfds.push(libc::pollfd {
                        fd: relay.as_raw_fd(),
                        events: ev,
                        revents: 0,
                    });
                    tcp_poll_map.push((k, idx));
                }
            }
        }
        for (&k, sess) in &udp_sessions {
            if let Some(ref relay) = sess.relay {
                let mut ev = libc::POLLIN;
                if !sess.to_relay.is_empty() {
                    ev |= libc::POLLOUT;
                }
                let idx = pfds.len();
                pfds.push(libc::pollfd {
                    fd: relay.as_raw_fd(),
                    events: ev,
                    revents: 0,
                });
                udp_poll_map.push((k, idx));
            }
        }

        let timeout_ms: libc::c_int = if tcp_tunnels.is_empty() && udp_sessions.is_empty() {
            -1 // Zero idle CPU wakeups!
        } else {
            let smol_ms = iface
                .poll_delay(smol_now(Instant::now()), &sockets)
                .map(|d| d.total_millis().clamp(5, 2000) as libc::c_int)
                .unwrap_or(1000);
            smol_ms
        };

        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), pfds.len() as libc::nfds_t, timeout_ms) };
        if stop.load(Ordering::Relaxed) {
            break;
        }
        if rc <= 0 {
            continue;
        }
        if (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            break;
        }
        if (pfds[2].revents & libc::POLLIN) != 0 {
            drain_pipe(evt_fd);
        }

        let wake_now = Instant::now();

        // 5. Handle readable/writable TCP App-relay UnixStreams
        for (key, idx) in &tcp_poll_map {
            let rev = pfds[*idx].revents;
            if rev == 0 {
                continue;
            }
            if let Some(TcpTunnelState::Active {
                handle,
                relay,
                to_relay,
                to_guest,
                relay_eof,
                last_active,
                ..
            }) = tcp_tunnels.get_mut(key)
            {
                if (rev & libc::POLLOUT) != 0 && !to_relay.is_empty() {
                    let (a, _) = to_relay.as_slices();
                    match relay.write(a) {
                        Ok(n) if n > 0 => {
                            to_relay.drain(..n);
                            *last_active = wake_now;
                        }
                        Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                        _ => {
                            *relay_eof = true;
                            sockets.get_mut::<tcp::Socket>(*handle).abort();
                        }
                    }
                }
                if (rev & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                    let room = TCP_RING_BYTES.saturating_sub(to_guest.len()).min(io_buf.len());
                    if room > 0 {
                        match relay.read(&mut io_buf[..room]) {
                            Ok(0) => {
                                *relay_eof = true;
                            }
                            Ok(n) => {
                                to_guest.extend(&io_buf[..n]);
                                *last_active = wake_now;
                            }
                            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                            Err(_) => {
                                *relay_eof = true;
                            }
                        }
                    } else if (rev & (libc::POLLHUP | libc::POLLERR)) != 0 {
                        *relay_eof = true;
                    }
                }
            }
        }

        // 6. Handle readable/writable UDP App-relay UnixStreams
        let mut dead_udp: Vec<FlowKey> = Vec::new();
        for (key, idx) in &udp_poll_map {
            let rev = pfds[*idx].revents;
            if rev == 0 {
                continue;
            }
            if let Some(sess) = udp_sessions.get_mut(key) {
                let mut broken = false;
                if let Some(ref mut relay) = sess.relay {
                    if (rev & libc::POLLOUT) != 0 && !sess.to_relay.is_empty() {
                        let (a, _) = sess.to_relay.as_slices();
                        match relay.write(a) {
                            Ok(n) if n > 0 => {
                                sess.to_relay.drain(..n);
                                sess.last_active = wake_now;
                            }
                            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                            _ => broken = true,
                        }
                    }
                    if !broken && (rev & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                        match relay.read(&mut io_buf) {
                            Ok(0) => broken = true,
                            Ok(n) => {
                                sess.rx_buf.extend_from_slice(&io_buf[..n]);
                                sess.last_active = wake_now;
                                // Extract all complete [u16_be len][payload] UDP datagrams -> inject into aegis0!
                                while sess.rx_buf.len() >= 2 {
                                    let dlen = u16::from_be_bytes([sess.rx_buf[0], sess.rx_buf[1]]) as usize;
                                    if sess.rx_buf.len() < 2 + dlen {
                                        break;
                                    }
                                    let payload = &sess.rx_buf[2..2 + dlen];
                                    if let Some(pkt) = build_ipv4_udp_packet(
                                        key.dst_ip,
                                        key.dst_port,
                                        TUN_GUEST_IP,
                                        key.guest_port,
                                        payload,
                                    ) {
                                        write_tun_raw(tun_fd, &pkt);
                                    }
                                    sess.rx_buf.drain(..2 + dlen);
                                }
                                if sess.rx_buf.len() > 131072 {
                                    broken = true;
                                }
                            }
                            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                            Err(_) => broken = true,
                        }
                    }
                }
                if broken {
                    dead_udp.push(*key);
                }
            }
        }
        for k in dead_udp {
            udp_sessions.remove(&k);
        }

        // 7. Drain outbound IPv4 packets from aegis0 TUN FD (bounded per poll cycle!)
        if (pfds[0].revents & libc::POLLIN) != 0 {
            let mut burst = 0usize;
            while burst < 64 && !stop.load(Ordering::Relaxed) {
                let n = unsafe {
                    libc::read(tun_fd, pkt_buf.as_mut_ptr() as *mut libc::c_void, pkt_buf.len())
                };
                if n <= 0 {
                    break;
                }
                burst += 1;
                let pkt = &pkt_buf[..n as usize];
                if pkt.len() < 20 || (pkt[0] >> 4) != 4 {
                    continue; // Drop non-IPv4 packets (e.g. IPv6 RS) cleanly
                }
                let ihl = ((pkt[0] & 0x0F) as usize) * 4;
                if ihl < 20 || pkt.len() < ihl {
                    continue;
                }
                let proto = pkt[9];
                let dst_ip = [pkt[16], pkt[17], pkt[18], pkt[19]];
                let payload = &pkt[ihl..];

                if proto == 6 {
                    // TCP
                    if payload.len() < 20 {
                        continue;
                    }
                    let guest_port = u16::from_be_bytes([payload[0], payload[1]]);
                    let dst_port = u16::from_be_bytes([payload[2], payload[3]]);
                    let seq_num = u32::from_be_bytes([payload[4], payload[5], payload[6], payload[7]]);
                    let flags = payload[13];
                    let is_syn_only = (flags & 0x02) != 0 && (flags & 0x10) == 0;
                    let key = FlowKey {
                        guest_port,
                        dst_ip,
                        dst_port,
                    };

                    if is_disallowed_tun_ipv4(dst_ip) || dst_port == 0 {
                        if is_syn_only {
                            let rst = build_ipv4_tcp_rst(dst_ip, dst_port, TUN_GUEST_IP, guest_port, seq_num);
                            write_tun_raw(tun_fd, &rst);
                        }
                        continue;
                    }

                    if is_syn_only {
                        if let Some(existing) = tcp_tunnels.get(&key) {
                            match existing {
                                TcpTunnelState::Connecting { .. } => {
                                    // Retransmitted SYN while App is still connecting; ignore safely.
                                    continue;
                                }
                                TcpTunnelState::Active { .. } => {
                                    device.enqueue_rx(pkt.to_vec());
                                    continue;
                                }
                            }
                        }
                        if tcp_tunnels.len() >= MAX_TUN_TCP_SOCKETS
                            || pending_connects.load(Ordering::Acquire) >= MAX_PENDING_CONNECTS
                        {
                            let rst = build_ipv4_tcp_rst(dst_ip, dst_port, TUN_GUEST_IP, guest_port, seq_num);
                            write_tun_raw(tun_fd, &rst);
                            continue;
                        }
                        let cfg_opt = relay_cfg.lock().ok().and_then(|g| g.clone());
                        let Some(rcfg) = cfg_opt else {
                            let rst = build_ipv4_tcp_rst(dst_ip, dst_port, TUN_GUEST_IP, guest_port, seq_num);
                            write_tun_raw(tun_fd, &rst);
                            continue;
                        };
                        tcp_tunnels.insert(
                            key,
                            TcpTunnelState::Connecting {
                                held_syn: pkt.to_vec(),
                                syn_seq: seq_num,
                                started_at: wake_now,
                            },
                        );
                        pending_connects.fetch_add(1, Ordering::AcqRel);
                        let pc = Arc::clone(&pending_connects);
                        let tx = conn_tx.clone();
                        let ew = Arc::clone(&evt_wr);
                        if thread::Builder::new()
                            .name("tun-tc".into())
                            .spawn(move || {
                                let res = open_app_relay_session(
                                    &rcfg,
                                    RELAY_OP_TCP_OPEN,
                                    inst_id,
                                    key.dst_ip,
                                    key.dst_port,
                                );
                                pc.fetch_sub(1, Ordering::AcqRel);
                                let _ = tx.send(ConnectOutcome::Tcp { key, res });
                                signal_evt_pipe(&ew);
                            })
                            .is_err()
                        {
                            pending_connects.fetch_sub(1, Ordering::AcqRel);
                            tcp_tunnels.remove(&key);
                            let rst = build_ipv4_tcp_rst(dst_ip, dst_port, TUN_GUEST_IP, guest_port, seq_num);
                            write_tun_raw(tun_fd, &rst);
                        }
                    } else if matches!(tcp_tunnels.get(&key), Some(TcpTunnelState::Active { .. })) {
                        device.enqueue_rx(pkt.to_vec());
                    }
                } else if proto == 17 {
                    // UDP
                    if payload.len() < 8 {
                        continue;
                    }
                    let guest_port = u16::from_be_bytes([payload[0], payload[1]]);
                    let dst_port = u16::from_be_bytes([payload[2], payload[3]]);
                    let udp_len = u16::from_be_bytes([payload[4], payload[5]]) as usize;
                    if udp_len < 8 || udp_len > payload.len() || dst_port == 0 {
                        continue;
                    }
                    if is_disallowed_tun_ipv4(dst_ip) {
                        continue;
                    }
                    let dgram = &payload[8..udp_len];
                    let key = FlowKey {
                        guest_port,
                        dst_ip,
                        dst_port,
                    };
                    if let Some(sess) = udp_sessions.get_mut(&key) {
                        sess.last_active = wake_now;
                        if sess.relay.is_some() {
                            if sess.to_relay.len() < 65536 {
                                let l = (dgram.len() as u16).to_be_bytes();
                                sess.to_relay.extend(l);
                                sess.to_relay.extend(dgram);
                            }
                        } else if sess.pending_pkts.len() < MAX_UDP_BUFFERED_PKTS {
                            sess.pending_pkts.push_back(dgram.to_vec());
                        }
                    } else {
                        if udp_sessions.len() >= MAX_TUN_UDP_SESSIONS {
                            if let Some((&oldest_k, _)) =
                                udp_sessions.iter().min_by_key(|(_, s)| s.last_active)
                            {
                                udp_sessions.remove(&oldest_k);
                            }
                        }
                        if pending_connects.load(Ordering::Acquire) >= MAX_PENDING_CONNECTS {
                            continue;
                        }
                        let cfg_opt = relay_cfg.lock().ok().and_then(|g| g.clone());
                        let Some(rcfg) = cfg_opt else {
                            continue;
                        };
                        let mut q = VecDeque::with_capacity(MAX_UDP_BUFFERED_PKTS);
                        q.push_back(dgram.to_vec());
                        udp_sessions.insert(
                            key,
                            UdpSession {
                                relay: None,
                                pending_pkts: q,
                                to_relay: VecDeque::new(),
                                rx_buf: Vec::new(),
                                last_active: wake_now,
                            },
                        );
                        pending_connects.fetch_add(1, Ordering::AcqRel);
                        let pc = Arc::clone(&pending_connects);
                        let tx = conn_tx.clone();
                        let ew = Arc::clone(&evt_wr);
                        if thread::Builder::new()
                            .name("tun-uc".into())
                            .spawn(move || {
                                let res = open_app_relay_session(
                                    &rcfg,
                                    RELAY_OP_UDP_SESSION,
                                    inst_id,
                                    key.dst_ip,
                                    key.dst_port,
                                );
                                pc.fetch_sub(1, Ordering::AcqRel);
                                let _ = tx.send(ConnectOutcome::Udp { key, res });
                                signal_evt_pipe(&ew);
                            })
                            .is_err()
                        {
                            pending_connects.fetch_sub(1, Ordering::AcqRel);
                            udp_sessions.remove(&key);
                        }
                    }
                }
            }
        }
    }
}

fn pump_tcp_tunnels(
    tunnels: &mut HashMap<FlowKey, TcpTunnelState>,
    sockets: &mut SocketSet<'_>,
    now: Instant,
) {
    let mut tmp = [0u8; 8192];
    for st in tunnels.values_mut() {
        let TcpTunnelState::Active {
            handle,
            relay,
            to_relay,
            to_guest,
            relay_eof,
            guest_eof_sent,
            last_active,
        } = st
        else {
            continue;
        };
        let sock = sockets.get_mut::<tcp::Socket>(*handle);

        // Guest -> Relay
        if sock.can_recv() && to_relay.len() < TCP_RING_BYTES {
            let room = TCP_RING_BYTES.saturating_sub(to_relay.len()).min(tmp.len());
            if let Ok(n) = sock.recv_slice(&mut tmp[..room]) {
                if n > 0 {
                    to_relay.extend(&tmp[..n]);
                    *last_active = now;
                }
            }
        }
        // Flush immediately to non-blocking relay socket when possible
        if !to_relay.is_empty() {
            let (a, _) = to_relay.as_slices();
            match relay.write(a) {
                Ok(n) if n > 0 => {
                    to_relay.drain(..n);
                    *last_active = now;
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                _ => {
                    *relay_eof = true;
                    sock.abort();
                    continue;
                }
            }
        }
        // Propagate guest FIN -> relay half-close once buffer drained
        if !*guest_eof_sent && to_relay.is_empty() && sock.state() == TcpState::CloseWait {
            let _ = relay.shutdown(std::net::Shutdown::Write);
            *guest_eof_sent = true;
        }

        // Relay -> Guest
        if !to_guest.is_empty() && sock.can_send() {
            let (a, _) = to_guest.as_slices();
            if let Ok(n) = sock.send_slice(a) {
                if n > 0 {
                    to_guest.drain(..n);
                    *last_active = now;
                }
            }
        }
        // Propagate relay EOF -> guest FIN once buffer drained
        if *relay_eof && to_guest.is_empty() && sock.may_send() {
            sock.close();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tun_anti_ssrf_blocks_loopback_link_local_multicast_and_tun_subnet() {
        assert!(is_disallowed_tun_ipv4([127, 0, 0, 1]));
        assert!(is_disallowed_tun_ipv4([0, 0, 0, 0]));
        assert!(is_disallowed_tun_ipv4([169, 254, 169, 254]));
        assert!(is_disallowed_tun_ipv4([224, 0, 0, 251]));
        assert!(is_disallowed_tun_ipv4([255, 255, 255, 255]));
        assert!(is_disallowed_tun_ipv4([10, 88, 0, 1]));
        assert!(is_disallowed_tun_ipv4([10, 88, 0, 2]));
        assert!(!is_disallowed_tun_ipv4([1, 1, 1, 1]));
        assert!(!is_disallowed_tun_ipv4([8, 8, 8, 8]));
        assert!(!is_disallowed_tun_ipv4([192, 168, 1, 50]));
    }

    #[test]
    fn ipv4_tcp_rst_and_udp_packets_have_valid_headers_and_checksums() {
        let rst = build_ipv4_tcp_rst([1, 1, 1, 1], 443, TUN_GUEST_IP, 54321, 1000);
        assert_eq!(rst.len(), 40);
        assert_eq!(rst[0], 0x45);
        assert_eq!(rst[9], 6);
        assert_eq!(internet_checksum(&rst[..20]), 0); // Valid IPv4 header checksum verifies to 0!
        assert_eq!(rst[33], 0x14); // RST | ACK
        assert_eq!(u32::from_be_bytes([rst[28], rst[29], rst[30], rst[31]]), 1001);

        let udp = build_ipv4_udp_packet([8, 8, 8, 8], 53, TUN_GUEST_IP, 40000, b"hello").unwrap();
        assert_eq!(udp.len(), 20 + 8 + 5);
        assert_eq!(udp[9], 17);
        assert_eq!(internet_checksum(&udp[..20]), 0);
        assert_eq!(&udp[28..], b"hello");
    }
}
