//! Isolated disposable `CLONE_NEWNET` v2 FD-broker & echo server for `suite_oci_m5a` Test 7.
//! Zero Host-NetNS mutation: sets up `198.51.100.77/32` on `lo` inside a forked `CLONE_NEWNET`,
//! hosts TCP `:8081` & UDP `:9091` echo servers there, and mints connected TCP/UDP FDs over
//! `SCM_RIGHTS` using the v2 64B mutual-auth + 24B request + 5B reply protocol.

#![cfg(unix)]

use aegis_proto::{
    NET_RELAY_AF_INET, NET_RELAY_OP_MINT_TCP, NET_RELAY_OP_MINT_UDP_EIM, NET_RELAY_STATUS_OK,
    NET_RELAY_STATUS_SSRF_BLOCKED,
};
use std::fs;
use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddrV4, TcpListener, UdpSocket};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::io::AsRawFd;
use std::os::unix::net::UnixListener;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

fn setup_mock_netns_lo_ipv4(ip: [u8; 4]) -> bool {
    if unsafe { libc::unshare(libc::CLONE_NEWNET) } != 0 {
        return false;
    }
    let s = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) };
    if s < 0 {
        return false;
    }
    #[repr(C)]
    struct IfReqFlags {
        ifr_name: [libc::c_char; 16],
        ifr_flags: i16,
        _pad: [u8; 22],
    }
    let mut ifr = IfReqFlags { ifr_name: [0; 16], ifr_flags: 0, _pad: [0; 22] };
    ifr.ifr_name[0] = b'l' as libc::c_char;
    ifr.ifr_name[1] = b'o' as libc::c_char;
    let up_ok = unsafe {
        libc::ioctl(s, 0x8913 as _, &mut ifr) == 0 && {
            ifr.ifr_flags |= 0x41; // IFF_UP | IFF_RUNNING
            libc::ioctl(s, 0x8914 as _, &mut ifr) == 0
        }
    };
    unsafe { libc::close(s); }
    if !up_ok {
        return false;
    }
    let nl = unsafe { libc::socket(libc::AF_NETLINK, libc::SOCK_RAW | libc::SOCK_CLOEXEC, libc::NETLINK_ROUTE) };
    if nl < 0 {
        return false;
    }
    let mut sa: libc::sockaddr_nl = unsafe { std::mem::zeroed() };
    sa.nl_family = libc::AF_NETLINK as _;
    let _ = unsafe {
        libc::bind(nl, (&sa as *const libc::sockaddr_nl).cast(), std::mem::size_of::<libc::sockaddr_nl>() as _)
    };
    let mut req = [0u8; 40];
    req[0..4].copy_from_slice(&40u32.to_ne_bytes());
    req[4..6].copy_from_slice(&20u16.to_ne_bytes()); // RTM_NEWADDR
    req[6..8].copy_from_slice(&(0x0001u16 | 0x0004 | 0x0400 | 0x0200).to_ne_bytes());
    req[8..12].copy_from_slice(&1u32.to_ne_bytes());
    req[16] = libc::AF_INET as u8;
    req[17] = 32;
    req[19] = 254; // RT_SCOPE_HOST
    req[20..24].copy_from_slice(&1u32.to_ne_bytes()); // ifindex=1
    req[24..26].copy_from_slice(&8u16.to_ne_bytes());
    req[26..28].copy_from_slice(&2u16.to_ne_bytes()); // IFA_LOCAL
    req[28..32].copy_from_slice(&ip);
    req[32..34].copy_from_slice(&8u16.to_ne_bytes());
    req[34..36].copy_from_slice(&1u16.to_ne_bytes()); // IFA_ADDRESS
    req[36..40].copy_from_slice(&ip);
    let sent = unsafe { libc::send(nl, req.as_ptr().cast(), req.len(), 0) };
    let mut ack = [0u8; 256];
    let _ = unsafe { libc::recv(nl, ack.as_mut_ptr().cast(), ack.len(), 0) };
    unsafe { libc::close(nl); }
    sent == req.len() as isize
}

