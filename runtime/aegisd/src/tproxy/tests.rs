//! Unit tests for the unified transparent networking engine (`tproxy/`).
//! Covers x_tables binary layout & rules, netlink builders & red-line guard, SSRF filters,
//! RFC 4074 AAAA DNS suppression & Pod DNS, persistent AF_UNIX SCM_RIGHTS broker client
//! with auto-reconnect, and WSL2 localhost port mirror `/proc/net/tcp*` security filter.

use super::broker::{
    decode_mint_reply_header, encode_mint_request, recv_broker_reply, BrokerJob, BrokerPool,
    BrokerResult,
};
use super::dns_steer::{parse_dns_question, try_resolve_local};
use super::ipt_mangle::{
    build_mangle_replace_v4, build_mangle_replace_v6, xt_align, Ip6tEntry, IptEntry,
    XtCounters, XtEntryTarget, XtErrorTarget, XtReplaceHeader, XtStandardTarget,
    XtTproxyTargetInfoV1, IP6T_F_PROTO, NF_INET_NUMHOOKS, VERDICT_ACCEPT, VERDICT_DROP, XT_RETURN,
};
use super::mirror::{merge_discovered_ports, parse_proc_net_tcp_lines, MAX_MIRRORED_PORTS};
use super::netlink::{build_add_addr_msg, build_route_msg, netns_id_differs, IfAddrMsg, NlMsgHdr, RtMsg};
use super::ssrf::{is_loopback_or_self_ip, HostNicCache};
use super::{NetRelayConfig, TUN_GUEST_IPV4, TUN_GUEST_IPV6};

use aegis_proto::{
    NET_RELAY_AF_INET, NET_RELAY_AF_INET6, NET_RELAY_OP_MINT_TCP, NET_RELAY_OP_MINT_UDP_EIM,
    NET_RELAY_STATUS_OK, NET_RELAY_STATUS_SSRF_BLOCKED,
};
use std::collections::HashSet;
use std::io::{Read, Write};
use std::mem::size_of;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::unix::io::AsRawFd;
use std::os::unix::net::UnixListener;
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::Duration;

fn read_struct<T: Copy>(bytes: &[u8], off: usize) -> T {
    assert!(off + size_of::<T>() <= bytes.len());
    // SAFETY: Bounds checked above; `read_unaligned` handles arbitrary byte offsets safely.
    unsafe { std::ptr::read_unaligned(bytes.as_ptr().add(off).cast::<T>()) }
}

fn build_dns_query(txid: u16, labels: &[&str], qtype: u16, rd: bool) -> Vec<u8> {
    let mut q = Vec::new();
    q.extend_from_slice(&txid.to_be_bytes());
    q.push(if rd { 0x01 } else { 0x00 });
    q.push(0x00);
    q.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT=1
    q.extend_from_slice(&[0u8; 6]);
    for lbl in labels {
        q.push(lbl.len() as u8);
        q.extend_from_slice(lbl.as_bytes());
    }
    q.push(0);
    q.extend_from_slice(&qtype.to_be_bytes());
    q.extend_from_slice(&1u16.to_be_bytes()); // QCLASS=IN
    q
}

