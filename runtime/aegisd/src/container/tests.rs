use aegis_proto::{
    DesktopNetworkMode, GpuMode, OciRunSpec, PowerProfile, StartInstanceParams, SudoPolicy,
};
use std::ffi::CString;
use std::fs;
use std::io::Read;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::AsRawFd;
use std::os::unix::net::UnixStream;

use super::exchange::{
    list_exchange_dir_fd, sanitize_exchange_import_filename, stream_exchange_file_from_dir_fd,
    validate_confined_export_sock_path, validate_exchange_guest_filename,
};
use super::exec::prepare_exec;
use super::pod::sanitize_system_http_proxy;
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
        "AEGIS_UID=8001".into(),
        "TERM=xterm-256color".into(),
    ];
    let prep = prepare_exec(&["sh".into(), "-c".into(), "id".into()], "/tmp", &extra, true, 8001)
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
    assert!(prepare_exec(&[], "/", &[], false, 8001).is_err());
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
        timezone: Some("Asia/Shanghai".into()),
        tz_posix: Some("UTC-8".into()),
        locale: Some("zh_CN.UTF-8".into()),
        desktop_network_mode: DesktopNetworkMode::Transparent,
        published_ports: vec![],
    };
    zeroize_start_params(&mut params);
    assert!(params.audio_token.as_deref().unwrap().is_empty());
    assert!(params.sudo_token.as_deref().unwrap().is_empty());
    assert!(params.proxy_url.as_deref().unwrap().is_empty());
    assert!(params.net_relay_token.as_deref().unwrap().is_empty());
    assert!(params.oci_ctl_token.as_deref().unwrap().is_empty());
    assert!(params.oci.unwrap().env.is_empty());
}

