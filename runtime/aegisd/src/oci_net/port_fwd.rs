//! Egress HTTP_PROXY fallback relay and host-to-container TCP/UDP `-p` port forwarders.

use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::AsRawFd;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc};
use std::thread;
use std::time::{Duration, Instant};

use super::bridge::NetNsCmd;
use super::{
    finish_nonblocking_connect, poll_socket_or_wake, try_acquire_conn_slot, WakeReadEnd,
    MAX_CONNS_PER_PORT, MAX_UDP_SESSIONS_PER_PORT, RELAY_IDLE_TIMEOUT_SECS,
    RELAY_POLL_TIMEOUT_SECS, UDP_SESSION_IDLE_SECS,
};

pub(super) fn serve_netns_egress(
    listener: TcpListener,
    host_proxy_port: Arc<AtomicU16>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    let inflight = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        if let Ok((client, _)) = listener.accept() {
            let target_port = host_proxy_port.load(Ordering::Relaxed);
            if target_port == 0 {
                continue;
            }
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_CONNS_PER_PORT) else {
                continue;
            };
            let st_w = Arc::clone(&stop);
            let _ = thread::Builder::new().name("oci-eg-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let dst = SocketAddr::from(([127, 0, 0, 1], target_port));
                if let Ok(upstream) = TcpStream::connect_timeout(&dst, Duration::from_secs(5)) {
                    pump_tcp_pair(client, upstream, st_w);
                }
            });
        }
    }
}

pub(super) fn serve_published_port(
    listener: TcpListener,
    container_port: u16,
    dial_tx: mpsc::Sender<NetNsCmd>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let raw_fd = listener.as_raw_fd();
    let inflight = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Relaxed) {
        if !poll_socket_or_wake(raw_fd, &wake_rd, &stop) {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            continue;
        }
        if let Ok((client, _)) = listener.accept() {
            let Some(slot) = try_acquire_conn_slot(&inflight, MAX_CONNS_PER_PORT) else {
                continue;
            };
            let tx_c = dial_tx.clone();
            let st_w = Arc::clone(&stop);
            let _ = thread::Builder::new().name("oci-pf-w".into()).spawn(move || {
                let _guard = slot;
                let _ = client.set_nonblocking(false);
                let (rtx, rrx) = mpsc::sync_channel(1);
                if tx_c
                    .send(NetNsCmd::InitiateTcpConnect {
                        port: container_port,
                        reply: rtx,
                    })
                    .is_ok()
                {
                    if let Ok(Ok(in_progress)) = rrx.recv_timeout(Duration::from_secs(2)) {
                        if let Ok(ct_stream) =
                            finish_nonblocking_connect(in_progress, Duration::from_secs(3))
                        {
                            pump_tcp_pair(client, ct_stream, st_w);
                        }
                    }
                }
            });
        }
    }
}

struct UdpNatSession {
    client_addr: SocketAddr,
    ct_sock: UdpSocket,
    last_active: Instant,
}