#[test]
fn ipt_mangle_v4_exact_binary_layout_and_rules() {
    let valid_hooks = 0x1fu32; // All 5 NF_INET hooks
    let mut ctrs = vec![XtCounters::default(); 5];
    let repl = build_mangle_replace_v4(valid_hooks, 5, ctrs.as_mut_ptr(), 41234, 41235).unwrap();
    let raw = repl.as_bytes();

    let sz_ent = xt_align(size_of::<IptEntry>());
    let sz_std = sz_ent + xt_align(size_of::<XtStandardTarget>());
    let sz_tp = sz_ent + xt_align(size_of::<XtEntryTarget>() + size_of::<XtTproxyTargetInfoV1>());
    let sz_err = sz_ent + xt_align(size_of::<XtErrorTarget>());
    assert_eq!(sz_ent, 112);
    assert_eq!(sz_std, 152);
    assert_eq!(sz_tp, 176);
    assert_eq!(sz_err, 176);

    assert_eq!(repl.num_entries, 11); // 5 PREROUTING + 5 hook ACCEPT + 1 ERROR
    let expected_size = 3 * sz_std + 2 * sz_tp + 5 * sz_std + sz_err;
    assert_eq!(repl.entries_size as usize, expected_size);
    assert_eq!(raw.len(), size_of::<XtReplaceHeader>() + expected_size);

    // Check hook_entry and underflow offsets
    let pre_rules_bytes = 3 * sz_std + 2 * sz_tp;
    assert_eq!(repl.hook_entry[0], 0);
    assert_eq!(repl.underflow[0], pre_rules_bytes as u32);
    for h in 1..NF_INET_NUMHOOKS {
        let expect = (pre_rules_bytes + h * sz_std) as u32;
        assert_eq!(repl.hook_entry[h], expect);
        assert_eq!(repl.underflow[h], expect);
    }

    let base = size_of::<XtReplaceHeader>();
    // Rule 1: -d 127.0.0.0/8 -j RETURN
    let e1: IptEntry = read_struct(raw, base);
    let t1: XtStandardTarget = read_struct(raw, base + sz_ent);
    assert_eq!(e1.ip.dst, [127, 0, 0, 0]);
    assert_eq!(e1.ip.dmsk, [255, 0, 0, 0]);
    assert_eq!(e1.target_offset as usize, sz_ent);
    assert_eq!(e1.next_offset as usize, sz_std);
    assert_eq!(t1.verdict, XT_RETURN);

    // Rule 2: -d 10.88.0.2/32 -j RETURN
    let off2 = base + sz_std;
    let e2: IptEntry = read_struct(raw, off2);
    let t2: XtStandardTarget = read_struct(raw, off2 + sz_ent);
    assert_eq!(e2.ip.dst, TUN_GUEST_IPV4);
    assert_eq!(e2.ip.dmsk, [255; 4]);
    assert_eq!(t2.verdict, XT_RETURN);

    // Rule 3: -p icmp -j DROP
    let off3 = base + 2 * sz_std;
    let e3: IptEntry = read_struct(raw, off3);
    let t3: XtStandardTarget = read_struct(raw, off3 + sz_ent);
    assert_eq!(e3.ip.proto, libc::IPPROTO_ICMP as u16);
    assert_eq!(t3.verdict, VERDICT_DROP);

    // Rule 4: TCP TPROXY rev=1 -> 127.0.0.1:41234
    let off4 = base + 3 * sz_std;
    let e4: IptEntry = read_struct(raw, off4);
    let th4: XtEntryTarget = read_struct(raw, off4 + sz_ent);
    let tp4: XtTproxyTargetInfoV1 = read_struct(raw, off4 + sz_ent + size_of::<XtEntryTarget>());
    assert_eq!(e4.ip.src, TUN_GUEST_IPV4);
    assert_eq!(e4.ip.smsk, [255; 4]);
    assert_eq!(e4.ip.proto, libc::IPPROTO_TCP as u16);
    assert_eq!(&th4.name[..6], b"TPROXY");
    assert_eq!(th4.revision, 1);
    assert_eq!(&tp4.laddr[..4], &[127, 0, 0, 1]);
    assert_eq!(u16::from_be_bytes(tp4.lport), 41234);

    // Rule 5: UDP TPROXY rev=1 -> 127.0.0.1:41235
    let off5 = off4 + sz_tp;
    let e5: IptEntry = read_struct(raw, off5);
    let tp5: XtTproxyTargetInfoV1 = read_struct(raw, off5 + sz_ent + size_of::<XtEntryTarget>());
    assert_eq!(e5.ip.proto, libc::IPPROTO_UDP as u16);
    assert_eq!(u16::from_be_bytes(tp5.lport), 41235);

    // Policy ACCEPT at underflow[0]
    let pol: XtStandardTarget = read_struct(raw, base + repl.underflow[0] as usize + sz_ent);
    assert_eq!(pol.verdict, VERDICT_ACCEPT);

    // ERROR terminator at tail
    let err_off = base + expected_size - sz_err;
    let err_t: XtErrorTarget = read_struct(raw, err_off + sz_ent);
    assert_eq!(&err_t.target.name[..5], b"ERROR");
    assert_eq!(&err_t.errorname[..5], b"ERROR");

    // Reject missing PREROUTING hook
    assert!(build_mangle_replace_v4(0x1e, 4, ctrs.as_mut_ptr(), 1, 2).is_err());
}