#[test]
fn exchange_filename_and_sock_path_validation_rejects_traversal() {
    assert!(validate_exchange_guest_filename("report.pdf").is_ok());
    assert!(validate_exchange_guest_filename("中文 笔记_2026.txt").is_ok());
    assert!(validate_exchange_guest_filename(&"a".repeat(255)).is_ok());

    for bad in [
        "",
        ".",
        "..",
        "a/b.txt",
        "/etc/passwd",
        "../secret",
        "bad\0name",
        &"x".repeat(256),
    ] {
        assert!(
            validate_exchange_guest_filename(bad).is_err(),
            "guest_filename '{bad}' must be rejected"
        );
    }

    let base = std::env::temp_dir().join(format!("aegis_ex_sock_{}", std::process::id()));
    let _ = fs::remove_dir_all(&base);
    let run_dir = base.join("cache/run");
    let outside = base.join("outside");
    fs::create_dir_all(&run_dir).unwrap();
    fs::create_dir_all(&outside).unwrap();
    std::os::unix::fs::symlink(&outside, run_dir.join("escape_link")).unwrap();

    let app_dir = base.to_string_lossy().to_string();
    let ok_sock = format!("{app_dir}/cache/run/export_1.sock");
    assert!(validate_confined_export_sock_path(&app_dir, &ok_sock).is_ok());

    for bad_sock in [
        format!("{app_dir}/cache/run/../export_1.sock"),
        format!("{app_dir}/cache/run/escape_link/export_1.sock"),
        format!("{app_dir}/files/export_1.sock"),
        "/tmp/export_1.sock".to_string(),
        format!("{app_dir}/cache/run/bad\0.sock"),
    ] {
        assert!(
            validate_confined_export_sock_path(&app_dir, &bad_sock).is_err(),
            "export_sock_path '{bad_sock}' must be rejected"
        );
    }
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn exchange_list_and_stream_reject_symlinks_dirs_hidden_and_enforce_cap() {
    let dir = std::env::temp_dir().join(format!("aegis_ex_list_{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(dir.join("subdir")).unwrap();

    // Hidden dotfile, symlink to regular file, broken symlink, and subdir must ALL be excluded!
    fs::write(dir.join(".hidden"), b"secret").unwrap();
    fs::write(dir.join("alpha.txt"), b"hello-alpha").unwrap();
    let payload: Vec<u8> = (0..(140 * 1024)).map(|i| (i % 251) as u8).collect();
    fs::write(dir.join("big.bin"), &payload).unwrap();
    std::os::unix::fs::symlink(dir.join("alpha.txt"), dir.join("sym_ok.txt")).unwrap();
    std::os::unix::fs::symlink("/etc/passwd", dir.join("sym_etc")).unwrap();

    let dir_c = CString::new(dir.as_os_str().as_bytes()).unwrap();
    let dir_fd = unsafe {
        libc::open(
            dir_c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    assert!(dir_fd >= 0);

    let listed = list_exchange_dir_fd(dir_fd).unwrap();
    let names: Vec<&str> = listed.iter().map(|e| e.name.as_str()).collect();
    assert_eq!(names.len(), 2);
    assert!(names.contains(&"alpha.txt"));
    assert!(names.contains(&"big.bin"));
    assert!(!names.contains(&".hidden"));
    assert!(!names.contains(&"subdir"));
    assert!(!names.contains(&"sym_ok.txt"));
    assert!(!names.contains(&"sym_etc"));

    // Export streaming MUST reject symlinks (O_NOFOLLOW) and directories (S_ISREG)
    let (mut rx, tx) = UnixStream::pair().unwrap();
    let sym_c = CString::new("sym_etc").unwrap();
    assert!(stream_exchange_file_from_dir_fd(dir_fd, &sym_c, tx.as_raw_fd()).is_err());
    let sub_c = CString::new("subdir").unwrap();
    assert!(stream_exchange_file_from_dir_fd(dir_fd, &sub_c, tx.as_raw_fd()).is_err());

    // Multi-chunk (>64 KiB) regular file streams byte-identically
    let big_c = CString::new("big.bin").unwrap();
    let reader_t = std::thread::spawn(move || {
        let mut got = Vec::new();
        rx.read_to_end(&mut got).unwrap();
        got
    });
    let sent = stream_exchange_file_from_dir_fd(dir_fd, &big_c, tx.as_raw_fd()).unwrap();
    drop(tx);
    let received = reader_t.join().unwrap();
    assert_eq!(sent, payload.len() as u64);
    assert_eq!(received, payload);

    // Cap enforcement (>256 files -> returns exact 256)
    for i in 0..270u32 {
        fs::write(dir.join(format!("f_{i:03}.txt")), b"x").unwrap();
    }
    let capped = list_exchange_dir_fd(dir_fd).unwrap();
    assert_eq!(capped.len(), 256);

    unsafe {
        libc::close(dir_fd);
    }
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn prepare_exec_with_desktop_compat_env_preserves_caller_overrides() {
    let mut merged = vec![
        "APPIMAGE_EXTRACT_AND_RUN=0".to_string(),
        "ELECTRON_DISABLE_SANDBOX=".to_string(),
        "NO_AT_BRIDGE_EXTRA=1".to_string(),
    ];
    aegis_proto::desktop_env::append_desktop_compat_env(&mut merged, false, false);
    let prep = prepare_exec(&["/bin/sh".into()], "/home/aegis", &merged, false, 8001).unwrap();
    let envs: Vec<String> = prep
        .c_envs
        .iter()
        .map(|c| c.to_string_lossy().into_owned())
        .collect();
    assert!(envs.iter().any(|e| e == "APPIMAGE_EXTRACT_AND_RUN=0"));
    assert!(envs.iter().any(|e| e == "ELECTRON_DISABLE_SANDBOX="));
    assert!(envs.iter().any(|e| e == "NO_AT_BRIDGE=1"));
    assert!(envs.iter().any(|e| e == "NO_AT_BRIDGE_EXTRA=1"));
    assert!(envs.iter().any(|e| e == "GVFS_DISABLE_FUSE=1"));
    assert!(envs.iter().any(|e| e == "QTWEBENGINE_DISABLE_SANDBOX=1"));
    assert!(!envs.iter().any(|e| e.starts_with("WEBKIT_")));
}

#[test]
fn prepare_exec_locale_override_leaves_lc_all_unset_and_respects_caller_lang() {
    // 1. Instance locale overrides prepare_exec's default LANG=C.UTF-8 and leaves LC_ALL unset
    let base_locale = vec![
        "LANG=zh_CN.UTF-8".to_string(),
        "LANGUAGE=zh_CN:zh".to_string(),
        "MUSL_LOCPATH=/usr/share/i18n/locales/musl".to_string(),
    ];
    let prep = prepare_exec(&["/bin/sh".into()], "/home/aegis", &base_locale, false, 8001).unwrap();
    let envs: Vec<String> = prep
        .c_envs
        .iter()
        .map(|c| c.to_string_lossy().into_owned())
        .collect();
    assert_eq!(
        envs.iter().filter(|e| e.starts_with("LANG=")).count(),
        1,
        "LANG must be deduplicated"
    );
    assert!(envs.iter().any(|e| e == "LANG=zh_CN.UTF-8"));
    assert!(envs.iter().any(|e| e == "LANGUAGE=zh_CN:zh"));
    assert!(envs.iter().any(|e| e == "MUSL_LOCPATH=/usr/share/i18n/locales/musl"));
    assert!(!envs.iter().any(|e| e.starts_with("LC_ALL=")));

    // 2. Explicit later caller extra_env (e.g. LANG=C) takes precedence over instance locale
    let mut with_caller = base_locale.clone();
    with_caller.push("LANG=C".to_string());
    let prep2 =
        prepare_exec(&["/bin/sh".into()], "/home/aegis", &with_caller, true, 8001).unwrap();
    let envs2: Vec<String> = prep2
        .c_envs
        .iter()
        .map(|c| c.to_string_lossy().into_owned())
        .collect();
    assert!(envs2.iter().any(|e| e == "LANG=C"));
    assert!(!envs2.iter().any(|e| e == "LANG=zh_CN.UTF-8"));
    assert!(envs2.iter().any(|e| e == "LANGUAGE=zh_CN:zh"));
    assert!(!envs2.iter().any(|e| e.starts_with("LC_ALL=")));
}

#[test]
fn sanitize_system_http_proxy_validates_scheme_and_rejects_control_chars() {
    assert_eq!(sanitize_system_http_proxy(None).unwrap(), None);
    assert_eq!(sanitize_system_http_proxy(Some("   ".into())).unwrap(), None);
    assert_eq!(
        sanitize_system_http_proxy(Some("http://192.168.1.10:8080".into())).unwrap(),
        Some("http://192.168.1.10:8080".into())
    );
    assert_eq!(
        sanitize_system_http_proxy(Some("https://proxy.corp.local:3128".into())).unwrap(),
        Some("https://proxy.corp.local:3128".into())
    );
    for bad in [
        "socks5://127.0.0.1:1080",
        "ftp://proxy:21",
        "http://",
        "https://",
        "http://bad host:8080",
        "http://bad\nproxy:8080",
        "http://bad\0proxy:8080",
    ] {
        assert!(
            sanitize_system_http_proxy(Some(bad.into())).is_err(),
            "system_http_proxy '{bad}' must be rejected"
        );
    }
}

#[test]
fn sanitize_exchange_import_filename_preserves_utf8_strips_bidi_and_caps_bytes() {
    // Valid UTF-8 (CJK, spaces, underscores) preserved verbatim and aligned with exchange.rs
    assert_eq!(
        sanitize_exchange_import_filename("note_中文.txt").unwrap(),
        "note_中文.txt"
    );
    assert_eq!(
        sanitize_exchange_import_filename("中文 笔记_2026.txt").unwrap(),
        "中文 笔记_2026.txt"
    );
    assert!(validate_exchange_guest_filename(
        &sanitize_exchange_import_filename("中文 笔记_2026.txt").unwrap()
    )
    .is_ok());

    // Path traversal segments (both '/' and '\') stripped to last non-empty segment
    assert_eq!(
        sanitize_exchange_import_filename("../evil/中文.txt").unwrap(),
        "中文.txt"
    );
    assert_eq!(
        sanitize_exchange_import_filename("C:\\Users\\demo\\中文 笔记.pdf").unwrap(),
        "中文 笔记.pdf"
    );

    // Unicode BiDi override/isolate spoofing and C0/DEL/C1 controls stripped
    assert_eq!(
        sanitize_exchange_import_filename("\u{202e}txt.exe").unwrap(),
        "txt.exe"
    );
    assert_eq!(
        sanitize_exchange_import_filename(
            "\u{200e}a\u{200f}b\u{202a}c\u{202d}d\u{2066}e\u{2069}f\u{0000}\r\n\u{007f}\u{0085}\u{009b}.txt"
        )
        .unwrap(),
        "abcdef.txt"
    );

    // Leading dots neutralized (blocks hidden dotfiles like .bashrc)
    assert_eq!(
        sanitize_exchange_import_filename(".bashrc").unwrap(),
        "bashrc"
    );
    assert_eq!(
        sanitize_exchange_import_filename(".. .env ").unwrap(),
        "env"
    );

    // 300-byte CJK stem + ".txt" truncated cleanly on UTF-8 char boundary <= 240 bytes, keeping ".txt"
    let long_cjk = format!("{}.txt", "中文".repeat(50));
    assert_eq!(long_cjk.len(), 304);
    let truncated = sanitize_exchange_import_filename(&long_cjk).unwrap();
    assert!(
        truncated.len() <= 240,
        "truncated UTF-8 byte len {} must be <= 240",
        truncated.len()
    );
    assert!(truncated.ends_with(".txt"));
    assert_eq!(truncated.len(), 238); // 78 CJK chars (234 B) + ".txt" (4 B)
    assert!(validate_exchange_guest_filename(&truncated).is_ok());

    // Compound extension preservation under 240-byte cap
    let long_tar = format!("{}.tar.gz", "中文".repeat(50));
    let truncated_tar = sanitize_exchange_import_filename(&long_tar).unwrap();
    assert!(truncated_tar.len() <= 240);
    assert!(truncated_tar.ends_with(".tar.gz"));

    // Empty, '.', '..', whitespace-only, control-only, and BiDi-only inputs rejected
    for bad in [
        "",
        "   ",
        ".",
        "..",
        "...",
        " . . . ",
        "/",
        "\\\\",
        "a/b/..",
        "\u{0000}\r\n\u{007f}\u{0085}",
        "\u{202e}\u{2066}\u{200f}",
        ".\u{202e}.",
    ] {
        assert!(
            sanitize_exchange_import_filename(bad).is_err(),
            "guest_filename '{bad:?}' must be rejected"
        );
    }
}