/// Single-threaded bounded UDP `-p` NAT relay (`<= 64` concurrent client sessions, 60s LRU eviction).
pub(super) fn serve_published_udp_port(
    host_udp: UdpSocket,
    container_port: u16,
    dial_tx: mpsc::Sender<NetNsCmd>,
    stop: Arc<AtomicBool>,
    wake_rd: Arc<WakeReadEnd>,
) {
    let host_fd = host_udp.as_raw_fd();
    let wake_fd = wake_rd.raw_fd();
    let mut sessions: Vec<UdpNatSession> = Vec::with_capacity(MAX_UDP_SESSIONS_PER_PORT);
    let mut pfds: Vec<libc::pollfd> = Vec::with_capacity(MAX_UDP_SESSIONS_PER_PORT + 2);
    let mut buf = [0u8; 65535];

    while !stop.load(Ordering::Relaxed) {
        pfds.clear();
        pfds.push(libc::pollfd {
            fd: host_fd,
            events: libc::POLLIN,
            revents: 0,
        });
        pfds.push(libc::pollfd {
            fd: wake_fd,
            events: libc::POLLIN,
            revents: 0,
        });
        for s in &sessions {
            pfds.push(libc::pollfd {
                fd: s.ct_sock.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            });
        }

        let timeout_ms = if sessions.is_empty() { -1 } else { 2000 };
        // SAFETY: `pfds` is a contiguous initialized slice of `pfds.len()` `libc::pollfd` entries
        // referencing open descriptors owned by this loop and `wake_rd`.
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), pfds.len() as libc::nfds_t, timeout_ms) };
        if stop.load(Ordering::Relaxed) {
            break;
        }
        if rc > 0 && (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            break;
        }

        let now = Instant::now();

        let mut drop_indices: Vec<usize> = Vec::new();
        if rc > 0 {
            for (idx, sess) in sessions.iter_mut().enumerate() {
                let rev = pfds[idx + 2].revents;
                if (rev & (libc::POLLIN | libc::POLLERR | libc::POLLHUP)) != 0 {
                    let mut drained = 0usize;
                    let mut dead = (rev & (libc::POLLERR | libc::POLLHUP)) != 0;
                    while drained < 64 {
                        match sess.ct_sock.recv(&mut buf) {
                            Ok(n) if n > 0 => {
                                let _ = host_udp.send_to(&buf[..n], sess.client_addr);
                                sess.last_active = now;
                                drained += 1;
                                dead = false;
                            }
                            Ok(_) => break,
                            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                            Err(_) => {
                                dead = true;
                                break;
                            }
                        }
                    }
                    if dead {
                        drop_indices.push(idx);
                    }
                }
            }
        }
        for idx in drop_indices.into_iter().rev() {
            sessions.swap_remove(idx);
        }

        if rc > 0 && (pfds[0].revents & libc::POLLIN) != 0 {
            let mut in_burst = 0usize;
            while in_burst < 128 && !stop.load(Ordering::Relaxed) {
                match host_udp.recv_from(&mut buf) {
                    Ok((n, src_addr)) => {
                        in_burst += 1;
                        if let Some(sess) = sessions.iter_mut().find(|s| s.client_addr == src_addr)
                        {
                            let _ = sess.ct_sock.send(&buf[..n]);
                            sess.last_active = now;
                        } else {
                            if sessions.len() >= MAX_UDP_SESSIONS_PER_PORT {
                                if let Some((oldest_i, _)) = sessions
                                    .iter()
                                    .enumerate()
                                    .min_by_key(|(_, s)| s.last_active)
                                {
                                    sessions.swap_remove(oldest_i);
                                }
                            }
                            let (rtx, rrx) = mpsc::sync_channel(1);
                            if dial_tx
                                .send(NetNsCmd::OpenUdpSession {
                                    port: container_port,
                                    reply: rtx,
                                })
                                .is_ok()
                            {
                                if let Ok(Ok(ct_sock)) = rrx.recv_timeout(Duration::from_secs(2)) {
                                    let _ = ct_sock.send(&buf[..n]);
                                    sessions.push(UdpNatSession {
                                        client_addr: src_addr,
                                        ct_sock,
                                        last_active: now,
                                    });
                                }
                            }
                        }
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                    Err(_) => break,
                }
            }
        }

        sessions.retain(|s| {
            now.duration_since(s.last_active) < Duration::from_secs(UDP_SESSION_IDLE_SECS)
        });
    }
}

fn relay_one_way(mut src: TcpStream, mut dst: TcpStream, stop: Arc<AtomicBool>) {
    let mut buf = [0u8; 16384];
    let mut last_io = Instant::now();
    while !stop.load(Ordering::Relaxed) {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                last_io = Instant::now();
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(ref e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                if last_io.elapsed() >= Duration::from_secs(RELAY_IDLE_TIMEOUT_SECS) {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    let _ = dst.shutdown(std::net::Shutdown::Write);
}

fn pump_tcp_pair(a: TcpStream, b: TcpStream, stop: Arc<AtomicBool>) {
    let _ = a.set_nodelay(true);
    let _ = b.set_nodelay(true);
    let poll_to = Some(Duration::from_secs(RELAY_POLL_TIMEOUT_SECS));
    let _ = a.set_read_timeout(poll_to);
    let _ = b.set_read_timeout(poll_to);
    let _ = a.set_write_timeout(Some(Duration::from_secs(15)));
    let _ = b.set_write_timeout(Some(Duration::from_secs(15)));

    let (Ok(a_r), Ok(b_w)) = (a.try_clone(), b.try_clone()) else {
        return;
    };
    let st_sub = Arc::clone(&stop);
    let t = thread::spawn(move || relay_one_way(a_r, b_w, st_sub));
    relay_one_way(b, a, stop);
    let _ = t.join();
}
