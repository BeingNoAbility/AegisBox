//! Secondary loopback DNS forwarder bound to 127.0.53.1:53 (UDP + TCP).
//! Satisfies glibc's hardcoded port-53 /etc/resolv.conf without colliding with Clash/AdGuard on 127.0.0.1:53,
//! forwarding raw DNS wire packets transparently to App's unprivileged DnsResolver backend on 127.0.0.1:<app_port>.

use aegis_proto::DNS_FORWARD_BIND_ADDR;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU16, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

pub struct DnsForwarder {
    app_port: Arc<AtomicU16>,
    shutdown: Arc<AtomicBool>,
}

impl DnsForwarder {
    pub fn start(initial_app_port: u16, shutdown: Arc<AtomicBool>) -> Result<Self, String> {
        let app_port = Arc::new(AtomicU16::new(initial_app_port));

        // 1. UDP listener on 127.0.53.1:53
        let udp = UdpSocket::bind(DNS_FORWARD_BIND_ADDR)
            .map_err(|e| format!("bind UDP {DNS_FORWARD_BIND_ADDR} failed: {e}"))?;
        let _ = udp.set_read_timeout(Some(Duration::from_millis(500)));

        let udp_port = Arc::clone(&app_port);
        let udp_stop = Arc::clone(&shutdown);
        thread::Builder::new()
            .name("dns-udp".into())
            .spawn(move || serve_udp(udp, udp_port, udp_stop))
            .map_err(|e| format!("spawn dns-udp thread failed: {e}"))?;

        // 2. TCP listener on 127.0.53.1:53 (for large EDNS/DNSSEC responses)
        if let Ok(tcp) = TcpListener::bind(DNS_FORWARD_BIND_ADDR) {
            let _ = tcp.set_nonblocking(true);
            let tcp_port = Arc::clone(&app_port);
            let tcp_stop = Arc::clone(&shutdown);
            let _ = thread::Builder::new()
                .name("dns-tcp".into())
                .spawn(move || serve_tcp(tcp, tcp_port, tcp_stop));
        }

        Ok(Self { app_port, shutdown })
    }

    pub fn update_app_port(&self, port: u16) {
        self.app_port.store(port, Ordering::SeqCst);
    }

    #[allow(dead_code)]
    pub fn stop(&self) {
        self.shutdown.store(true, Ordering::SeqCst);
    }
}

fn serve_udp(listener: UdpSocket, app_port: Arc<AtomicU16>, shutdown: Arc<AtomicBool>) {
    let mut buf = [0u8; 4096];
    while !shutdown.load(Ordering::Relaxed) {
        match listener.recv_from(&mut buf) {
            Ok((n, src)) if n >= 12 => {
                let port = app_port.load(Ordering::Relaxed);
                if port == 0 {
                    // Return SERVFAIL if App DNS backend is temporarily offline
                    let mut resp = buf[..12].to_vec();
                    resp[2] |= 0x80; // QR=1
                    resp[3] = (resp[3] & 0xf0) | 0x02; // RCODE=SERVFAIL
                    let _ = listener.send_to(&resp, src);
                    continue;
                }
                let query = buf[..n].to_vec();
                if let Ok(reply_sock) = listener.try_clone() {
                    thread::spawn(move || {
                        if let Ok(upstream) = UdpSocket::bind("127.0.0.1:0") {
                            let _ = upstream.set_read_timeout(Some(Duration::from_secs(4)));
                            let dst: SocketAddr = format!("127.0.0.1:{port}").parse().unwrap();
                            if upstream.send_to(&query, dst).is_ok() {
                                let mut rbuf = [0u8; 4096];
                                if let Ok((rn, _)) = upstream.recv_from(&mut rbuf) {
                                    let _ = reply_sock.send_to(&rbuf[..rn], src);
                                }
                            }
                        }
                    });
                }
            }
            Ok(_) => {}
            Err(_) => {}
        }
    }
}

fn serve_tcp(listener: TcpListener, app_port: Arc<AtomicU16>, shutdown: Arc<AtomicBool>) {
    while !shutdown.load(Ordering::Relaxed) {
        match listener.accept() {
            Ok((mut client, _)) => {
                let port = app_port.load(Ordering::Relaxed);
                if port == 0 {
                    continue;
                }
                thread::spawn(move || {
                    let _ = client.set_read_timeout(Some(Duration::from_secs(5)));
                    let _ = client.set_write_timeout(Some(Duration::from_secs(5)));
                    if let Ok(mut upstream) = TcpStream::connect(format!("127.0.0.1:{port}")) {
                        let _ = upstream.set_read_timeout(Some(Duration::from_secs(5)));
                        let _ = upstream.set_write_timeout(Some(Duration::from_secs(5)));
                        let mut len_buf = [0u8; 2];
                        if client.read_exact(&mut len_buf).is_ok() {
                            let qlen = u16::from_be_bytes(len_buf) as usize;
                            if qlen > 0 && qlen <= 65535 {
                                let mut q = vec![0u8; qlen];
                                if client.read_exact(&mut q).is_ok()
                                    && upstream.write_all(&len_buf).is_ok()
                                    && upstream.write_all(&q).is_ok()
                                {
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
                        }
                    }
                });
            }
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(100));
            }
            Err(_) => {
                thread::sleep(Duration::from_millis(200));
            }
        }
    }
}
