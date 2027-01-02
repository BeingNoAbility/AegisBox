use super::*;

fn sample_start_params() -> StartInstanceParams {
    StartInstanceParams {
        id: 1,
        name: "alpine-dev".into(),
        image_path: "/data/user/0/io.github.beingnoability.aegisbox/files/vault/instances/1/rootfs.img".into(),
        overlay_delta_path: None,
        host_socket_dir: "/data/user/0/io.github.beingnoability.aegisbox/cache/run/ct_1".into(),
        memory_limit_mb: Some(2048),
        gpu_mode: GpuMode::Track1AdrenoTurnip,
        driver_overlay_dir: Some("/data/user/0/io.github.beingnoability.aegisbox/files/vault/drivers/turnip".into()),
        app_dns_port: Some(5353),
        helper_bin_dir: "/data/app/~~abc/io.github.beingnoability.aegisbox-xyz/lib/arm64".into(),
        audio_token: Some("a".repeat(64)),
        sudo_policy: SudoPolicy::RequireToken,
        sudo_token: Some("b".repeat(64)),
        proxy_url: Some("http://aegis:tok@127.0.0.1:41234".into()),
        power_profile: PowerProfile::Performance,
        oci: None,
        net_relay_sock_path: None,
        net_relay_token: None,
        enable_oci_ctl: true,
        oci_ctl_token: Some("c".repeat(64)),
        timezone: Some("Asia/Shanghai".into()),
        tz_posix: Some("UTC-8".into()),
        locale: Some("zh_CN.UTF-8".into()),
        desktop_network_mode: DesktopNetworkMode::Transparent,
        published_ports: vec![OciPortMapping {
            host_port: 2222,
            container_port: 2222,
            protocol: OciPortProtocol::Tcp,
            bind_lan: false,
        }],
    }
}

#[test]
fn uid_and_security_constants_never_collide_with_android() {
    assert_eq!(instance_uid(1), 8001);
    assert_ne!(instance_uid(1), 1000); // Never AID_SYSTEM!
    assert!((instance_uid(1) % ANDROID_AID_USER_OFFSET) < ANDROID_AID_APP_START);
    assert_eq!(DESKTOP_MAX_INSTANCE_ID, 999);
    assert_eq!(DAEMON_PROTOCOL_REV, 8);
    assert_eq!(PROCFS_HIDEPID_GID, 65533); // Non-zero unused gid
    assert_eq!(NOBODY_UID_GID, 65534);
    assert_eq!(AID_INET_GID, 3003);
    assert_eq!(DNS_FORWARD_BIND_ADDR, "127.0.53.1:53");
    assert_eq!(HOST_DATA_MIN_RESERVE_BYTES, 8 * 1024 * 1024 * 1024);
    assert_eq!(HOST_DATA_MIN_RESERVE_PCT, 10);
    assert_eq!(GpuMode::default(), GpuMode::Auto);
    assert_eq!(PowerProfile::default(), PowerProfile::Balanced);
    assert_eq!(SudoPolicy::default(), SudoPolicy::Passwordless);
    assert_eq!(DesktopNetworkMode::default(), DesktopNetworkMode::Transparent);
}

#[test]
fn instance_uid_computation_and_saturation() {
    assert_eq!(instance_uid(0), 8000);
    assert_eq!(instance_uid(42), 8042);
    assert_eq!(instance_uid(DESKTOP_MAX_INSTANCE_ID), 8999);
    assert_eq!(instance_uid(u32::MAX), u32::MAX);
}

#[test]
fn oci_uid_blocks_strictly_avoid_android_and_hidepid_ranges() {
    for inst_id in 100..500u32 {
        let (base, max) = oci_uid_block_for_instance(inst_id);
        assert!(
            is_valid_oci_uid_block(base, max),
            "invalid block for {inst_id}: {base}..={max}"
        );
        assert!(base >= 200_008_000 && max <= 1_999_908_099);
        assert!(max < i32::MAX as u32);
        assert_eq!(base % ANDROID_AID_USER_OFFSET, OCI_APPID_OFFSET);
        assert_eq!(base / ANDROID_AID_USER_OFFSET, max / ANDROID_AID_USER_OFFSET);
        assert!((base % ANDROID_AID_USER_OFFSET) < ANDROID_AID_APP_START);
        assert!((max % ANDROID_AID_USER_OFFSET) < ANDROID_AID_APP_START);
    }
    // Check first slot, upper-bound slot, and clean wraparound
    assert_eq!(oci_uid_block_for_instance(100), (200_008_000, 200_008_099));
    let (last_base, last_max) = oci_uid_block_for_instance(100 + OCI_SYNTH_USER_SLOTS - 1);
    assert_eq!((last_base, last_max), (1_999_908_000, 1_999_908_099));
    assert!(is_valid_oci_uid_block(last_base, last_max));
    assert_eq!(
        oci_uid_block_for_instance(100 + OCI_SYNTH_USER_SLOTS),
        (200_008_000, 200_008_099)
    );
}

