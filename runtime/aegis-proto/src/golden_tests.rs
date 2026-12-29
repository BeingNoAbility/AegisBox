use super::*;

#[test]
fn host_reserve_and_safe_max_disk_gb_bounds() {
    let gib = 1024u64 * 1024 * 1024;
    // Production 256 GiB phone -> 10% = 25.6 GiB reserve
    let res256 = host_data_reserve_bytes(256 * gib);
    assert_eq!(res256, (256 * gib / 100) * 10);
    // 64 GiB phone -> max(8 GiB, 6.4 GiB) = 8 GiB
    assert_eq!(host_data_reserve_bytes(64 * gib), 8 * gib);
    // Small 16 GiB AVD -> max(1 GiB, 1.6 GiB) = 1.6 GiB
    assert_eq!(host_data_reserve_bytes(16 * gib), (16 * gib / 100) * 10);
    // Safe max calculation caps properly and never underflows
    assert_eq!(compute_safe_max_disk_gb(64 * gib, 20 * gib, DISK_LINUX_MAX_GB), 12);
    assert_eq!(compute_safe_max_disk_gb(64 * gib, 5 * gib, DISK_LINUX_MAX_GB), 0);
    assert_eq!(compute_safe_max_disk_gb(512 * gib, 400 * gib, DISK_LINUX_MAX_GB), 256);
    assert_eq!(compute_safe_max_disk_gb(512 * gib, 400 * gib, DISK_OCI_VOLUME_MAX_GB), 128);
}

#[test]
fn pty_framing_constants_match_wire_protocol() {
    assert_eq!(PTY_MSG_DATA, 0x01);
    assert_eq!(PTY_MSG_RESIZE, 0x02);
    assert_eq!(PTY_MSG_EXIT, 0x03);
    assert_eq!(PTY_MSG_RESET_TTY, 0x04);
}

#[test]
fn launch_presenter_dpi_defaults_to_96_and_roundtrips() {
    let legacy_json = r#"{"op":"launch_presenter","id":1,"display_sock_path":"/d.sock","presenter_bin":"/p.so","width":1920,"height":1080,"token":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#;
    let decoded: ControlRequest = serde_json::from_str(legacy_json).unwrap();
    match decoded {
        ControlRequest::LaunchPresenter { dpi, refresh_hz, test_pattern, .. } => {
            assert_eq!(dpi, 96);
            assert_eq!(refresh_hz, None);
            assert!(!test_pattern);
        }
        _ => panic!("expected LaunchPresenter"),
    }

    let custom = ControlRequest::LaunchPresenter {
        id: 2,
        display_sock_path: "/d2.sock".into(),
        presenter_bin: "/p.so".into(),
        width: 2480,
        height: 1116,
        token: "b".repeat(64),
        test_pattern: false,
        refresh_hz: Some(120),
        dpi: 192,
    };
    let encoded = serde_json::to_string(&custom).unwrap();
    assert!(encoded.contains("\"dpi\":192"));
    let roundtrip: ControlRequest = serde_json::from_str(&encoded).unwrap();
    match roundtrip {
        ControlRequest::LaunchPresenter { width, height, dpi, refresh_hz, .. } => {
            assert_eq!((width, height, dpi, refresh_hz), (2480, 1116, 192, Some(120)));
        }
        _ => panic!("expected LaunchPresenter"),
    }
}

#[test]
fn cross_language_golden_rpc_contract_parses_strictly() {
    let raw = include_str!("../../../docs/contracts/golden_rpc.json");
    let root: serde_json::Value = serde_json::from_str(raw).expect("valid golden_rpc.json");
    let reqs = root["requests"].as_object().expect("requests object");
    assert!(reqs.len() >= 8);
    for (name, val) in reqs {
        let decoded: ControlRequest = serde_json::from_value(val.clone())
            .unwrap_or_else(|e| panic!("golden request '{name}' failed Rust deserialize: {e}"));
        let reencoded = serde_json::to_value(&decoded).expect("re-serialize request");
        assert_eq!(reencoded["op"], val["op"], "op tag drifted for {name}");
    }
    let resps = root["responses"].as_object().expect("responses object");
    for (name, val) in resps {
        let decoded: ControlResponse = serde_json::from_value(val.clone())
            .unwrap_or_else(|e| panic!("golden response '{name}' failed Rust deserialize: {e}"));
        let reencoded = serde_json::to_value(&decoded).expect("re-serialize response");
        assert_eq!(reencoded["status"], val["status"], "status tag drifted for {name}");
    }
}