#[test]
fn ipt_mangle_v6_exact_binary_layout_and_ip6t_f_proto() {
    let valid_hooks = 0x1fu32;
    let mut ctrs = vec![XtCounters::default(); 5];
    let repl = build_mangle_replace_v6(valid_hooks, 5, ctrs.as_mut_ptr(), 51234, 51235).unwrap();
    let raw = repl.as_bytes();

    let sz_ent = xt_align(size_of::<Ip6tEntry>());
    let sz_std = sz_ent + xt_align(size_of::<XtStandardTarget>());
    let sz_tp = sz_ent + xt_align(size_of::<XtEntryTarget>() + size_of::<XtTproxyTargetInfoV1>());
    assert_eq!(sz_ent, 168);
    assert_eq!(sz_std, 208);
    assert_eq!(sz_tp, 232);
    assert_eq!(repl.num_entries, 11);

    let base = size_of::<XtReplaceHeader>();
    let v6_lo: [u8; 16] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
    let e1: Ip6tEntry = read_struct(raw, base);
    assert_eq!(e1.ipv6.dst, v6_lo);
    assert_eq!(e1.ipv6.dmsk, [0xff; 16]);

    let e2: Ip6tEntry = read_struct(raw, base + sz_std);
    assert_eq!(e2.ipv6.dst, TUN_GUEST_IPV6);

    let e3: Ip6tEntry = read_struct(raw, base + 2 * sz_std);
    assert_eq!(e3.ipv6.proto, libc::IPPROTO_ICMPV6 as u16);
    assert_ne!(e3.ipv6.flags & IP6T_F_PROTO, 0);

    let off4 = base + 3 * sz_std;
    let e4: Ip6tEntry = read_struct(raw, off4);
    let tp4: XtTproxyTargetInfoV1 = read_struct(raw, off4 + sz_ent + size_of::<XtEntryTarget>());
    assert_eq!(e4.ipv6.src, TUN_GUEST_IPV6);
    assert_eq!(e4.ipv6.proto, libc::IPPROTO_TCP as u16);
    assert_ne!(e4.ipv6.flags & IP6T_F_PROTO, 0);
    assert_eq!(tp4.laddr, v6_lo);
    assert_eq!(u16::from_be_bytes(tp4.lport), 51234);

    let off5 = off4 + sz_tp;
    let e5: Ip6tEntry = read_struct(raw, off5);
    let tp5: XtTproxyTargetInfoV1 = read_struct(raw, off5 + sz_ent + size_of::<XtEntryTarget>());
    assert_eq!(e5.ipv6.proto, libc::IPPROTO_UDP as u16);
    assert_ne!(e5.ipv6.flags & IP6T_F_PROTO, 0);
    assert_eq!(u16::from_be_bytes(tp5.lport), 51235);
}

#[test]
fn netlink_redline_guard_and_message_builders() {
    assert!(netns_id_differs((4, 4026531992), (4, 4026531992)).is_err());
    assert!(netns_id_differs((4, 4026531992), (4, 4026532500)).is_ok());

    let m_v4 = build_add_addr_msg(libc::AF_INET as u8, &TUN_GUEST_IPV4, 32);
    let b4 = m_v4.as_bytes();
    let h4: NlMsgHdr = read_struct(b4, 0);
    let a4: IfAddrMsg = read_struct(b4, size_of::<NlMsgHdr>());
    assert_eq!(h4.nlmsg_len as usize, b4.len());
    assert_eq!(a4.ifa_prefixlen, 32);
    assert_eq!(a4.ifa_flags, 0);
    assert_eq!(a4.ifa_scope, 254); // RT_SCOPE_HOST
    assert_eq!(a4.ifa_index, 1);

    let m_v6 = build_add_addr_msg(libc::AF_INET6 as u8, &TUN_GUEST_IPV6, 128);
    let b6 = m_v6.as_bytes();
    let a6: IfAddrMsg = read_struct(b6, size_of::<NlMsgHdr>());
    assert_eq!(a6.ifa_prefixlen, 128);
    assert_eq!(a6.ifa_flags, 0x02); // IFA_F_NODAD
    assert_eq!(a6.ifa_scope, 0); // RT_SCOPE_UNIVERSE

    let r_v6 = build_route_msg(24, libc::AF_INET6 as u8, Some(&TUN_GUEST_IPV6));
    let rb6 = r_v6.as_bytes();
    let rt6: RtMsg = read_struct(rb6, size_of::<NlMsgHdr>());
    assert_eq!(rt6.rtm_type, 2); // RTN_LOCAL
    assert_eq!(rt6.rtm_scope, 0); // RT_SCOPE_UNIVERSE (critical!)
    assert_eq!(rt6.rtm_table, 254); // RT_TABLE_MAIN
}

