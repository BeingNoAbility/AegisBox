use aegis_proto::{GpuMode, OciRunSpec, PowerProfile, StartInstanceParams, SudoPolicy};
use std::fs;

use super::exec::prepare_exec;
use super::teardown::StartRollbackGuard;
use super::{sanitize_oci_env, zeroize_start_params};

#[test]
fn oci_env_sanitizer_validates_dedups_and_protects_reserved_keys() {
    let raw = vec![
        "FOO=old".into(),
        "FOO=new".into(),
        "POSTGRES_PASSWORD=s3cr3t=with=eq".into(),
        "AEGIS_OCI=0".into(),
        "AEGIS_PAGE_SIZE=123".into(),
        "http_proxy=http://evil:1234".into(),
        "_VALID_9=ok".into(),
    ];
    let clean = sanitize_oci_env(&raw, true).unwrap();
    assert_eq!(
        clean,
        vec![
            "FOO=new".to_string(),
            "POSTGRES_PASSWORD=s3cr3t=with=eq".to_string(),
            "_VALID_9=ok".to_string(),
        ]
    );
    let clean_no_proxy = sanitize_oci_env(&raw, false).unwrap();
    assert!(clean_no_proxy
        .iter()
        .any(|s| s == "http_proxy=http://evil:1234"));
    assert!(!clean_no_proxy.iter().any(|s| s.starts_with("AEGIS_OCI=")));

    assert!(sanitize_oci_env(&["BAD-KEY=1".into()], false).is_err());
    assert!(sanitize_oci_env(&["1STARTS_DIGIT=1".into()], false).is_err());
    assert!(sanitize_oci_env(&["NO_EQUALS".into()], false).is_err());
    assert!(sanitize_oci_env(&["OK=bad\0val".into()], false).is_err());
    let too_many: Vec<String> = (0..129).map(|i| format!("K_{i}=v")).collect();
    assert!(sanitize_oci_env(&too_many, false).is_err());
}

#[test]
fn start_rollback_guard_closes_fds_and_unlinks_files_when_armed_and_noop_when_disarmed() {
    let dir = std::env::temp_dir().join(format!("aegis_rbg_ut_{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();

    // 1. Armed drop MUST close tracked FDs and unlink tracked socket files
    let sock_armed = dir.join("armed.sock");
    fs::write(&sock_armed, b"").unwrap();
    let mut p = [-1i32; 2];
    assert_eq!(unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) }, 0);
    {
        let mut guard = StartRollbackGuard::new_detached_for_test(1, 1);
        guard.track_pair(p);
        guard.track_unlink(sock_armed.to_string_lossy().into_owned());
    }
    assert!(!sock_armed.exists(), "armed rollback must unlink tracked file");
    assert_eq!(
        unsafe { libc::fcntl(p[0], libc::F_GETFD) },
        -1,
        "armed rollback must close pipe read fd"
    );
    assert_eq!(
        unsafe { libc::fcntl(p[1], libc::F_GETFD) },
        -1,
        "armed rollback must close pipe write fd"
    );

    // 2. Disarmed drop MUST leave tracked FDs open and files intact
    let sock_ok = dir.join("kept.sock");
    fs::write(&sock_ok, b"").unwrap();
    let mut p2 = [-1i32; 2];
    assert_eq!(unsafe { libc::pipe2(p2.as_mut_ptr(), libc::O_CLOEXEC) }, 0);
    {
        let mut guard = StartRollbackGuard::new_detached_for_test(2, 2);
        guard.track_pair(p2);
        guard.track_unlink(sock_ok.to_string_lossy().into_owned());
        guard.disarm();
    }
    assert!(sock_ok.exists(), "disarmed guard must not unlink file");
    assert_ne!(unsafe { libc::fcntl(p2[0], libc::F_GETFD) }, -1);
    assert_ne!(unsafe { libc::fcntl(p2[1], libc::F_GETFD) }, -1);
    unsafe {
        libc::close(p2[0]);
        libc::close(p2[1]);
    }
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn prepare_exec_protects_lane_b_secure_path_and_identity() {
    let extra = vec![
        "PATH=/tmp/evil".into(),
        "HOME=/tmp/fake".into(),
        "USER=attacker".into(),
        "AEGIS_LANE=A".into(),
        "AEGIS_UID=60001".into(),
        "TERM=xterm-256color".into(),
    ];
    let prep = prepare_exec(&["sh".into(), "-c".into(), "id".into()], "/tmp", &extra, true, 60001)
        .unwrap();
    let envs: Vec<String> = prep
        .c_envs
        .iter()
        .map(|c| c.to_string_lossy().into_owned())
        .collect();
    assert!(envs.iter().any(|e| e == "HOME=/root"));
    assert!(envs.iter().any(|e| e == "USER=root"));
    assert!(envs.iter().any(|e| e == "AEGIS_LANE=B"));
    assert!(envs.iter().any(|e| e == "AEGIS_UID=0"));
    assert!(envs.iter().any(|e| e == "TERM=xterm-256color"));
    assert!(!envs.iter().any(|e| e.contains("/tmp/evil")));
    // Unqualified command generates standard search candidates
    assert!(prep.candidates.len() >= 5);
    assert!(prepare_exec(&[], "/", &[], false, 60001).is_err());
}

#[test]
fn zeroize_start_params_clears_all_secret_fields() {
    let mut params = StartInstanceParams {
        id: 100,
        name: "pg".into(),
        image_path: "/img".into(),
        overlay_delta_path: None,
        host_socket_dir: "/run/ct_100".into(),
        memory_limit_mb: None,
        gpu_mode: GpuMode::Track3Software,
        driver_overlay_dir: None,
        app_dns_port: None,
        helper_bin_dir: "/lib".into(),
        audio_token: Some("audio_secret".into()),
        sudo_policy: SudoPolicy::Disabled,
        sudo_token: Some("sudo_secret".into()),
        proxy_url: Some("http://aegis:pw@127.0.0.1:8080".into()),
        power_profile: PowerProfile::Server,
        oci: Some(OciRunSpec {
            entrypoint: vec!["/bin/sh".into()],
            cmd: vec![],
            env: vec!["POSTGRES_PASSWORD=topsecret".into()],
            working_dir: "/".into(),
            user: "".into(),
            network_mode: aegis_proto::OciNetworkMode::IsolatedNetNs,
            ports: vec![],
            volumes: vec![],
            oci_uid_base: 200_008_000,
            restart_policy: aegis_proto::OciRestartPolicy::No,
            pod_id: None,
            service_name: None,
            healthcheck: None,
        }),
        net_relay_sock_path: None,
        net_relay_token: Some("relay_secret".into()),
        enable_oci_ctl: false,
        oci_ctl_token: Some("ctl_secret".into()),
    };
    zeroize_start_params(&mut params);
    assert!(params.audio_token.as_deref().unwrap().is_empty());
    assert!(params.sudo_token.as_deref().unwrap().is_empty());
    assert!(params.proxy_url.as_deref().unwrap().is_empty());
    assert!(params.net_relay_token.as_deref().unwrap().is_empty());
    assert!(params.oci_ctl_token.as_deref().unwrap().is_empty());
    assert!(params.oci.unwrap().env.is_empty());
}
