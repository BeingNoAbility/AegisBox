use aegis_proto::{OciPortMapping, OciPortProtocol};
use std::collections::HashSet;

use super::dns::{try_resolve_pod_dns, try_suppress_aaaa_noerror};
use super::{
    extract_proxy_port, rewrite_proxy_url_for_netns, validate_port_slice, MAX_PUBLISHED_PORTS,
};

fn build_dns_query(name: &str, qtype: u16) -> Vec<u8> {
    let mut q = vec![
        0x12, 0x34, // ID
        0x01, 0x00, // RD=1
        0x00, 0x01, // QDCOUNT=1
        0x00, 0x00, // ANCOUNT=0
        0x00, 0x00, // NSCOUNT=0
        0x00, 0x00, // ARCOUNT=0
    ];
    for label in name.split('.') {
        q.push(label.len() as u8);
        q.extend_from_slice(label.as_bytes());
    }
    q.push(0);
    q.extend_from_slice(&qtype.to_be_bytes());
    q.extend_from_slice(&1u16.to_be_bytes()); // IN
    q
}

#[test]
fn pod_dns_resolves_sibling_a_local_suffixes_and_nodata_aaaa_srv() {
    let mut hosts = HashSet::new();
    hosts.insert("db".into());
    hosts.insert("redis".into());

    for qname in ["db", "DB", "db.local", "redis.pod.local"] {
        let q_a = build_dns_query(qname, 1);
        let resp_a = try_resolve_pod_dns(&q_a, &hosts).expect("A query must resolve locally");
        assert_eq!(resp_a[0..2], [0x12, 0x34]);
        assert_eq!(resp_a[7], 1); // ANCOUNT=1
        assert_eq!(&resp_a[resp_a.len() - 4..], &[127, 0, 0, 1]);
    }

    let q_aaaa = build_dns_query("db", 28);
    let resp_aaaa =
        try_resolve_pod_dns(&q_aaaa, &hosts).expect("db AAAA must return NOERROR NODATA");
    assert_eq!(resp_aaaa[3] & 0x0F, 0); // NOERROR
    assert_eq!(resp_aaaa[7], 0); // ANCOUNT=0

    let q_srv = build_dns_query("db", 33);
    let resp_srv =
        try_resolve_pod_dns(&q_srv, &hosts).expect("db SRV must return NOERROR NODATA");
    assert_eq!(resp_srv[3] & 0x0F, 0);
    assert_eq!(resp_srv[7], 0);

    // External hostnames return None (forwarded upstream)
    assert!(try_resolve_pod_dns(&build_dns_query("example.com", 1), &hosts).is_none());
    // Empty host table returns None
    assert!(try_resolve_pod_dns(&build_dns_query("db", 1), &HashSet::new()).is_none());
}

#[test]
fn pod_dns_rejects_malformed_truncated_and_compressed_queries() {
    let mut hosts = HashSet::new();
    hosts.insert("db".into());

    // Too short
    assert!(try_resolve_pod_dns(&[0u8; 10], &hosts).is_none());
    // QDCOUNT != 1
    let mut bad_qd = build_dns_query("db", 1);
    bad_qd[5] = 2;
    assert!(try_resolve_pod_dns(&bad_qd, &hosts).is_none());
    // Truncated label length
    let mut trunc = build_dns_query("db", 1);
    trunc[12] = 50;
    assert!(try_resolve_pod_dns(&trunc, &hosts).is_none());
    // Pointer compression in question label (0xC0)
    let mut ptr = build_dns_query("db", 1);
    ptr[12] = 0xC0;
    assert!(try_resolve_pod_dns(&ptr, &hosts).is_none());
    // Non-IN QCLASS
    let mut bad_cls = build_dns_query("db", 1);
    let len = bad_cls.len();
    bad_cls[len - 1] = 3; // CH
    assert!(try_resolve_pod_dns(&bad_cls, &hosts).is_none());
}

