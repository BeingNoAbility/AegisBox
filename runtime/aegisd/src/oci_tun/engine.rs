//! Bounded `poll()`-driven `smoltcp` TCP + UDP NAT event loop for `aegis0` outbound traffic.

use smoltcp::iface::{Config, Interface, SocketHandle, SocketSet};
use smoltcp::socket::tcp::{self, State as TcpState};
use smoltcp::time::Instant as SmolInstant;
use smoltcp::wire::{HardwareAddress, IpAddress, IpCidr, IpListenEndpoint, Ipv4Address};
use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::{Read, Write};
use std::os::unix::io::{AsFd, AsRawFd};
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crate::sys::read_fd;
use crate::unix_util::drain_pipe;

use super::packet::{
    build_ipv4_tcp_rst, build_ipv4_udp_packet, is_disallowed_tun_ipv4, TunSmolDevice,
};
use super::tun_if::{open_app_relay_session, write_tun_raw};
use super::{
    NetRelayConfig, RELAY_HANDSHAKE_TIMEOUT_SECS, RELAY_OP_TCP_OPEN, RELAY_OP_UDP_SESSION,
    RELAY_STATUS_QUOTA_EXCEEDED, TUN_GUEST_IP, TUN_GW_IP,
};

const MAX_TUN_TCP_SOCKETS: usize = 64;
const MAX_TUN_UDP_SESSIONS: usize = 64;
const MAX_PENDING_CONNECTS: usize = 64;
const MAX_UDP_BUFFERED_PKTS: usize = 4;
const TCP_RING_BYTES: usize = 32 * 1024;
const TCP_IDLE_TIMEOUT_SECS: u64 = 120;
const UDP_IDLE_TIMEOUT_SECS: u64 = 60;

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

fn signal_evt_pipe(evt_wr: &Arc<Mutex<File>>) {
    if let Ok(mut f) = evt_wr.lock() {
        let _ = f.write_all(b"E");
    }
}

pub(super) fn run_tun_event_loop(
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

    let mut device = TunSmolDevice::new(tun_file.as_fd());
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
                                device.enqueue_rx_force(held_syn);
                                let _ = iface.poll(s_now, &mut device, &mut sockets);
                                let bound =
                                    sockets.get::<tcp::Socket>(handle).state() != TcpState::Listen;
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
                                    write_tun_raw(tun_file.as_fd(), &rst);
                                }
                            } else {
                                let rst = build_ipv4_tcp_rst(
                                    key.dst_ip,
                                    key.dst_port,
                                    TUN_GUEST_IP,
                                    key.guest_port,
                                    syn_seq,
                                );
                                write_tun_raw(tun_file.as_fd(), &rst);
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
                            write_tun_raw(tun_file.as_fd(), &rst);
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
        let mut dead_tcp: Vec<(FlowKey, Option<(SocketHandle, bool)>)> = Vec::new();
        for (&k, st) in &tcp_tunnels {
            match st {
                TcpTunnelState::Connecting { started_at, .. } => {
                    if now.duration_since(*started_at)
                        > Duration::from_secs(RELAY_HANDSHAKE_TIMEOUT_SECS + 2)
                    {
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
                    let idle = now.duration_since(*last_active)
                        >= Duration::from_secs(TCP_IDLE_TIMEOUT_SECS);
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
        udp_sessions.retain(|_, s| {
            now.duration_since(s.last_active) < Duration::from_secs(UDP_IDLE_TIMEOUT_SECS)
        });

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
            -1
        } else {
            iface
                .poll_delay(smol_now(Instant::now()), &sockets)
                .map(|d| d.total_millis().clamp(5, 2000) as libc::c_int)
                .unwrap_or(1000)
        };

        // SAFETY: `pfds` is a contiguous initialized slice of `pfds.len()` `libc::pollfd` entries
        // referencing open descriptors owned by this event loop (`tun_file`, pipes, relay sockets).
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
                                while sess.rx_buf.len() >= 2 {
                                    let dlen =
                                        u16::from_be_bytes([sess.rx_buf[0], sess.rx_buf[1]]) as usize;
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
                                        write_tun_raw(tun_file.as_fd(), &pkt);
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
                let n = match read_fd(tun_file.as_fd(), &mut pkt_buf) {
                    Ok(n) if n > 0 => n,
                    _ => break,
                };
                burst += 1;
                let pkt = &pkt_buf[..n];
                if pkt.len() < 20 || (pkt[0] >> 4) != 4 {
                    continue;
                }
                let ihl = ((pkt[0] & 0x0F) as usize) * 4;
                if ihl < 20 || pkt.len() < ihl {
                    continue;
                }
                let proto = pkt[9];
                let dst_ip = [pkt[16], pkt[17], pkt[18], pkt[19]];
                let payload = &pkt[ihl..];

                if proto == 6 {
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
                            let rst = build_ipv4_tcp_rst(
                                dst_ip,
                                dst_port,
                                TUN_GUEST_IP,
                                guest_port,
                                seq_num,
                            );
                            write_tun_raw(tun_file.as_fd(), &rst);
                        }
                        continue;
                    }

                    if is_syn_only {
                        if let Some(existing) = tcp_tunnels.get(&key) {
                            match existing {
                                TcpTunnelState::Connecting { .. } => continue,
                                TcpTunnelState::Active { .. } => {
                                    device.enqueue_rx(pkt.to_vec());
                                    continue;
                                }
                            }
                        }
                        if tcp_tunnels.len() >= MAX_TUN_TCP_SOCKETS
                            || pending_connects.load(Ordering::Acquire) >= MAX_PENDING_CONNECTS
                        {
                            let rst = build_ipv4_tcp_rst(
                                dst_ip,
                                dst_port,
                                TUN_GUEST_IP,
                                guest_port,
                                seq_num,
                            );
                            write_tun_raw(tun_file.as_fd(), &rst);
                            continue;
                        }
                        let cfg_opt = relay_cfg.lock().ok().and_then(|g| g.clone());
                        let Some(rcfg) = cfg_opt else {
                            let rst = build_ipv4_tcp_rst(
                                dst_ip,
                                dst_port,
                                TUN_GUEST_IP,
                                guest_port,
                                seq_num,
                            );
                            write_tun_raw(tun_file.as_fd(), &rst);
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
                            let rst = build_ipv4_tcp_rst(
                                dst_ip,
                                dst_port,
                                TUN_GUEST_IP,
                                guest_port,
                                seq_num,
                            );
                            write_tun_raw(tun_file.as_fd(), &rst);
                        }
                    } else if matches!(tcp_tunnels.get(&key), Some(TcpTunnelState::Active { .. })) {
                        device.enqueue_rx(pkt.to_vec());
                    }
                } else if proto == 17 {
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
        if *relay_eof && to_guest.is_empty() && sock.may_send() {
            sock.close();
        }
    }
}
