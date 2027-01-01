//! Per-NetNS UDP & TCP DNS forwarders with instant Pod-local sibling service resolution.

use std::collections::HashSet;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::AsRawFd;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use crate::dns_fwd::build_servfail;

use super::{
    poll_socket_or_wake, try_acquire_conn_slot, WakeReadEnd, MAX_INFLIGHT_DNS_PER_CT,
};

/// Resolve Pod-local Compose sibling service names directly to `127.0.0.1` (`A`)
/// or `NOERROR` NODATA (`AAAA`/`SRV`/etc.) inside `127.0.53.1:53` without leaking names upstream!
pub(crate) fn try_resolve_pod_dns(query: &[u8], hosts: &HashSet<String>) -> Option<Vec<u8>> {
    if hosts.is_empty() || query.len() < 17 {
        return None;
    }
    let qdcount = u16::from_be_bytes([query[4], query[5]]);
    if qdcount != 1 {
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
        let label = std::str::from_utf8(&query[pos..pos + len]).ok()?;
        labels.push(label.to_ascii_lowercase());
        pos += len;
        hops += 1;
    }
    if pos + 4 > query.len() || labels.is_empty() {
        return None;
    }
    let qtype = u16::from_be_bytes([query[pos], query[pos + 1]]);
    let qclass = u16::from_be_bytes([query[pos + 2], query[pos + 3]]);
    if qclass != 1 {
        return None;
    }
    let qname = labels.join(".");
    let matched = hosts.contains(&qname)
        || qname
            .strip_suffix(".local")
            .map(|s| hosts.contains(s))
            .unwrap_or(false)
        || qname
            .strip_suffix(".pod.local")
            .map(|s| hosts.contains(s))
            .unwrap_or(false);
    if !matched {
        return None;
    }

    let question_end = pos + 4;
    let mut resp = Vec::with_capacity(question_end + 16);
    resp.extend_from_slice(&query[..question_end]);
    resp[2] = (query[2] & 0x01) | 0x84; // QR=1, AA=1, preserve RD
    resp[3] = 0x80; // RA=1, RCODE=NOERROR
    resp[8..12].fill(0); // NSCOUNT=0, ARCOUNT=0
    if qtype == 1 {
        // A record -> 127.0.0.1 (TTL 5s)
        resp[6] = 0;
        resp[7] = 1;
        resp.extend_from_slice(&[
            0xC0, 0x0C, // Pointer to QNAME at offset 12
            0x00, 0x01, // TYPE A
            0x00, 0x01, // CLASS IN
            0x00, 0x00, 0x00, 0x05, // TTL = 5s
            0x00, 0x04, // RDLENGTH = 4
            127, 0, 0, 1,
        ]);
        Some(resp)
    } else {
        // AAAA / SRV / TXT / HTTPS / etc. -> NOERROR NODATA directly
        resp[6] = 0;
        resp[7] = 0;
        Some(resp)
    }
}

/// Synthesize an RFC 4074 empty `NOERROR` NODATA response for standard `AAAA` (`QTYPE=28`,
/// `QCLASS=IN`) queries when live IPv6 routing is unavailable (`!has_ipv6`), preventing
/// Happy Eyeballs stalls and `ENETUNREACH` retries on IPv4-only Android networks.
pub(crate) fn try_suppress_aaaa_noerror(query: &[u8]) -> Option<Vec<u8>> {
    if query.len() < 17 {
        return None;
    }
    // Must be a standard query (QR=0, Opcode=0) with QDCOUNT=1
    if (query[2] & 0xF8) != 0 || u16::from_be_bytes([query[4], query[5]]) != 1 {
        return None;
    }
    let mut pos = 12usize;
    let mut hops = 0usize;
    let mut has_label = false;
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
        has_label = true;
        pos += len;
        hops += 1;
    }
    if !has_label || pos + 4 > query.len() {
        return None;
    }
    let qtype = u16::from_be_bytes([query[pos], query[pos + 1]]);
    let qclass = u16::from_be_bytes([query[pos + 2], query[pos + 3]]);
    if qclass != 1 || qtype != 28 {
        return None;
    }
    let question_end = pos + 4;
    let mut resp = Vec::with_capacity(question_end);
    resp.extend_from_slice(&query[..question_end]);
    resp[2] = (query[2] & 0x01) | 0x80; // QR=1, Opcode=0, preserve RD
    resp[3] = 0x80; // RA=1, RCODE=NOERROR
    resp[6..12].fill(0); // ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
    Some(resp)
}