#[test]
fn is_valid_oci_uid_block_exhaustive_boundaries() {
    // Exact min & max synthetic UserId slots accepted
    assert!(is_valid_oci_uid_block(200_008_000, 200_008_099));
    assert!(is_valid_oci_uid_block(200_108_000, 200_108_099));
    assert!(is_valid_oci_uid_block(1_999_908_000, 1_999_908_099));

    // Legacy 61000..=88999 range MUST be rejected!
    for legacy_base in (61_000..=88_900).step_by(100) {
        assert!(
            !is_valid_oci_uid_block(legacy_base, legacy_base + 99),
            "legacy base {legacy_base} must be rejected"
        );
    }

    // Android AID_SYSTEM (1000), User 0 8000, AID_APP 10000..=19999, hidepid 65533, real Android users
    for (b, m) in [
        (0, 99),
        (1000, 1099),
        (8000, 8099),
        (10_000, 10_099),
        (19_900, 19_999),
        (60_000, 60_099),
        (65_500, 65_599),
        (65_533, 65_632),
        (90_000, 90_099),
        (108_000, 108_099),
        (1_008_000, 1_008_099),
        (15_008_000, 15_008_099),
        (99_908_000, 99_908_099),
        (199_908_000, 199_908_099), // just below synthetic user 2000
        (2_000_008_000, 2_000_008_099), // just above synthetic user 19999
        (200_008_001, 200_008_100), // unaligned appId
        (200_010_000, 200_010_099), // appId >= AID_APP_START (10000)
        (200_008_000, 200_008_098), // width 99
        (200_008_000, 200_008_100), // width 101
        (200_008_099, 200_008_000), // inverted
        (200_099_950, 200_100_049), // crosses UserId boundary
        (i32::MAX as u32, (i32::MAX as u32) + 99),
        (u32::MAX - 99, u32::MAX),
    ] {
        assert!(
            !is_valid_oci_uid_block(b, m),
            "block {b}..={m} must be rejected"
        );
    }
}

#[test]
fn is_allowed_oci_uid_and_gid_strict_separation() {
    let (base, max) = (200_008_000, 200_008_099);

    // Allowed UIDs: 0, 65534, [base..=max]
    assert!(is_allowed_oci_uid(0, base, max));
    assert!(is_allowed_oci_uid(NOBODY_UID_GID, base, max));
    assert!(is_allowed_oci_uid(base, base, max));
    assert!(is_allowed_oci_uid(base + 42, base, max));
    assert!(is_allowed_oci_uid(max, base, max));

    // Forbidden UIDs: AID_INET (3003), AID_SYSTEM (1000), hidepid (65533), adjacent bounds, legacy
    for bad in [1, 1000, AID_INET_GID, 8000, 10001, 60001, 61000, PROCFS_HIDEPID_GID, base - 1, max + 1] {
        assert!(!is_allowed_oci_uid(bad, base, max), "uid {bad} must be denied");
    }

    // Allowed GIDs: 0, 3003 (AID_INET), 65534, [base..=max]
    assert!(is_allowed_oci_gid(0, base, max));
    assert!(is_allowed_oci_gid(AID_INET_GID, base, max));
    assert!(is_allowed_oci_gid(NOBODY_UID_GID, base, max));
    assert!(is_allowed_oci_gid(base, base, max));
    assert!(is_allowed_oci_gid(max, base, max));

    // Forbidden GIDs: 1000, 3009, 65533, legacy, out of block
    for bad in [1, 1000, 3009, 8000, 10001, 61000, PROCFS_HIDEPID_GID, base - 1, max + 1] {
        assert!(!is_allowed_oci_gid(bad, base, max), "gid {bad} must be denied");
    }
}