#[test]
fn ssrf_policy_blocks_host_and_special_ranges_but_allows_fakeip_and_lan() {
    let cache = HostNicCache::new();
    cache.set_test_nics(
        vec![[192, 168, 1, 42]],
        vec![[0x24, 0x0e, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x99]],
    );

    // Blocked IPv4
    for ip in [
        [0, 0, 0, 0],
        [0, 1, 2, 3],
        [127, 0, 0, 1],
        [127, 0, 53, 1],
        TUN_GUEST_IPV4,
        [169, 254, 169, 254],
        [224, 0, 0, 251],
        [240, 0, 0, 1],
        [255, 255, 255, 255],
        [192, 168, 1, 42], // live host NIC IP
    ] {
        assert!(cache.is_disallowed_v4(ip), "expected IPv4 {ip:?} to be blocked");
    }

    // Allowed IPv4 (Clash Fake-IP 198.18.0.0/15, RFC1918 LAN, public)
    for ip in [
        [198, 18, 0, 1],
        [198, 19, 255, 254],
        [192, 168, 1, 1],
        [10, 0, 0, 5],
        [172, 16, 10, 2],
        [1, 1, 1, 1],
    ] {
        assert!(!cache.is_disallowed_v4(ip), "expected IPv4 {ip:?} to be allowed");
    }

    // Blocked IPv6 (including unwrapped ::ffff:a.b.c.d)
    for ip in [
        [0u8; 16],
        [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1],
        TUN_GUEST_IPV6,
        [0xfe, 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1],
        [0xff, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1],
        [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 127, 0, 0, 1],
        [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 192, 168, 1, 42],
        [0x24, 0x0e, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x99],
    ] {
        assert!(cache.is_disallowed_v6(ip), "expected IPv6 {ip:?} to be blocked");
    }

    // Allowed IPv6
    let cf_v6 = Ipv6Addr::new(0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111).octets();
    assert!(!cache.is_disallowed_v6(cf_v6));
    assert!(is_loopback_or_self_ip(IpAddr::V4(Ipv4Addr::from(TUN_GUEST_IPV4))));
    assert!(is_loopback_or_self_ip(IpAddr::V6(Ipv6Addr::from(TUN_GUEST_IPV6))));
}

#[test]
fn dns_steer_pod_hosts_and_rfc4074_aaaa_suppression() {
    let hosts = HashSet::from([String::from("redis")]);
    let q_pod_a = build_dns_query(0x1122, &["redis", "pod", "local"], 1, true);
    let r_pod_a = try_resolve_local(&q_pod_a, &hosts, true).unwrap();
    assert_eq!(&r_pod_a[0..2], &[0x11, 0x22]);
    assert_eq!(r_pod_a[3] & 0x0f, 0); // NOERROR
    assert_eq!(u16::from_be_bytes([r_pod_a[6], r_pod_a[7]]), 1); // ANCOUNT=1
    assert_eq!(&r_pod_a[r_pod_a.len() - 4..], &[127, 0, 0, 1]);

    // RFC 4074: when !has_ipv6, AAAA -> empty NOERROR (RCODE=0, ANCOUNT=0, NEVER NXDOMAIN=3)
    let q_aaaa = build_dns_query(0x3344, &["example", "com"], 28, true);
    assert_eq!(parse_dns_question(&q_aaaa).unwrap().qname, "example.com");
    let r_nodata = try_resolve_local(&q_aaaa, &hosts, false).unwrap();
    assert_eq!(&r_nodata[0..2], &[0x33, 0x44]);
    assert_eq!(r_nodata[2] & 0x81, 0x81); // QR=1, RD=1 preserved
    assert_eq!(r_nodata[3] & 0x0f, 0); // RCODE=NOERROR (0), NOT NXDOMAIN (3)
    assert_eq!(u16::from_be_bytes([r_nodata[6], r_nodata[7]]), 0); // ANCOUNT=0

    // When has_ipv6 == true, AAAA passes through to upstream
    assert!(try_resolve_local(&q_aaaa, &hosts, true).is_none());

    // A query for external host passes through to upstream even when !has_ipv6
    let q_a = build_dns_query(0x5566, &["example", "com"], 1, true);
    assert!(try_resolve_local(&q_a, &hosts, false).is_none());
}

