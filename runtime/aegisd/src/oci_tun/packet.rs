//! IPv4 anti-SSRF filtering, RFC 1071 checksums, synthesized TCP RST+ACK & UDP packets,
//! and the `smoltcp::phy::Device` bridge over `aegis0`.

use smoltcp::phy::{Device, DeviceCapabilities, Medium, RxToken, TxToken};
use smoltcp::time::Instant as SmolInstant;
use std::collections::VecDeque;
use std::os::unix::io::RawFd;

use super::TUN_MTU;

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
pub(super) fn internet_checksum(data: &[u8]) -> u16 {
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

pub(super) fn transport_checksum(src: [u8; 4], dst: [u8; 4], proto: u8, payload: &[u8]) -> u16 {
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
pub(super) struct TunSmolDevice {
    rx_queue: VecDeque<Vec<u8>>,
    tun_fd: RawFd,
}

impl TunSmolDevice {
    pub(super) fn new(tun_fd: RawFd) -> Self {
        Self {
            rx_queue: VecDeque::with_capacity(64),
            tun_fd,
        }
    }

    pub(super) fn enqueue_rx(&mut self, pkt: Vec<u8>) {
        if self.rx_queue.len() < 256 {
            self.rx_queue.push_back(pkt);
        }
    }

    pub(super) fn enqueue_rx_force(&mut self, pkt: Vec<u8>) {
        self.rx_queue.push_back(pkt);
    }
}

pub(super) struct TunRxToken(Vec<u8>);
impl RxToken for TunRxToken {
    fn consume<R, F>(self, f: F) -> R
    where
        F: FnOnce(&[u8]) -> R,
    {
        f(&self.0)
    }
}

pub(super) struct TunTxToken {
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