#[test]
fn control_rpc_core_variants_roundtrip() {
    let cases: Vec<(ControlRequest, &str)> = vec![
        (ControlRequest::Auth { token: "t".repeat(64) }, "\"op\":\"auth\""),
        (ControlRequest::Ping, "\"op\":\"ping\""),
        (ControlRequest::Probe, "\"op\":\"probe\""),
        (ControlRequest::ListInstances, "\"op\":\"list_instances\""),
        (ControlRequest::UpdateDnsPort { port: 5353 }, "\"op\":\"update_dns_port\""),
        (
            ControlRequest::FormatExt4 {
                image_path: "/data/user/0/pkg/files/vault/instances/1/rootfs.img".into(),
                label: "aegis1".into(),
                reserved_blocks_pct: 1,
            },
            "\"op\":\"format_ext4\"",
        ),
        (
            ControlRequest::ResizeImage {
                target: ResizeTarget::InstanceRootfs {
                    id: 1,
                    image_path: "/data/user/0/pkg/files/vault/instances/inst_1/rootfs.img".into(),
                },
                new_size_gb: 64,
            },
            "\"op\":\"resize_image\"",
        ),
        (
            ControlRequest::TrimImage {
                target: ResizeTarget::OciVolume {
                    volume_name: "pgdata".into(),
                    volume_image_path: "/data/user/0/pkg/files/vault/volumes/pgdata.img".into(),
                },
            },
            "\"op\":\"trim_image\"",
        ),
        (
            ControlRequest::ExtractRootfs {
                image_path: "/img".into(),
                tar_path: "/tar".into(),
                inst_id: 2,
                username: "aegis".into(),
            },
            "\"op\":\"extract_rootfs\"",
        ),
        (ControlRequest::StopInstance { id: 1 }, "\"op\":\"stop_instance\""),
        (ControlRequest::FreezeInstance { id: 1 }, "\"op\":\"freeze_instance\""),
        (ControlRequest::ThawInstance { id: 1 }, "\"op\":\"thaw_instance\""),
        (ControlRequest::TrimInstance { id: 1 }, "\"op\":\"trim_instance\""),
        (
            ControlRequest::ExecCommand {
                id: 1,
                lane_b: true,
                argv: vec!["/bin/sh".into(), "-c".into(), "id".into()],
                cwd: Some("/".into()),
            },
            "\"op\":\"exec_command\"",
        ),
        (
            ControlRequest::ExecStream {
                id: 1,
                lane_b: true,
                argv: vec!["/bin/sh".into(), "-c".into(), "apk add xfce4".into()],
                cwd: Some("/".into()),
                stream_socket_path: "/data/user/0/pkg/cache/run/exec_1.sock".into(),
                token: "a".repeat(64),
                exclusive: true,
            },
            "\"op\":\"exec_stream\"",
        ),
        (
            ControlRequest::RefreshXlorieXkb { id: 1 },
            "\"op\":\"refresh_xlorie_xkb\"",
        ),
        (
            ControlRequest::OpenPty {
                id: 1,
                pty_socket_path: "/run/pty.sock".into(),
                cols: 120,
                rows: 40,
                shell: Some("/bin/bash".into()),
            },
            "\"op\":\"open_pty\"",
        ),
        (ControlRequest::ListPods, "\"op\":\"list_pods\""),
        (ControlRequest::StopPod { pod_id: "p1".into() }, "\"op\":\"stop_pod\""),
        (
            ControlRequest::UpdateNetRelay {
                sock_path: Some("/run/net.sock".into()),
                token: Some("f".repeat(64)),
            },
            "\"op\":\"update_net_relay\"",
        ),
        (
            ControlRequest::UpdateVpnProxyBridge {
                sock_path: Some("/run/vpn_proxy.sock".into()),
                token: Some("e".repeat(64)),
            },
            "\"op\":\"update_vpn_proxy_bridge\"",
        ),
        (
            ControlRequest::UpdateHostNetworkState {
                has_ipv6: true,
                network_generation: 7,
                system_http_proxy: Some("http://192.168.1.2:8080".into()),
            },
            "\"op\":\"update_host_network_state\"",
        ),
        (
            ControlRequest::UpdatePublishedPorts {
                id: 1,
                ports: vec![OciPortMapping {
                    host_port: 2222,
                    container_port: 2222,
                    protocol: OciPortProtocol::Tcp,
                    bind_lan: true,
                }],
            },
            "\"op\":\"update_published_ports\"",
        ),
        (ControlRequest::ListExternalInputDevices, "\"op\":\"list_external_input_devices\""),
        (
            ControlRequest::SetExternalInputGrab {
                instance_id: 1,
                enabled: true,
                grab_keyboard: true,
                grab_mouse: false,
                device_paths: Some(vec!["/dev/input/event4".into()]),
            },
            "\"op\":\"set_external_input_grab\"",
        ),
        (ControlRequest::ShutdownDaemon, "\"op\":\"shutdown_daemon\""),
    ];

    for (req, expected_tag) in cases {
        let raw = serde_json::to_string(&req).unwrap();
        assert!(raw.contains(expected_tag), "missing {expected_tag} in {raw}");
        let decoded: ControlRequest = serde_json::from_str(&raw).unwrap();
        let re_encoded = serde_json::to_string(&decoded).unwrap();
        assert_eq!(raw, re_encoded);
    }
}

#[test]
fn control_rpc_backup_presenter_checkpoint_and_oci_variants_roundtrip() {
    let cases = vec![
        ControlRequest::CreateCheckpoint {
            delta_path: "/delta.img".into(),
            label: "snap1".into(),
        },
        ControlRequest::CommitCheckpoint {
            id: 1,
            image_path: "/base.img".into(),
            delta_path: "/delta.img".into(),
        },
        ControlRequest::CopyExchangeFile {
            id: 1,
            host_src_path: "/data/user/0/pkg/cache/a.txt".into(),
            guest_filename: "a.txt".into(),
        },
        ControlRequest::ListExchangeFiles { id: 1 },
        ControlRequest::ExportExchangeFile {
            id: 1,
            guest_filename: "report.pdf".into(),
            export_sock_path: "/data/user/0/pkg/cache/run/exchange_export_1.sock".into(),
            token: "f".repeat(64),
        },
        ControlRequest::LaunchPresenter {
            id: 1,
            display_sock_path: "/display.sock".into(),
            presenter_bin: "/libaegis_presenter.so".into(),
            width: 1920,
            height: 1080,
            token: "e".repeat(64),
            test_pattern: true,
            refresh_hz: Some(120),
            dpi: 144,
        },
        ControlRequest::StopPresenter { id: 1 },
        ControlRequest::UpdateProxyUrl {
            id: 1,
            proxy_url: Some("http://127.0.0.1:8080".into()),
        },
        ControlRequest::UpdateInstanceLocale {
            id: 1,
            locale: Some("zh_CN.UTF-8".into()),
        },
        ControlRequest::SetPowerProfile {
            id: 1,
            profile: PowerProfile::Server,
        },
        ControlRequest::ExportBackup {
            id: 1,
            image_path: "/rootfs.img".into(),
            backup_sock_path: "/bk.sock".into(),
            token: "d".repeat(64),
            name: "ubuntu".into(),
            distro: "ubuntu".into(),
            size_gb: 8,
            gpu_mode: GpuMode::Track2VirglVenus,
            sudo_policy: SudoPolicy::Disabled,
        },
        ControlRequest::ImportBackup {
            image_path: "/rootfs.img".into(),
            backup_sock_path: "/bk.sock".into(),
            token: "d".repeat(64),
        },
        ControlRequest::ApplyOciLayers {
            image_path: "/oci.img".into(),
            layers: vec![OciLayerSpec {
                digest: format!("sha256:{}", "a".repeat(64)),
                blob_path: "/oci_cache/layer0".into(),
            }],
            inst_id: 100,
            oci_uid_base: 200_008_000,
        },
        ControlRequest::FormatVolume {
            volume_name: "pgdata".into(),
            volume_image_path: "/volumes/pgdata.img".into(),
        },
        ControlRequest::CreatePod {
            pod_id: "stack_web".into(),
            name: "Web Stack".into(),
            net_relay_sock_path: Some("/run/net_relay.sock".into()),
            net_relay_token: Some("9".repeat(64)),
            proxy_url: None,
            app_dns_port: Some(5353),
        },
    ];

    for req in cases {
        let raw = serde_json::to_string(&req).unwrap();
        let dec: ControlRequest = serde_json::from_str(&raw).unwrap();
        assert_eq!(raw, serde_json::to_string(&dec).unwrap());
    }
}