#[test]
fn mirror_proc_net_tcp_strict_anyip_filter_and_cap() {
    let tcp4 = "\
  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 00000000:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000  8001 0 1
   1: 0100007F:0BB8 00000000:0000 0A 00000000:00000000 00:00000000 00000000  8001 0 2
   2: 08080808:2328 00000000:0000 0A 00000000:00000000 00:00000000 00000000  8001 0 3
   3: 0200580A:2329 00000000:0000 0A 00000000:00000000 00:00000000 00000000  8001 0 4
   4: 0100007F:0050 00000000:0000 0A 00000000:00000000 00:00000000 00000000  8001 0 5
   5: 0100007F:1F91 00000000:0000 01 00000000:00000000 00:00000000 00000000  8001 0 6
   6: 0135007F:0035 00000000:0000 0A 00000000:00000000 00:00000000 00000000  8001 0 7
   7: 0100007F:1F92 00000000:0000 0A 00000000:00000000 00:00000000 00000000  8001 0 8
";
    let tcp6 = "\
  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode
   0: 00000000000000000000000000000000:1388 00000000000000000000000000000000:0000 0A 0:0 0:0 0 0 0 1
   1: 00000000000000000000000001000000:1389 00000000000000000000000000000000:0000 0A 0:0 0:0 0 0 0 2
   2: 0000000000000000FFFF00000100007F:138A 00000000000000000000000000000000:0000 0A 0:0 0:0 0 0 0 3
   3: 61AE88FD000000000000000002000000:138B 00000000000000000000000000000000:0000 0A 0:0 0:0 0 0 0 4
";
    assert_eq!(parse_proc_net_tcp_lines(tcp4, false), vec![8080, 3000, 8082]);
    assert_eq!(parse_proc_net_tcp_lines(tcp6, true), vec![5000, 5001, 5002]);

    let internal = HashSet::from([8082u16]);
    let excluded = HashSet::from([3000u16]);
    let merged = merge_discovered_ports(tcp4, tcp6, &internal, &excluded);
    assert_eq!(merged.keys().copied().collect::<Vec<_>>(), vec![5000, 5001, 5002, 8080]);
    assert!(merged[&8080].has_v4 && !merged[&8080].has_v6);
    assert!(!merged[&5001].has_v4 && merged[&5001].has_v6);

    // Cap enforcement at 64 ports
    let mut many = String::from("  sl local_address rem_address st\n");
    for p in 2000u16..2090u16 {
        many.push_str(&format!("   0: 0100007F:{p:04X} 00000000:0000 0A\n"));
    }
    let capped = merge_discovered_ports(&many, "", &HashSet::new(), &HashSet::new());
    assert_eq!(capped.len(), MAX_MIRRORED_PORTS);
}