fn send_broker_v2_reply(sock_fd: i32, status: u8, net_gen: u32, fd: Option<i32>) -> bool {
    let mut hdr = [0u8; 5];
    hdr[0] = status;
    hdr[1..5].copy_from_slice(&net_gen.to_be_bytes());
    let mut iov = libc::iovec { iov_base: hdr.as_mut_ptr().cast(), iov_len: hdr.len() };
    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1 as _;
    let mut cbuf = [0usize; 8];
    if let Some(send_fd) = fd {
        let space = unsafe { libc::CMSG_SPACE(std::mem::size_of::<i32>() as u32) } as usize;
        msg.msg_control = cbuf.as_mut_ptr().cast();
        msg.msg_controllen = space as _;
        unsafe {
            let cm = libc::CMSG_FIRSTHDR(&msg);
            (*cm).cmsg_level = libc::SOL_SOCKET;
            (*cm).cmsg_type = libc::SCM_RIGHTS;
            (*cm).cmsg_len = libc::CMSG_LEN(std::mem::size_of::<i32>() as u32) as _;
            std::ptr::copy_nonoverlapping(
                (&send_fd as *const i32).cast::<u8>(),
                libc::CMSG_DATA(cm),
                std::mem::size_of::<i32>(),
            );
        }
    }
    unsafe { libc::sendmsg(sock_fd, &msg, libc::MSG_NOSIGNAL) == 5 }
}

fn mint_mock_tcp_fd(ip: [u8; 4], port: u16) -> Option<i32> {
    let fd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_STREAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return None;
    }
    let mut sa: libc::sockaddr_in = unsafe { std::mem::zeroed() };
    sa.sin_family = libc::AF_INET as _;
    sa.sin_port = port.to_be();
    sa.sin_addr.s_addr = u32::from_ne_bytes(ip);
    let rc = unsafe {
        libc::connect(fd, (&sa as *const libc::sockaddr_in).cast(), std::mem::size_of::<libc::sockaddr_in>() as _)
    };
    if rc == 0 || std::io::Error::last_os_error().raw_os_error() == Some(libc::EINPROGRESS) {
        Some(fd)
    } else {
        unsafe { libc::close(fd); }
        None
    }
}

fn mint_mock_udp_fd() -> Option<i32> {
    let fd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return None;
    }
    let mut sa: libc::sockaddr_in = unsafe { std::mem::zeroed() };
    sa.sin_family = libc::AF_INET as _;
    if unsafe {
        libc::bind(fd, (&sa as *const libc::sockaddr_in).cast(), std::mem::size_of::<libc::sockaddr_in>() as _)
    } == 0
    {
        Some(fd)
    } else {
        unsafe { libc::close(fd); }
        None
    }
}