#[test]
fn suppress_aaaa_returns_rfc4074_noerror_nodata_and_passes_other_qtypes() {
    let q_aaaa = build_dns_query("example.com", 28);
    let resp = try_suppress_aaaa_noerror(&q_aaaa).expect("AAAA must be suppressed");
    assert_eq!(resp[0..2], [0x12, 0x34]); // ID preserved
    assert_eq!(resp[2], 0x81); // QR=1, RD=1 preserved
    assert_eq!(resp[3], 0x80); // RA=1, RCODE=NOERROR (0)
    assert_eq!(&resp[4..12], &[0, 1, 0, 0, 0, 0, 0, 0]); // QD=1, AN=NS=AR=0
    assert_eq!(resp.len(), q_aaaa.len());

    // Non-AAAA types pass through (None)
    assert!(try_suppress_aaaa_noerror(&build_dns_query("example.com", 1)).is_none());
    assert!(try_suppress_aaaa_noerror(&build_dns_query("example.com", 16)).is_none());
    // Trailing EDNS0 OPT record in query is safely stripped in synthesized NODATA reply
    let mut with_opt = build_dns_query("dual.example.org", 28);
    with_opt[11] = 1; // ARCOUNT=1
    with_opt.extend_from_slice(&[0x00, 0x00, 0x29, 0x04, 0xD0, 0, 0, 0, 0, 0, 0]);
    let stripped = try_suppress_aaaa_noerror(&with_opt).expect("AAAA+OPT suppressed");
    assert_eq!(stripped[11], 0); // ARCOUNT zeroed
    assert_eq!(stripped.len(), build_dns_query("dual.example.org", 28).len());
    // Rejects malformed / non-standard-query packets
    assert!(try_suppress_aaaa_noerror(&[0u8; 10]).is_none());
    let mut qr_resp = build_dns_query("example.com", 28);
    qr_resp[2] |= 0x80; // QR=1
    assert!(try_suppress_aaaa_noerror(&qr_resp).is_none());
}

#[test]
fn extract_and_rewrite_proxy_url_for_netns_handles_auth_and_schemes() {
    assert_eq!(
        extract_proxy_port(Some("http://aegis:secret@127.0.0.1:45678")),
        Some(45678)
    );
    assert_eq!(
        extract_proxy_port(Some("socks5h://127.0.0.1:1080/")),
        Some(1080)
    );
    assert_eq!(extract_proxy_port(Some("http://192.168.1.1:8080")), None);
    assert_eq!(extract_proxy_port(Some("http://127.0.0.1:0")), None);
    assert_eq!(extract_proxy_port(None), None);

    assert_eq!(
        rewrite_proxy_url_for_netns("http://aegis:pw@127.0.0.1:45678", 39001).as_deref(),
        Some("http://aegis:pw@127.0.53.2:39001")
    );
    assert_eq!(
        rewrite_proxy_url_for_netns("socks5h://127.0.0.1:1080", 39002).as_deref(),
        Some("socks5h://127.0.53.2:39002")
    );
    assert_eq!(
        rewrite_proxy_url_for_netns("https://127.0.0.1:8443", 39003),
        None
    );
}

#[test]
fn validate_port_slice_enforces_privileged_duplicates_and_caps() {
    // Same host port allowed on TCP + UDP simultaneously!
    let ok_pair = vec![
        OciPortMapping {
            host_port: 15353,
            container_port: 53,
            protocol: OciPortProtocol::Tcp,
            bind_lan: false,
        },
        OciPortMapping {
            host_port: 15353,
            container_port: 53,
            protocol: OciPortProtocol::Udp,
            bind_lan: false,
        },
    ];
    assert!(validate_port_slice(&ok_pair).is_ok());

    // Duplicate same-protocol port rejected
    let dup = vec![ok_pair[0].clone(), ok_pair[0].clone()];
    assert!(validate_port_slice(&dup).is_err());

    // Privileged port (< 1024) rejected
    assert!(validate_port_slice(&[OciPortMapping {
        host_port: 80,
        container_port: 80,
        protocol: OciPortProtocol::Tcp,
        bind_lan: false,
    }])
    .is_err());

    // Zero container port rejected
    assert!(validate_port_slice(&[OciPortMapping {
        host_port: 8080,
        container_port: 0,
        protocol: OciPortProtocol::Tcp,
        bind_lan: false,
    }])
    .is_err());

    // Exceeding MAX_PUBLISHED_PORTS rejected
    let too_many: Vec<OciPortMapping> = (0..=MAX_PUBLISHED_PORTS)
        .map(|i| OciPortMapping {
            host_port: 10000 + i as u16,
            container_port: 80,
            protocol: OciPortProtocol::Tcp,
            bind_lan: false,
        })
        .collect();
    assert!(validate_port_slice(&too_many).is_err());
}