#[test]
fn broker_wire_encoding_and_persistent_reconnect_roundtrip() {
    let req4 = encode_mint_request(
        NET_RELAY_OP_MINT_TCP,
        42,
        Some(SocketAddr::from(([1, 1, 1, 1], 443))),
        0,
    );
    assert_eq!(req4[0], NET_RELAY_OP_MINT_TCP);
    assert_eq!(u32::from_be_bytes([req4[1], req4[2], req4[3], req4[4]]), 42);
    assert_eq!(req4[5], NET_RELAY_AF_INET);
    assert_eq!(&req4[6..10], &[1, 1, 1, 1]);
    assert_eq!(&req4[10..22], &[0u8; 12]);
    assert_eq!(u16::from_be_bytes([req4[22], req4[23]]), 443);

    let req_u6 = encode_mint_request(NET_RELAY_OP_MINT_UDP_EIM, 7, None, NET_RELAY_AF_INET6);
    assert_eq!(req_u6[0], NET_RELAY_OP_MINT_UDP_EIM);
    assert_eq!(req_u6[5], NET_RELAY_AF_INET6);
    assert_eq!(decode_mint_reply_header(&[0x00, 0, 0, 0, 9]), (0, 9));

    // Mock App broker server testing handshake, SCM_RIGHTS FD delivery, and auto-reconnect.
    let sock_path = std::env::temp_dir()
        .join(format!("aegis_tproxy_brk_test_{}.sock", std::process::id()));
    let _ = std::fs::remove_file(&sock_path);
    let listener = UnixListener::bind(&sock_path).unwrap();
    let token = "a".repeat(64);
    let tok_srv = token.clone();

    let srv = thread::spawn(move || {
        for conn_idx in 0..2 {
            let (mut s, _) = listener.accept().unwrap();
            let mut tb = [0u8; 64];
            s.read_exact(&mut tb).unwrap();
            assert_eq!(&tb, tok_srv.as_bytes());
            s.write_all(&tb).unwrap();

            let mut req = [0u8; 24];
            s.read_exact(&mut req).unwrap();
            if conn_idx == 0 {
                let (p_rd, _p_wr) = crate::sys::pipe2_cloexec().unwrap();
                let payload = [NET_RELAY_STATUS_OK, 0, 0, 0, 5];
                crate::unix_util::send_fds_raw(s.as_raw_fd(), &[p_rd.as_raw_fd()], &payload).unwrap();
                // Close connection after first reply to force client auto-reconnect on next job!
                drop(s);
            } else {
                let payload = [NET_RELAY_STATUS_SSRF_BLOCKED, 0, 0, 0, 6];
                s.write_all(&payload).unwrap();
            }
        }
    });

    // SAFETY: `geteuid(2)` takes no arguments and always succeeds.
    let my_uid = unsafe { libc::geteuid() };
    let relay_cfg = Arc::new(Mutex::new(Some(NetRelayConfig {
        sock_path: sock_path.to_string_lossy().into_owned(),
        token,
        expected_app_uid: my_uid,
    })));
    let nics = HostNicCache::new();
    let (res_tx, res_rx) = mpsc::channel();
    let (_wk_rd, wk_wr) = crate::unix_util::WakePipe::new().unwrap().into_parts();
    let pool = BrokerPool::start(1, relay_cfg, nics, res_tx, Arc::new(Mutex::new(Some(wk_wr)))).unwrap();

    // Job 1: OK + 1 OwnedFd
    assert!(pool.submit(BrokerJob::MintTcp {
        flow_id: 10,
        inst_id: 1,
        orig_dst: SocketAddr::from(([1, 1, 1, 1], 443)),
    }));
    match res_rx.recv_timeout(Duration::from_secs(3)).unwrap() {
        BrokerResult::TcpMinted { flow_id: 10, res: Ok(rep) } => {
            assert_eq!(rep.status, NET_RELAY_STATUS_OK);
            assert_eq!(rep.net_gen, 5);
            assert!(rep.fd.is_some());
        }
        other => panic!("unexpected broker result 1: {other:?}"),
    }

    // Job 2: Exercises auto-reconnect when server closed conn 0
    assert!(pool.submit(BrokerJob::MintUdpEim {
        session_id: 20,
        inst_id: 1,
        af: NET_RELAY_AF_INET,
    }));
    match res_rx.recv_timeout(Duration::from_secs(3)).unwrap() {
        BrokerResult::UdpMinted { session_id: 20, res: Ok(rep) } => {
            assert_eq!(rep.status, NET_RELAY_STATUS_SSRF_BLOCKED);
            assert_eq!(rep.net_gen, 6);
            assert!(rep.fd.is_none());
        }
        other => panic!("unexpected broker result 2: {other:?}"),
    }

    pool.stop();
    let _ = srv.join();
    let _ = std::fs::remove_file(&sock_path);

    // Direct recv_broker_reply test over socketpair with 1 FD
    let (sp0, sp1) = crate::sys::socketpair_unix_cloexec(libc::SOCK_STREAM).unwrap();
    let (pr, _pw) = crate::sys::pipe2_cloexec().unwrap();
    crate::unix_util::send_fds_raw(sp0.as_raw_fd(), &[pr.as_raw_fd()], &[0, 0, 0, 0, 7]).unwrap();
    let rep = recv_broker_reply(sp1.as_raw_fd()).unwrap();
    assert_eq!(rep.status, 0);
    assert_eq!(rep.net_gen, 7);
    assert!(rep.fd.is_some());
}
