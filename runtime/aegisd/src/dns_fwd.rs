//! Secondary loopback DNS forwarder bound to 127.0.53.1:53 (UDP + TCP).
//! Satisfies glibc's hardcoded port-53 /etc/resolv.conf without colliding with Clash/AdGuard on 127.0.0.1:53,
//! forwarding raw DNS wire packets transparently to App's unprivileged DnsResolver backend on 127.0.0.1:<app_port>.
//! Enforces bounded concurrency (max 64 concurrent queries) and RFC 1035-compliant SERVFAIL packets.

use aegis_proto::DNS_FORWARD_BIND_ADDR;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::AsRawFd;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

const MAX_INFLIGHT_DNS: usize = 64;

struct InflightGuard(Arc<AtomicUsize>);
impl Drop for InflightGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn try_acquire_slot(inflight: &Arc<AtomicUsize>) -> Option<InflightGuard> {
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

/// Build an RFC 1035 compliant SERVFAIL response preserving the original Question section
/// when well-formed, or zeroing QDCOUNT if the question section cannot be parsed cleanly.
pub(crate) fn build_servfail(query: &[u8]) -> Vec<u8> {
    if query.len() < 12 {
        return Vec::new();
    }
    let qdcount = u16::from_be_bytes([query[4], query[5]]);
    let mut pos = 12usize;
    let mut questions_ok = qdcount > 0 && qdcount <= 4;
    if questions_ok {
        for _ in 0..qdcount {
            let mut hops = 0usize;
            loop {
                if pos >= query.len() || hops > 128 {
                    questions_ok = false;
                    break;
                }
                let len = query[pos];
                if len == 0 {
                    pos += 1;
                    break;
                }
                if (len & 0xC0) != 0 {
                    // Reject compression pointer in question name for simple echo safety
                    questions_ok = false;
                    break;
                }
                pos += 1 + (len as usize);
                hops += 1;
            }
            if !questions_ok || pos + 4 > query.len() {
                questions_ok = false;
                break;
            }
            pos += 4; // QTYPE (2) + QCLASS (2)
        }
    }

    let mut resp = if questions_ok {
        query[..pos].to_vec()
    } else {
        let mut hdr = query[..12].to_vec();
        hdr[4] = 0;
        hdr[5] = 0;
        hdr
    };
    resp[2] = (query[2] & 0x01) | 0x80; // QR=1, preserve RD, Opcode=0
    resp[3] = 0x80 | 0x02; // RA=1, RCODE=SERVFAIL (2)
    resp[6..12].fill(0); // ANCOUNT=NSCOUNT=ARCOUNT=0
    resp
}

pub struct DnsForwarder {
    app_port: Arc<AtomicU16>,
    shutdown: Arc<AtomicBool>,
}

impl DnsForwarder {
    pub fn start(initial_app_port: u16, shutdown: Arc<AtomicBool>) -> Result<Self, String> {
        let app_port = Arc::new(AtomicU16::new(initial_app_port));
        let inflight = Arc::new(AtomicUsize::new(0));

        // 1. UDP listener on 127.0.53.1:53
        let udp = UdpSocket::bind(DNS_FORWARD_BIND_ADDR)
            .map_err(|e| format!("bind UDP {DNS_FORWARD_BIND_ADDR} failed: {e}"))?;
        let _ = udp.set_read_timeout(Some(Duration::from_millis(500)));

        let udp_port = Arc::clone(&app_port);
        let udp_stop = Arc::clone(&shutdown);
        let udp_inflight = Arc::clone(&inflight);
        thread::Builder::new()
            .name("dns-udp".into())
            .spawn(move || serve_udp(udp, udp_port, udp_inflight, udp_stop))
            .map_err(|e| format!("spawn dns-udp thread failed: {e}"))?;

        // 2. TCP listener on 127.0.53.1:53 (for large EDNS/DNSSEC responses)
        if let Ok(tcp) = TcpListener::bind(DNS_FORWARD_BIND_ADDR) {
            let _ = tcp.set_nonblocking(true);
            let tcp_port = Arc::clone(&app_port);
            let tcp_stop = Arc::clone(&shutdown);
            let tcp_inflight = Arc::clone(&inflight);
            let _ = thread::Builder::new()
                .name("dns-tcp".into())
                .spawn(move || serve_tcp(tcp, tcp_port, tcp_inflight, tcp_stop));
        }

        Ok(Self { app_port, shutdown })
    }

    pub fn update_app_port(&self, port: u16) {
        self.app_port.store(port, Ordering::SeqCst);
    }

    pub fn shared_app_port(&self) -> Arc<AtomicU16> {
        Arc::clone(&self.app_port)
    }

    pub fn stop(&self) {
        self.shutdown.store(true, Ordering::SeqCst);
    }
}

fn serve_udp(
    listener: UdpSocket,
    app_port: Arc<AtomicU16>,
    inflight: Arc<AtomicUsize>,
    shutdown: Arc<AtomicBool>,
) {
    let mut buf = [0u8; 4096];
    while !shutdown.load(Ordering::Relaxed) {
        match listener.recv_from(&mut buf) {
            Ok((n, src)) if n >= 12 => {
                let port = app_port.load(Ordering::Relaxed);
                let query = buf[..n].to_vec();
                if port == 0 {
                    let resp = build_servfail(&query);
                    let _ = listener.send_to(&resp, src);
                    continue;
                }
                let Some(slot) = try_acquire_slot(&inflight) else {
                    let resp = build_servfail(&query);
                    let _ = listener.send_to(&resp, src);
                    continue;
                };
                if let Ok(reply_sock) = listener.try_clone() {
                    let _ = thread::Builder::new().name("dns-u-w".into()).spawn(move || {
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
                            let resp = build_servfail(&query);
                            let _ = reply_sock.send_to(&resp, src);
                        }
                    });
                }
            }
            Ok(_) => {}
            Err(_) => {}
        }
    }
}