#[test]
fn start_instance_params_full_roundtrip() {
    let params = sample_start_params();
    let req = ControlRequest::StartInstance(params);
    let raw = serde_json::to_string(&req).unwrap();
    assert!(raw.contains("\"op\":\"start_instance\""));
    let decoded: ControlRequest = serde_json::from_str(&raw).unwrap();
    match decoded {
        ControlRequest::StartInstance(p) => {
            assert_eq!(p.id, 1);
            assert_eq!(p.name, "alpine-dev");
            assert_eq!(p.gpu_mode, GpuMode::Track1AdrenoTurnip);
            assert_eq!(p.sudo_policy, SudoPolicy::RequireToken);
            assert_eq!(p.power_profile, PowerProfile::Performance);
            assert!(p.enable_oci_ctl);
            assert_eq!(p.memory_limit_mb, Some(2048));
            assert_eq!(p.timezone.as_deref(), Some("Asia/Shanghai"));
            assert_eq!(p.tz_posix.as_deref(), Some("UTC-8"));
            assert_eq!(p.locale.as_deref(), Some("zh_CN.UTF-8"));
        }
        _ => panic!("expected StartInstance"),
    }
}

#[test]
fn start_instance_rejects_missing_required_fields_strictly() {
    // No silent defaults on required StartInstanceParams fields!
    let base_val = serde_json::to_value(ControlRequest::StartInstance(sample_start_params())).unwrap();
    for required_field in [
        "id", "name", "image_path", "host_socket_dir", "gpu_mode", "helper_bin_dir",
        "sudo_policy", "power_profile",
    ] {
        let mut obj = base_val.as_object().unwrap().clone();
        assert!(obj.remove(required_field).is_some(), "missing test field {required_field}");
        let res = serde_json::from_value::<ControlRequest>(serde_json::Value::Object(obj));
        assert!(
            res.is_err(),
            "StartInstance must fail deserialization when '{required_field}' is omitted"
        );
    }
}

