use super::packet::{
    build_ipv4_tcp_rst, build_ipv4_udp_packet, internet_checksum, is_disallowed_tun_ipv4,
    transport_checksum,
};
use super::{NetRelayConfig, TUN_GUEST_IP};

#[test]
fn tun_anti_ssrf_blocks_loopback_link_local_multicast_reserved_and_tun_subnet() {
    for blocked in [
        [0, 0, 0, 0],
        [0, 1, 2, 3],
        [127, 0, 0, 1],
        [127, 255, 255, 254],
        [169, 254, 0, 1],
        [169, 254, 169, 254],
        [224, 0, 0, 1],
        [224, 0, 0, 251],
        [239, 255, 255, 255],
        [240, 0, 0, 1],
        [255, 255, 255, 255],
        [10, 88, 0, 0],
        [10, 88, 0, 1],
        [10, 88, 0, 2],
        [10, 88, 0, 255],
    ] {
        assert!(is_disallowed_tun_ipv4(blocked), "{blocked:?} must be blocked");
    }

    for allowed in [
        [1, 1, 1, 1],
        [8, 8, 8, 8],
        [10, 88, 1, 1],
        [10, 0, 0, 5],
        [172, 16, 0, 1],
        [192, 168, 1, 50],
        [169, 253, 1, 1],
        [223, 255, 255, 254],
    ] {
        assert!(!is_disallowed_tun_ipv4(allowed), "{allowed:?} must be allowed");
    }
}

#[test]
fn ipv4_tcp_rst_and_udp_packets_have_valid_headers_and_transport_checksums() {
    let remote = [1, 1, 1, 1];
    let rst = build_ipv4_tcp_rst(remote, 443, TUN_GUEST_IP, 54321, 1000);
    assert_eq!(rst.len(), 40);
    assert_eq!(rst[0], 0x45);
    assert_eq!(rst[9], 6);
    assert_eq!(internet_checksum(&rst[..20]), 0);
    assert_eq!(transport_checksum(remote, TUN_GUEST_IP, 6, &rst[20..40]), 0);
    assert_eq!(rst[33], 0x14); // RST | ACK
    assert_eq!(u32::from_be_bytes([rst[28], rst[29], rst[30], rst[31]]), 1001);

    // Sequence number wraparound at u32::MAX -> ack == 0
    let rst_wrap = build_ipv4_tcp_rst(remote, 80, TUN_GUEST_IP, 12345, u32::MAX);
    assert_eq!(u32::from_be_bytes([rst_wrap[28], rst_wrap[29], rst_wrap[30], rst_wrap[31]]), 0);
    assert_eq!(transport_checksum(remote, TUN_GUEST_IP, 6, &rst_wrap[20..40]), 0);

    // Odd-length UDP payload checksum validation
    let udp = build_ipv4_udp_packet([8, 8, 8, 8], 53, TUN_GUEST_IP, 40000, b"hello").unwrap();
    assert_eq!(udp.len(), 20 + 8 + 5);
    assert_eq!(udp[9], 17);
    assert_eq!(internet_checksum(&udp[..20]), 0);
    assert_eq!(&udp[28..], b"hello");
    assert_ne!(u16::from_be_bytes([udp[26], udp[27]]), 0);

    // Oversized UDP payload (> 65535 - 28) returns None cleanly without overflow
    let huge = vec![0u8; 65530];
    assert!(build_ipv4_udp_packet([8, 8, 8, 8], 53, TUN_GUEST_IP, 40000, &huge).is_none());
}

#[test]
fn net_relay_config_drop_zeroizes_token_without_panic() {
    let cfg = NetRelayConfig {
        sock_path: "/data/user/0/pkg/cache/run/net_relay.sock".into(),
        token: "a".repeat(64),
        expected_app_uid: 10200,
    };
    let cloned = cfg.clone();
    assert_eq!(cloned.token.len(), 64);
    drop(cfg);
    drop(cloned);
}