/// Write an RFC 1035 TCP DNS `SERVFAIL` response with its 2-byte big-endian length prefix.
pub(crate) fn write_tcp_servfail(client: &mut impl Write, query: &[u8]) -> std::io::Result<()> {
    let resp = build_servfail(query);
    if resp.is_empty() || resp.len() > u16::MAX as usize {
        return Ok(());
    }
    let len_be = (resp.len() as u16).to_be_bytes();
    client.write_all(&len_be)?;
    client.write_all(&resp)
}

fn handle_tcp_client(mut client: TcpStream, port: u16) {
    let _ = client.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = client.set_write_timeout(Some(Duration::from_secs(5)));
    let mut len_buf = [0u8; 2];
    if client.read_exact(&mut len_buf).is_err() {
        return;
    }
    let qlen = u16::from_be_bytes(len_buf) as usize;
    if qlen < 12 {
        return;
    }
    let mut q = vec![0u8; qlen];
    if client.read_exact(&mut q).is_err() {
        return;
    }

    let mut replied = false;
    if port != 0 {
        let dst = SocketAddr::from(([127, 0, 0, 1], port));
        if let Ok(mut upstream) = TcpStream::connect_timeout(&dst, Duration::from_secs(4)) {
            let _ = upstream.set_read_timeout(Some(Duration::from_secs(5)));
            let _ = upstream.set_write_timeout(Some(Duration::from_secs(5)));
            if upstream.write_all(&len_buf).is_ok() && upstream.write_all(&q).is_ok() {
                let mut rlen_buf = [0u8; 2];
                if upstream.read_exact(&mut rlen_buf).is_ok() {
                    let rlen = u16::from_be_bytes(rlen_buf) as usize;
                    if rlen > 0 {
                        let mut r = vec![0u8; rlen];
                        if upstream.read_exact(&mut r).is_ok() {
                            let _ = client.write_all(&rlen_buf);
                            let _ = client.write_all(&r);
                            replied = true;
                        }
                    }
                }
            }
        }
    }
    if !replied {
        let _ = write_tcp_servfail(&mut client, &q);
    }
}

fn serve_tcp(
    listener: TcpListener,
    app_port: Arc<AtomicU16>,
    inflight: Arc<AtomicUsize>,
    shutdown: Arc<AtomicBool>,
) {
    let raw_fd = listener.as_raw_fd();
    while !shutdown.load(Ordering::Relaxed) {
        let mut pfd = libc::pollfd {
            fd: raw_fd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid stack-allocated `pollfd` array of length 1 referencing `listener`.
        let prc = unsafe { libc::poll(&mut pfd, 1, 500) };
        if prc <= 0 || (pfd.revents & libc::POLLIN) == 0 {
            continue;
        }
        if let Ok((client, _)) = listener.accept() {
            let port = app_port.load(Ordering::Relaxed);
            let Some(slot) = try_acquire_slot(&inflight) else {
                continue;
            };
            let _ = thread::Builder::new().name("dns-t-w".into()).spawn(move || {
                let _guard = slot;
                handle_tcp_client(client, port);
            });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_dns_query() -> Vec<u8> {
        // TXID=0x1234, RD=1, QDCOUNT=1, QNAME="example.com", QTYPE=A(1), QCLASS=IN(1)
        vec![
            0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            7, b'e', b'x', b'a', b'm', b'p', b'l', b'e', 3, b'c', b'o', b'm', 0,
            0x00, 0x01, 0x00, 0x01,
        ]
    }

    #[test]
    fn write_tcp_servfail_emits_two_byte_be_length_prefix() {
        let query = sample_dns_query();
        let mut wire = Vec::new();
        write_tcp_servfail(&mut wire, &query).unwrap();
        assert!(wire.len() > 2);
        let declared_len = u16::from_be_bytes([wire[0], wire[1]]) as usize;
        let payload = &wire[2..];
        assert_eq!(declared_len, payload.len());
        assert_eq!(&payload[0..2], &[0x12, 0x34]); // TXID preserved
        assert_eq!(payload[2], 0x81); // QR=1, RD=1
        assert_eq!(payload[3], 0x82); // RA=1, RCODE=SERVFAIL(2)
        assert_eq!(&payload[4..6], &[0x00, 0x01]); // QDCOUNT=1 preserved
        assert_eq!(&payload[6..12], &[0; 6]);
    }

    #[test]
    fn handle_tcp_client_returns_length_prefixed_servfail_on_upstream_failure() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = thread::spawn(move || {
            let (sock, _) = listener.accept().unwrap();
            // port=0 triggers immediate upstream failure -> length-prefixed SERVFAIL
            handle_tcp_client(sock, 0);
        });

        let query = sample_dns_query();
        let mut client = TcpStream::connect(addr).unwrap();
        client
            .write_all(&(query.len() as u16).to_be_bytes())
            .unwrap();
        client.write_all(&query).unwrap();

        let mut rlen_buf = [0u8; 2];
        client.read_exact(&mut rlen_buf).unwrap();
        let rlen = u16::from_be_bytes(rlen_buf) as usize;
        assert_eq!(rlen, query.len());
        let mut resp = vec![0u8; rlen];
        client.read_exact(&mut resp).unwrap();
        assert_eq!(&resp[0..2], &[0x12, 0x34]);
        assert_eq!(resp[2] & 0x80, 0x80); // QR=1
        assert_eq!(resp[3] & 0x0F, 0x02); // RCODE=SERVFAIL
        let _ = srv.join();
    }
}