#[test]
fn control_request_rejects_unknown_op_and_missing_required_args() {
    assert!(serde_json::from_str::<ControlRequest>(r#"{"op":"legacy_op"}"#).is_err());
    assert!(serde_json::from_str::<ControlRequest>(r#"{"op":"exec_command","id":1}"#).is_err());
    assert!(serde_json::from_str::<ControlRequest>(r#"{"op":"create_pod","pod_id":"p1"}"#).is_err());
    assert!(serde_json::from_str::<ControlRequest>(r#"{"op":"apply_oci_layers","image_path":"/a"}"#).is_err());
}

#[test]
fn control_response_ok_and_err_serde() {
    let ok = ControlResponse::Ok {
        message: "pong".into(), probe: None, instances: None,
        exec: Some(ExecResult { exit_code: 0, stdout: "uid=60001\n".into(), stderr: String::new() }),
        backup_manifest: None, pods: None,
        storage_result: Some(StorageOpResult {
            logical_bytes: 32 * 1024 * 1024 * 1024,
            allocated_bytes: 512 * 1024 * 1024,
            reclaimed_bytes: 128 * 1024 * 1024,
        }),
        exchange_files: Some(vec![ExchangeFileEntry {
            name: "notes.txt".into(), size_bytes: 512, modified_epoch_secs: 1_735_466_859,
        }]),
        exchange_export: Some(ExchangeExportResult {
            guest_filename: "notes.txt".into(), bytes_exported: 512,
        }),
        external_input: None, usb: None, usb_detach: None, usb_generation: None, usb_eligible_count: None,
    };
    let raw = serde_json::to_string(&ok).unwrap();
    assert!(raw.contains("\"status\":\"ok\"") && raw.contains("\"exchange_files\"") && raw.contains("\"exchange_export\""));
    assert!(!raw.contains("\"probe\"") && !raw.contains("\"instances\"") && !raw.contains("\"pods\""));
    let dec: ControlResponse = serde_json::from_str(&raw).unwrap();
    match dec {
        ControlResponse::Ok { message, exec, exchange_files, exchange_export, .. } => {
            assert_eq!(message, "pong");
            assert_eq!(exec.unwrap().stdout, "uid=60001\n");
            assert_eq!(exchange_files.unwrap()[0].name, "notes.txt");
            assert_eq!(exchange_export.unwrap().bytes_exported, 512);
        }
        _ => panic!("expected Ok"),
    }

    let err = ControlResponse::Err {
        code: "VOLUME_BUSY".into(),
        message: "already mounted".into(),
    };
    let err_raw = serde_json::to_string(&err).unwrap();
    assert!(err_raw.contains("\"status\":\"err\""));
    let err_dec: ControlResponse = serde_json::from_str(&err_raw).unwrap();
    match err_dec {
        ControlResponse::Err { code, message } => {
            assert_eq!(code, "VOLUME_BUSY");
            assert_eq!(message, "already mounted");
        }
        _ => panic!("expected Err"),
    }
}

#[test]
fn oci_run_spec_requires_oci_uid_base_strictly() {
    // Missing oci_uid_base MUST be rejected (no silent default to 0 or legacy 61000!)
    assert!(serde_json::from_str::<OciRunSpec>(r#"{}"#).is_err());

    // Valid minimal OciRunSpec
    let spec: OciRunSpec = serde_json::from_str(r#"{"oci_uid_base":200008000}"#).unwrap();
    assert_eq!(spec.oci_uid_base, 200_008_000);
    assert_eq!(spec.network_mode, OciNetworkMode::IsolatedNetNs);
    assert_eq!(spec.restart_policy, OciRestartPolicy::No);
    assert!(spec.ports.is_empty());
    assert!(spec.volumes.is_empty());
    assert!(spec.pod_id.is_none());
    assert!(spec.service_name.is_none());
    assert!(spec.healthcheck.is_none());
}

#[test]
fn oci_port_mapping_defaults_and_strict_fields() {
    // Missing host_port or container_port MUST fail
    assert!(serde_json::from_str::<OciPortMapping>(r#"{"host_port":8080}"#).is_err());
    assert!(serde_json::from_str::<OciPortMapping>(r#"{"container_port":80}"#).is_err());

    // Minimal valid defaults: protocol=tcp, bind_lan=false
    let min: OciPortMapping =
        serde_json::from_str(r#"{"host_port":8080,"container_port":80}"#).unwrap();
    assert_eq!(min.protocol, OciPortProtocol::Tcp);
    assert!(!min.bind_lan);

    let full = OciPortMapping {
        host_port: 15353,
        container_port: 53,
        protocol: OciPortProtocol::Udp,
        bind_lan: true,
    };
    let enc = serde_json::to_string(&full).unwrap();
    assert!(enc.contains("\"protocol\":\"udp\""));
    assert_eq!(serde_json::from_str::<OciPortMapping>(&enc).unwrap(), full);
}

#[test]
fn oci_volume_mount_and_layer_spec_strict_serde() {
    assert!(serde_json::from_str::<OciVolumeMount>(r#"{"volume_name":"pg"}"#).is_err());
    let vol: OciVolumeMount = serde_json::from_str(
        r#"{"volume_name":"pg","volume_image_path":"/v/pg.img","target_path":"/data"}"#,
    )
    .unwrap();
    assert!(!vol.read_only);
    assert_eq!(vol.target_path, "/data");

    assert!(serde_json::from_str::<OciLayerSpec>(r#"{"digest":"sha256:0"}"#).is_err());
    let layer = OciLayerSpec {
        digest: format!("sha256:{}", "b".repeat(64)),
        blob_path: "/cache/b".into(),
    };
    let raw = serde_json::to_string(&layer).unwrap();
    assert_eq!(serde_json::from_str::<OciLayerSpec>(&raw).unwrap(), layer);
}

#[test]
fn oci_healthcheck_defaults_and_full_roundtrip() {
    let hc: OciHealthCheckSpec = serde_json::from_str(r#"{"tcp_port":6379}"#).unwrap();
    assert!(hc.test_cmd.is_empty());
    assert_eq!(hc.tcp_port, Some(6379));
    assert_eq!(hc.interval_secs, 30);
    assert_eq!(hc.timeout_secs, 10);
    assert_eq!(hc.start_period_secs, 0);
    assert_eq!(hc.retries, 3);

    let full = OciHealthCheckSpec {
        test_cmd: vec!["/bin/sh".into(), "-c".into(), "redis-cli ping".into()],
        tcp_port: None,
        interval_secs: 15,
        timeout_secs: 5,
        start_period_secs: 20,
        retries: 4,
    };
    let raw = serde_json::to_string(&full).unwrap();
    assert_eq!(serde_json::from_str::<OciHealthCheckSpec>(&raw).unwrap(), full);
}

#[test]
fn oci_health_status_and_restart_policy_snake_case() {
    for (st, expected) in [
        (OciHealthStatus::Starting, "\"starting\""),
        (OciHealthStatus::Healthy, "\"healthy\""),
        (OciHealthStatus::Unhealthy, "\"unhealthy\""),
    ] {
        let s = serde_json::to_string(&st).unwrap();
        assert_eq!(s, expected);
        assert_eq!(serde_json::from_str::<OciHealthStatus>(&s).unwrap(), st);
    }

    for (pol, expected) in [
        (OciRestartPolicy::No, "\"no\""),
        (OciRestartPolicy::OnFailure, "\"on_failure\""),
        (OciRestartPolicy::UnlessStopped, "\"unless_stopped\""),
    ] {
        let s = serde_json::to_string(&pol).unwrap();
        assert_eq!(s, expected);
        assert_eq!(serde_json::from_str::<OciRestartPolicy>(&s).unwrap(), pol);
    }

    for (mode, expected) in [
        (OciNetworkMode::IsolatedNetNs, "\"isolated_net_ns\""),
        (OciNetworkMode::HostWithWarning, "\"host_with_warning\""),
    ] {
        let s = serde_json::to_string(&mode).unwrap();
        assert_eq!(s, expected);
        assert_eq!(serde_json::from_str::<OciNetworkMode>(&s).unwrap(), mode);
    }
}

#[test]
fn oci_ctl_request_and_response_serde() {
    assert!(serde_json::from_str::<OciCtlRequest>(r#"{"action":"ps"}"#).is_err());

    let req = OciCtlRequest {
        token: "tok123".into(),
        action: "logs".into(),
        target: Some("redis".into()),
        tail_lines: Some(50),
    };
    let raw = serde_json::to_string(&req).unwrap();
    let dec: OciCtlRequest = serde_json::from_str(&raw).unwrap();
    assert_eq!(dec.action, "logs");
    assert_eq!(dec.target.as_deref(), Some("redis"));
    assert_eq!(dec.tail_lines, Some(50));

    let resp = OciCtlResponse {
        ok: true,
        output: "ID NAME".into(),
        error: None,
    };
    let resp_raw = serde_json::to_string(&resp).unwrap();
    assert!(!resp_raw.contains("\"error\""));
    let resp_dec: OciCtlResponse = serde_json::from_str(&resp_raw).unwrap();
    assert!(resp_dec.ok);
    assert_eq!(resp_dec.output, "ID NAME");
    assert!(resp_dec.error.is_none());
}

#[test]
fn sudo_proxy_request_and_response_serde() {
    let req = SudoProxyRequest {
        argv: vec!["apt-get".into(), "update".into()],
        cwd: "/home/aegis".into(),
        env: vec!["TERM=xterm-256color".into()],
        token: Some("secret".into()),
        use_pty: true,
        cols: 120,
        rows: 40,
    };
    let raw = serde_json::to_string(&req).unwrap();
    let dec: SudoProxyRequest = serde_json::from_str(&raw).unwrap();
    assert_eq!(dec.argv, req.argv);
    assert_eq!(dec.token.as_deref(), Some("secret"));
    assert!(dec.use_pty);
    assert_eq!(dec.cols, 120);
    assert_eq!(dec.rows, 40);

    let resp = SudoProxyResponse {
        ok: false,
        exit_code: 1,
        error: Some("denied".into()),
    };
    let r_raw = serde_json::to_string(&resp).unwrap();
    let r_dec: SudoProxyResponse = serde_json::from_str(&r_raw).unwrap();
    assert!(!r_dec.ok);
    assert_eq!(r_dec.exit_code, 1);
    assert_eq!(r_dec.error.as_deref(), Some("denied"));
}

#[test]
fn power_profile_gpu_mode_sudo_policy_and_tier_roundtrip() {
    for (p, exp) in [
        (PowerProfile::Balanced, "\"balanced\""),
        (PowerProfile::Performance, "\"performance\""),
        (PowerProfile::Server, "\"server\""),
    ] {
        assert_eq!(serde_json::to_string(&p).unwrap(), exp);
        assert_eq!(serde_json::from_str::<PowerProfile>(exp).unwrap(), p);
    }

    for (g, exp) in [
        (GpuMode::Auto, "\"auto\""),
        (GpuMode::Track1AdrenoTurnip, "\"track1_adreno_turnip\""),
        (GpuMode::Track2VirglVenus, "\"track2_virgl_venus\""),
        (GpuMode::Track3Software, "\"track3_software\""),
    ] {
        assert_eq!(serde_json::to_string(&g).unwrap(), exp);
        assert_eq!(serde_json::from_str::<GpuMode>(exp).unwrap(), g);
    }

    for (sp, exp) in [
        (SudoPolicy::Passwordless, "\"passwordless\""),
        (SudoPolicy::RequireToken, "\"require_token\""),
        (SudoPolicy::Disabled, "\"disabled\""),
    ] {
        assert_eq!(serde_json::to_string(&sp).unwrap(), exp);
        assert_eq!(serde_json::from_str::<SudoPolicy>(exp).unwrap(), sp);
    }

    for tier in [
        SecurityTier::L1Stock515,
        SecurityTier::L2LandlockFs,
        SecurityTier::L3LandlockV6,
    ] {
        let s = serde_json::to_string(&tier).unwrap();
        assert_eq!(serde_json::from_str::<SecurityTier>(&s).unwrap(), tier);
    }
}

#[test]
fn backup_manifest_and_pod_summary_roundtrip() {
    let manifest = BackupManifest {
        format_version: 1,
        aegisbox_version: "0.1.0".into(),
        name: "debian".into(),
        distro: "debian".into(),
        arch: "aarch64".into(),
        size_gb: 8,
        block_size: 4096,
        source_page_size: 16384,
        gpu_mode: GpuMode::Track1AdrenoTurnip,
        sudo_policy: SudoPolicy::Passwordless,
        rootfs_logical_bytes: 8 * 1024 * 1024 * 1024,
        rootfs_allocated_bytes: 512 * 1024 * 1024,
        rootfs_sha256: "f".repeat(64),
        created_utc: "unix:1700000000".into(),
    };
    let raw = serde_json::to_string(&manifest).unwrap();
    let dec: BackupManifest = serde_json::from_str(&raw).unwrap();
    assert_eq!(dec.block_size, 4096);
    assert_eq!(dec.source_page_size, 16384);
    assert_eq!(dec.gpu_mode, GpuMode::Track1AdrenoTurnip);

    let pod = PodSummary {
        pod_id: "stack_1".into(),
        name: "WordPress".into(),
        holder_pid: 4321,
        member_ids: vec![101, 102],
        service_hosts: vec!["db".into(), "web".into()],
        transparent_net_active: true,
    };
    let p_raw = serde_json::to_string(&pod).unwrap();
    let p_dec: PodSummary = serde_json::from_str(&p_raw).unwrap();
    assert_eq!(p_dec.member_ids, vec![101, 102]);
    assert!(p_dec.transparent_net_active);
}

#[test]
fn probe_report_and_instance_summary_full_roundtrip() {
    let probe = ProbeReport {
        kernel_release: "6.12.20-android16".into(),
        arch: "aarch64".into(),
        page_size: 16384,
        selinux_enforcing: true,
        selinux_label: "u:r:ksu:s0".into(),
        landlock_abi: 6,
        security_tier: SecurityTier::L3LandlockV6,
        has_uts_ns: true,
        has_pid_ns: false,
        has_ipc_ns: false,
        has_net_ns: true,
        has_netns_tproxy: true,
        has_netns_tproxy_v6: true,
        has_user_ns: false,
        has_sysvipc: false,
        has_seccomp_unotify: true,
        has_binfmt_misc: true,
        has_kgsl: true,
        adreno_gpu_model: Some("Adreno740v1".into()),
        adreno_turnip_tier: AdrenoTurnipTier::Supported,
        has_mali: false,
        has_dma_heap_system: true,
        has_dma_heap_qcom: true,
        gpu_egl_hardware: "adreno".into(),
        recommended_gpu_mode: GpuMode::Track1AdrenoTurnip,
        data_total_bytes: 256 * 1024 * 1024 * 1024,
        data_avail_bytes: 128 * 1024 * 1024 * 1024,
        data_reserve_bytes: 25 * 1024 * 1024 * 1024,
        safe_max_disk_gb: 103,
        has_resize2fs: true,
        host_low_storage: false,
        daemon_protocol_rev: DAEMON_PROTOCOL_REV,
        daemon_exe_deleted: false,
        cgroup: CgroupProbe {
            v2_root: "/sys/fs/cgroup".into(),
            v2_has_kill: true,
            v2_has_freeze: true,
            v2_has_memory: true,
            v2_has_cpuset: true,
            v2_has_cpu: true,
            v1_memcg_root: None,
            v1_cpuset_root: None,
            v1_cpuset_noprefix: false,
            v1_cpuctl_root: None,
        },
    };
    let pr_raw = serde_json::to_string(&probe).unwrap();
    let pr_dec: ProbeReport = serde_json::from_str(&pr_raw).unwrap();
    assert_eq!(pr_dec.page_size, 16384);
    assert_eq!(pr_dec.security_tier, SecurityTier::L3LandlockV6);
    assert!(pr_dec.has_netns_tproxy);
    assert!(pr_dec.has_netns_tproxy_v6);
    assert_eq!(pr_dec.adreno_gpu_model.as_deref(), Some("Adreno740v1"));
    assert_eq!(pr_dec.adreno_turnip_tier, AdrenoTurnipTier::Supported);
    assert!(pr_dec.adreno_allows_auto_turnip());
    assert_eq!(pr_dec.daemon_protocol_rev, DAEMON_PROTOCOL_REV);
    assert!(!pr_dec.daemon_exe_deleted);

    let summary = InstanceSummary {
        id: 100,
        name: "redis".into(),
        state: InstanceState::Running,
        lane_a_uid: 200_008_000,
        security_tier: SecurityTier::L3LandlockV6,
        leader_pid: Some(9876),
        task_count: 3,
        memory_bytes: 16 * 1024 * 1024,
        overlay_active: false,
        presenter_pid: None,
        xlorie_pid: None,
        gpu_mode_active: GpuMode::Track3Software,
        virgl_pid: None,
        power_profile: PowerProfile::Server,
        pid_ns_active: false,
        is_oci: true,
        oci_network_mode: Some(OciNetworkMode::IsolatedNetNs),
        oci_ports: vec![OciPortMapping {
            host_port: 6379,
            container_port: 6379,
            protocol: OciPortProtocol::Tcp,
            bind_lan: false,
        }],
        oci_uid_base: Some(200_008_000),
        oci_exit_code: None,
        oci_restart_count: 1,
        oci_crash_loop: false,
        oci_pod_id: Some("cache_pod".into()),
        oci_service_name: Some("redis".into()),
        transparent_net_active: true,
        desktop_network_mode: DesktopNetworkMode::Transparent,
        mirrored_ports: vec![MirroredPortEntry {
            port: 5173,
            conflict: false,
        }],
        oci_health_status: Some(OciHealthStatus::Healthy),
        oci_health_failing_streak: 0,
        oci_ctl_enabled: false,
        disk_used_bytes: 128 * 1024 * 1024,
        disk_logical_bytes: 2 * 1024 * 1024 * 1024,
        delta_used_bytes: 0,
        storage_guard_frozen: false,
    };
    let s_raw = serde_json::to_string(&summary).unwrap();
    let s_dec: InstanceSummary = serde_json::from_str(&s_raw).unwrap();
    assert_eq!(s_dec.id, 100);
    assert_eq!(s_dec.oci_health_status, Some(OciHealthStatus::Healthy));
    assert_eq!(s_dec.oci_uid_base, Some(200_008_000));
}

#[test]
fn external_input_rpc_and_status_roundtrip() {
    assert_eq!((AEGIS_EVDEV_KEY, AEGIS_EVDEV_REL, AEGIS_EVDEV_BTN, AEGIS_EVDEV_SCROLL, AEGIS_EVDEV_RELEASE_ALL), (0x20, 0x21, 0x22, 0x23, 0x24));
    assert_eq!((AEGIS_EVDEV_RELEASE_APP, AEGIS_EVDEV_RELEASE_HOTKEY, AEGIS_EVDEV_RELEASE_UNPLUG), (0, 1, 2));
    // Minimal SetExternalInputGrab defaults grab_keyboard=true, grab_mouse=true, device_paths=None
    let min: ControlRequest = serde_json::from_str(r#"{"op":"set_external_input_grab","instance_id":2,"enabled":true}"#).unwrap();
    match min {
        ControlRequest::SetExternalInputGrab { instance_id, enabled, grab_keyboard, grab_mouse, device_paths } => {
            assert_eq!((instance_id, enabled, grab_keyboard, grab_mouse, device_paths), (2, true, true, true, None));
        }
        _ => panic!("expected SetExternalInputGrab"),
    }
    let st = ExternalInputStatus {
        active: true, instance_id: Some(1), grabbed_count: 2, grabbed_keyboard: true, grabbed_mouse: true, grab_epoch: 3, released_by_hotkey: false,
        devices: vec![
            ExternalInputDevice { path: "/dev/input/event4".into(), name: "USB KB".into(), bus: ExternalInputBus::Usb, vendor_id: 0x046d, product_id: 0xc52b, is_keyboard: true, is_mouse: false, grabbed: true },
            ExternalInputDevice { path: "/dev/input/event5".into(), name: "BT Mouse".into(), bus: ExternalInputBus::Bluetooth, vendor_id: 0x046d, product_id: 0xb023, is_keyboard: false, is_mouse: true, grabbed: true },
        ],
    };
    let ok = ControlResponse::Ok {
        message: "ok".into(), probe: None, instances: None, exec: None, backup_manifest: None, pods: None,
        storage_result: None, exchange_files: None, exchange_export: None, external_input: Some(st.clone()),
        usb: None, usb_detach: None, usb_generation: None, usb_eligible_count: None,
    };
    let raw = serde_json::to_string(&ok).unwrap();
    assert!(raw.contains("\"bus\":\"usb\"") && raw.contains("\"bus\":\"bluetooth\""));
    match serde_json::from_str::<ControlResponse>(&raw).unwrap() {
        ControlResponse::Ok { external_input, .. } => assert_eq!(external_input, Some(st)),
        _ => panic!("expected Ok"),
    }
    assert!(!serde_json::to_string(&ExternalInputStatus::default()).unwrap().contains("\"instance_id\""));
}

#[test]
fn adreno_turnip_tier_serde_legacy_compat_and_auto_gate() {
    for (tier, expected) in [
        (AdrenoTurnipTier::Unknown, "\"unknown\""),
        (AdrenoTurnipTier::Supported, "\"supported\""),
        (AdrenoTurnipTier::Experimental, "\"experimental\""),
        (AdrenoTurnipTier::Unsupported, "\"unsupported\""),
    ] {
        assert_eq!(serde_json::to_string(&tier).unwrap(), expected);
        assert_eq!(serde_json::from_str::<AdrenoTurnipTier>(expected).unwrap(), tier);
    }
    let legacy_json = r#"{"kernel_release":"5.15.167","arch":"aarch64","page_size":4096,"selinux_enforcing":true,"selinux_label":"u:r:ksu:s0","landlock_abi":0,"security_tier":"L1Stock515","has_uts_ns":true,"has_pid_ns":false,"has_ipc_ns":false,"has_net_ns":true,"has_netns_tproxy":true,"has_user_ns":false,"has_sysvipc":false,"has_seccomp_unotify":true,"has_binfmt_misc":true,"has_kgsl":true,"has_mali":false,"has_dma_heap_system":true,"has_dma_heap_qcom":true,"gpu_egl_hardware":"adreno","recommended_gpu_mode":"track2_virgl_venus","data_total_bytes":1,"data_avail_bytes":1,"cgroup":{"v2_root":"/sys/fs/cgroup","v2_has_kill":true,"v2_has_freeze":true,"v2_has_memory":false,"v2_has_cpuset":false,"v2_has_cpu":false,"v1_memcg_root":null,"v1_cpuset_root":null,"v1_cpuset_noprefix":false,"v1_cpuctl_root":null}}"#;
    let mut pr: ProbeReport = serde_json::from_str(legacy_json).unwrap();
    assert_eq!(pr.adreno_gpu_model, None);
    assert_eq!(pr.adreno_turnip_tier, AdrenoTurnipTier::Unknown);
    assert!(pr.adreno_allows_auto_turnip());
    pr.adreno_turnip_tier = AdrenoTurnipTier::Unsupported;
    assert!(!pr.adreno_allows_auto_turnip());
    pr.adreno_turnip_tier = AdrenoTurnipTier::Experimental;
    assert!(pr.adreno_allows_auto_turnip());
    pr.has_kgsl = false;
    assert!(!pr.adreno_allows_auto_turnip());
}