pub(super) fn serve_netns_dns_udp(
    listener: UdpSocket,
    app_port: Arc<AtomicU16>,
    service_hosts: Arc<Mutex<HashSet<String>>>,
    allow_ipv6: Arc<AtomicBool>,
    inflight: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    let mut buf = [0u8; 4096];
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        match listener.recv_from(&mut buf) {
            Ok((n, src)) if n >= 12 => {
                let query = buf[..n].to_vec();
                if let Ok(hosts) = service_hosts.lock() {
                    if let Some(local_resp) = try_resolve_pod_dns(&query, &hosts) {
                        let _ = listener.send_to(&local_resp, src);
                        continue;
                    }
                }
                if !allow_ipv6.load(Ordering::Relaxed) {
                    if let Some(nodata) = try_suppress_aaaa_noerror(&query) {
                        let _ = listener.send_to(&nodata, src);
                        continue;
                    }
                }
                let port = app_port.load(Ordering::Relaxed);
                if port == 0 {
                    let _ = listener.send_to(&build_servfail(&query), src);
                    continue;
                }
                let Some(slot) = try_acquire_conn_slot(&inflight, MAX_INFLIGHT_DNS_PER_CT) else {
                    let _ = listener.send_to(&build_servfail(&query), src);
                    continue;
                };
                if let Ok(reply_sock) = listener.try_clone() {
                    let _ = thread::Builder::new().name("oci-du-w".into()).spawn(move || {
                        let _guard = slot;
                        let mut replied = false;
                        if let Ok(upstream) = UdpSocket::bind("127.0.0.1:0") {
                            let _ = upstream.set_read_timeout(Some(Duration::from_secs(4)));
                            let dst = SocketAddr::from(([127, 0, 0, 1], port));
                            if upstream.send_to(&query, dst).is_ok() {
                                let mut rbuf = [0u8; 4096];
                                if let Ok((rn, _)) = upstream.recv_from(&mut rbuf) {
                                    let _ = reply_sock.send_to(&rbuf[..rn], src);
                                    replied = true;
                                }
                            }
                        }
                        if !replied {
                            let _ = reply_sock.send_to(&build_servfail(&query), src);
                        }
                    });
                }
            }
            _ => {}
        }
    }
}

pub(super) fn serve_netns_dns_tcp(
    listener: TcpListener,
    app_port: Arc<AtomicU16>,
    service_hosts: Arc<Mutex<HashSet<String>>>,
    allow_ipv6: Arc<AtomicBool>,
    inflight: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        if let Ok((mut client, _)) = listener.accept() {
            let port = app_port.load(Ordering::Relaxed);
            let hosts_c = Arc::clone(&service_hosts);
            let allow_v6 = allow_ipv6.load(Ordering::Relaxed);
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_INFLIGHT_DNS_PER_CT) else {
                continue;
            };
            let _ = thread::Builder::new().name("oci-dt-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let _ = client.set_read_timeout(Some(Duration::from_secs(5)));
                let _ = client.set_write_timeout(Some(Duration::from_secs(5)));
                let mut len_buf = [0u8; 2];
                if client.read_exact(&mut len_buf).is_err() {
                    return;
                }
                let qlen = u16::from_be_bytes(len_buf) as usize;
                if qlen == 0 || qlen > 65535 {
                    return;
                }
                let mut q = vec![0u8; qlen];
                if client.read_exact(&mut q).is_err() {
                    return;
                }
                if let Ok(hosts) = hosts_c.lock() {
                    if let Some(local_resp) = try_resolve_pod_dns(&q, &hosts) {
                        let rlen = (local_resp.len() as u16).to_be_bytes();
                        let _ = client.write_all(&rlen);
                        let _ = client.write_all(&local_resp);
                        return;
                    }
                }
                if !allow_v6 {
                    if let Some(nodata) = try_suppress_aaaa_noerror(&q) {
                        let rlen = (nodata.len() as u16).to_be_bytes();
                        let _ = client.write_all(&rlen);
                        let _ = client.write_all(&nodata);
                        return;
                    }
                }
                if port == 0 {
                    return;
                }
                let dst = SocketAddr::from(([127, 0, 0, 1], port));
                if let Ok(mut upstream) = TcpStream::connect_timeout(&dst, Duration::from_secs(4)) {
                    let _ = upstream.set_read_timeout(Some(Duration::from_secs(5)));
                    let _ = upstream.set_write_timeout(Some(Duration::from_secs(5)));
                    if upstream.write_all(&len_buf).is_ok() && upstream.write_all(&q).is_ok() {
                        let mut rlen_buf = [0u8; 2];
                        if upstream.read_exact(&mut rlen_buf).is_ok() {
                            let rlen = u16::from_be_bytes(rlen_buf) as usize;
                            if rlen > 0 && rlen <= 65535 {
                                let mut r = vec![0u8; rlen];
                                if upstream.read_exact(&mut r).is_ok() {
                                    let _ = client.write_all(&rlen_buf);
                                    let _ = client.write_all(&r);
                                }
                            }
                        }
                    }
                }
            });
        }
    }
}