pub fn run_mock_broker_process(
    relay_sock: &str,
    bad_sock: &str,
    relay_tok: &str,
    ready_wr: i32,
    stop_rd: i32,
) -> ! {
    let target_ip = [198, 51, 100, 77];
    if !setup_mock_netns_lo_ipv4(target_ip) {
        unsafe {
            let _ = libc::write(ready_wr, b"0".as_ptr().cast(), 1);
            libc::_exit(1);
        }
    }
    let _ = fs::remove_file(relay_sock);
    let _ = fs::remove_file(bad_sock);
    let (Ok(tcp_srv), Ok(udp_srv), Ok(good_l), Ok(bad_l)) = (
        TcpListener::bind(SocketAddrV4::new(Ipv4Addr::from(target_ip), 8081)),
        UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::from(target_ip), 9091)),
        UnixListener::bind(relay_sock),
        UnixListener::bind(bad_sock),
    ) else {
        unsafe {
            let _ = libc::write(ready_wr, b"0".as_ptr().cast(), 1);
            libc::_exit(1);
        }
    };
    let _ = fs::set_permissions(relay_sock, fs::Permissions::from_mode(0o600));
    let _ = fs::set_permissions(bad_sock, fs::Permissions::from_mode(0o600));
    let _ = good_l.set_nonblocking(true);
    let _ = bad_l.set_nonblocking(true);
    let stop = Arc::new(AtomicBool::new(false));
    let (s_tcp, s_udp, s_bad) = (Arc::clone(&stop), Arc::clone(&stop), Arc::clone(&stop));

    thread::spawn(move || {
        let _ = tcp_srv.set_nonblocking(true);
        while !s_tcp.load(Ordering::Relaxed) {
            match tcp_srv.accept() {
                Ok((mut c, _)) => {
                    thread::spawn(move || {
                        let _ = c.set_nonblocking(false);
                        let _ = c.set_read_timeout(Some(Duration::from_secs(3)));
                        let _ = c.set_write_timeout(Some(Duration::from_secs(3)));
                        let mut buf = Vec::new();
                        let _ = c.read_to_end(&mut buf);
                        if buf == b"HELLO_TUN_TCP" {
                            let mut resp = Vec::with_capacity(16 + 16384);
                            resp.extend_from_slice(b"REPLY_TUN_TCP_OK");
                            resp.resize(16 + 16384, b'Z');
                            let _ = c.write_all(&resp);
                            let _ = c.flush();
                            let _ = c.shutdown(std::net::Shutdown::Write);
                        }
                    });
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(10)),
                Err(_) => break,
            }
        }
    });
    thread::spawn(move || {
        let _ = udp_srv.set_read_timeout(Some(Duration::from_millis(100)));
        let mut buf = [0u8; 128];
        while !s_udp.load(Ordering::Relaxed) {
            if let Ok((n, peer)) = udp_srv.recv_from(&mut buf) {
                if &buf[..n] == b"PING_TUN_UDP" {
                    let _ = udp_srv.send_to(b"PONG_TUN_UDP_OK", peer);
                }
            }
        }
    });
    thread::spawn(move || {
        while !s_bad.load(Ordering::Relaxed) {
            match bad_l.accept() {
                Ok((mut c, _)) => {
                    let _ = c.set_nonblocking(false);
                    let mut tok = [0u8; 64];
                    if c.read_exact(&mut tok).is_ok() {
                        let _ = c.write_all(&[b'X'; 64]);
                    }
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(15)),
                Err(_) => break,
            }
        }
    });

    let tok_bytes = relay_tok.as_bytes().to_vec();
    let s_good = Arc::clone(&stop);
    thread::spawn(move || {
        while !s_good.load(Ordering::Relaxed) {
            match good_l.accept() {
                Ok((mut c, _)) => {
                    let tb = tok_bytes.clone();
                    thread::spawn(move || {
                        let _ = c.set_nonblocking(false);
                        let _ = c.set_read_timeout(Some(Duration::from_secs(5)));
                        let _ = c.set_write_timeout(Some(Duration::from_secs(5)));
                        let mut tok = [0u8; 64];
                        if c.read_exact(&mut tok).is_err() || tok.as_slice() != tb.as_slice() {
                            return;
                        }
                        if c.write_all(&tb).is_err() {
                            return;
                        }
                        loop {
                            let mut req = [0u8; 24];
                            if c.read_exact(&mut req).is_err() {
                                break;
                            }
                            let (op, af) = (req[0], req[5]);
                            let ip4 = [req[6], req[7], req[8], req[9]];
                            let port = u16::from_be_bytes([req[22], req[23]]);
                            let ok = if op == NET_RELAY_OP_MINT_TCP && af == NET_RELAY_AF_INET && ip4 == target_ip && port == 8081 {
                                if let Some(fd) = mint_mock_tcp_fd(ip4, port) {
                                    let r = send_broker_v2_reply(c.as_raw_fd(), NET_RELAY_STATUS_OK, 1, Some(fd));
                                    unsafe { libc::close(fd); }
                                    r
                                } else {
                                    send_broker_v2_reply(c.as_raw_fd(), NET_RELAY_STATUS_SSRF_BLOCKED, 1, None)
                                }
                            } else if op == NET_RELAY_OP_MINT_UDP_EIM && af == NET_RELAY_AF_INET {
                                if let Some(fd) = mint_mock_udp_fd() {
                                    let r = send_broker_v2_reply(c.as_raw_fd(), NET_RELAY_STATUS_OK, 1, Some(fd));
                                    unsafe { libc::close(fd); }
                                    r
                                } else {
                                    send_broker_v2_reply(c.as_raw_fd(), NET_RELAY_STATUS_SSRF_BLOCKED, 1, None)
                                }
                            } else {
                                send_broker_v2_reply(c.as_raw_fd(), NET_RELAY_STATUS_SSRF_BLOCKED, 1, None)
                            };
                            if !ok {
                                break;
                            }
                        }
                    });
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(15)),
                Err(_) => break,
            }
        }
    });

    unsafe {
        let _ = libc::write(ready_wr, b"1".as_ptr().cast(), 1);
        libc::close(ready_wr);
        let mut b = [0u8; 1];
        let _ = libc::read(stop_rd, b.as_mut_ptr().cast(), 1);
        stop.store(true, Ordering::SeqCst);
        libc::close(stop_rd);
        libc::_exit(0);
    }
}
