//! Automated Destructive Red-Team Verifier for AegisBox AVD Lab.
//! NEVER bundled inside the production APK — compiled only for AVD verification.
//! Supports `--suite=all|core|storage|graphics|oci|m5a` for fast targeted iteration or full CI runs.

#[cfg(unix)]
mod harness;
#[cfg(unix)]
mod mock_broker;
#[cfg(unix)]
mod suite_core;
#[cfg(unix)]
mod suite_elastic_storage;
#[cfg(unix)]
mod suite_graphics;
#[cfg(unix)]
mod suite_oci_core;
#[cfg(unix)]
mod suite_oci_m45;
#[cfg(unix)]
mod suite_oci_m5a;
#[cfg(unix)]
mod suite_storage;

#[cfg(unix)]
fn main_impl() -> i32 {
    use aegis_proto::{ControlRequest, ControlResponse, ProbeReport};
    use harness::{make_sparse_file, parse_arg, Client, RedTeamCtx, SuiteFilter};
    use std::env;
    use std::fs;
    use std::io::{BufRead, BufReader, Write};
    use std::os::unix::fs::PermissionsExt;
    use std::os::unix::net::UnixListener;
    use std::path::Path;
    use std::process::{Command, Stdio};

    let args: Vec<String> = env::args().collect();
    let pkg_name = parse_arg(&args, "--pkg").unwrap_or_else(|| "io.github.beingnoability.aegisbox.github.debug".into());
    let app_data_dir = format!("/data/user/0/{pkg_name}");
    let aegisd_bin = parse_arg(&args, "--aegisd").unwrap_or_else(|| "/data/local/tmp/libaegisd.so".into());
    let helper_dir = parse_arg(&args, "--helper-dir").unwrap_or_else(|| "/data/local/tmp".into());
    let tar_path = parse_arg(&args, "--tar").unwrap_or_else(|| "/data/local/tmp/alpine.tar.gz".into());
    let work_dir = parse_arg(&args, "--work-dir").unwrap_or_else(|| "/data/local/tmp/aegis_rt".into());
    let reuse_img = parse_arg(&args, "--reuse-img");
    let overlay_tar = parse_arg(&args, "--overlay-tar");
    let shell_bin = parse_arg(&args, "--shell").unwrap_or_else(|| "/bin/sh".into());
    let keep_img = parse_arg(&args, "--keep-img");
    let keep_abox = parse_arg(&args, "--keep-abox");
    let import_abox = parse_arg(&args, "--import-abox");
    let suite = SuiteFilter::parse(parse_arg(&args, "--suite").as_deref());

    let _ = fs::remove_dir_all(&work_dir);
    fs::create_dir_all(&work_dir).expect("mkdir work_dir");
    let sock_path = format!("{work_dir}/ctrl.sock");
    let ct1_sock_dir = format!("{work_dir}/ct_1");
    let ct2_sock_dir = format!("{work_dir}/ct_2");
    fs::create_dir_all(&ct1_sock_dir).expect("mkdir ct_1");
    fs::create_dir_all(&ct2_sock_dir).expect("mkdir ct_2");

    let listener = UnixListener::bind(&sock_path).expect("bind ctrl.sock");
    let _ = fs::set_permissions(&sock_path, fs::Permissions::from_mode(0o600));

    let token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    let my_uid = unsafe { libc::getuid() };

    let mut child = Command::new(&aegisd_bin)
        .args([
            "--app-uid",
            &my_uid.to_string(),
            "--pkg",
            &pkg_name,
            "--ctrl-sock",
            &sock_path,
            "--dns-port",
            "0",
            "--token-stdin",
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit())
        .spawn()
        .expect("spawn aegisd");

    let aegisd_pid = child.id() as i32;
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(format!("{token}\n").as_bytes());
    }

    let (stream, _) = listener.accept().expect("accept aegisd reverse-connect");
    let writer = stream.try_clone().expect("clone stream");
    let mut client = Client {
        reader: BufReader::new(stream),
        writer,
    };

    // Mutual auth handshake
    let mut first = String::new();
    client.reader.read_line(&mut first).expect("read daemon auth");
    assert!(first.contains(token), "daemon token mismatch: {first}");
    let auth_resp = client
        .rpc(&ControlRequest::Auth { token: token.into() })
        .expect("send mutual auth");
    assert!(matches!(auth_resp, ControlResponse::Ok { .. }), "auth failed: {auth_resp:?}");

    let probe: ProbeReport = match client.rpc(&ControlRequest::Probe).expect("probe") {
        ControlResponse::Ok { probe: Some(p), .. } => p,
        other => panic!("probe failed: {other:?}"),
    };
    println!(
        "=== TARGET PROBE: pkg={} kernel={} page={}B tier={:?} landlock_abi={} selinux_enforcing={} label={} suite={:?} ===",
        pkg_name,
        probe.kernel_release,
        probe.page_size,
        probe.security_tier,
        probe.landlock_abi,
        probe.selinux_enforcing,
        probe.selinux_label,
        suite,
    );

    let vault_img_dir = format!("{app_data_dir}/files/vault/instances/rt");
    let oci_cache_dir = format!("{app_data_dir}/files/vault/oci_cache/blobs/sha256");
    let oci_vol_dir = format!("{app_data_dir}/files/vault/volumes");
    let _ = fs::remove_dir_all(&vault_img_dir);
    fs::create_dir_all(&vault_img_dir).expect("mkdir vault_img_dir");
    let img1 = format!("{vault_img_dir}/rootfs1.img");

    let mut ctx = RedTeamCtx {
        client,
        probe: probe.clone(),
        aegisd_pid,
        token: token.into(),
        app_data_dir,
        oci_cache_dir,
        oci_vol_dir,
        work_dir: work_dir.clone(),
        vault_img_dir: vault_img_dir.clone(),
        img1: img1.clone(),
        ct1_sock_dir,
        ct2_sock_dir,
        helper_dir,
        tar_path: tar_path.clone(),
        reuse_img: reuse_img.clone(),
        overlay_tar: overlay_tar.clone(),
        shell_bin,
        keep_img,
        keep_abox,
        import_abox,
        results: Vec::new(),
        oci_fixture: None,
    };

    ctx.record(
        "PRE-SELinux-Enforcing",
        probe.selinux_enforcing,
        format!("enforcing={} label={}", probe.selinux_enforcing, probe.selinux_label),
    );

    let outside_img = format!("{work_dir}/outside_forbidden.img");
    make_sparse_file(&outside_img, 16 * 1024 * 1024).expect("make outside img");
    let r_fmt_out = ctx
        .client
        .rpc(&ControlRequest::FormatExt4 {
            image_path: outside_img.clone(),
            label: "evil".into(),
            reserved_blocks_pct: 1,
        })
        .expect("format outside rpc");
    let _ = fs::remove_file(&outside_img);
    ctx.record(
        "M3-VaultConfinementRejectsOutsideFormat",
        matches!(r_fmt_out, ControlResponse::Err { .. }),
        format!("outside_format_resp={r_fmt_out:?}"),
    );

    // Prepare base desktop rootfs image `img1` (used by core, storage, graphics, and M5a oci-ctl desktop #3)
    if let Some(ref src_img) = reuse_img {
        fs::copy(src_img, &img1).expect("copy cross-page reuse img");
        println!(">>> Reusing cross-page ext4 -b 4096 image from {src_img}");
        if let Some(ref ov_tar) = overlay_tar {
            let r_ov = ctx
                .client
                .rpc(&ControlRequest::ExtractRootfs {
                    image_path: img1.clone(),
                    tar_path: ov_tar.clone(),
                    inst_id: 1,
                    username: "aegis".into(),
                })
                .expect("extract_rootfs overlay");
            assert!(matches!(r_ov, ControlResponse::Ok { .. }), "overlay failed: {r_ov:?}");
        }
    } else {
        make_sparse_file(&img1, 512 * 1024 * 1024).expect("make sparse 512MB");
        let r_fmt = ctx
            .client
            .rpc(&ControlRequest::FormatExt4 {
                image_path: img1.clone(),
                label: "aegisrt1".into(),
                reserved_blocks_pct: 1,
            })
            .expect("format_ext4");
        assert!(matches!(r_fmt, ControlResponse::Ok { .. }), "format failed: {r_fmt:?}");
        let r_ext = ctx
            .client
            .rpc(&ControlRequest::ExtractRootfs {
                image_path: img1.clone(),
                tar_path: tar_path.clone(),
                inst_id: 1,
                username: "aegis".into(),
            })
            .expect("extract_rootfs");
        assert!(matches!(r_ext, ControlResponse::Ok { .. }), "extract failed: {r_ext:?}");
    }

    if suite.includes(SuiteFilter::Core) {
        suite_core::run(&mut ctx);
    }
    if suite.includes(SuiteFilter::Storage) {
        suite_storage::run(&mut ctx);
    }
    if suite.includes(SuiteFilter::Graphics) {
        suite_graphics::run(&mut ctx);
    }
    if suite.includes(SuiteFilter::Oci) {
        suite_oci_core::run(&mut ctx);
        suite_oci_m45::run(&mut ctx);
    }
    if suite.includes(SuiteFilter::M5a) {
        suite_oci_m5a::run(&mut ctx);
    }

    ctx.cleanup_oci_fixture();

    let _ = ctx.client.rpc(&ControlRequest::ShutdownDaemon);
    let _ = child.wait();
    let _ = fs::remove_dir_all(&work_dir);
    let _ = fs::remove_dir_all(&vault_img_dir);

    let cg_root_gone = !Path::new("/sys/fs/cgroup/aegis").exists();
    ctx.record(
        "CLEANUP-CgroupRootGone",
        cg_root_gone,
        format!("/sys/fs/cgroup/aegis gone={cg_root_gone}"),
    );

    let failed: Vec<_> = ctx.results.iter().filter(|(_, ok, _)| !ok).collect();
    println!(
        "=== SUMMARY: {}/{} PASSED ===",
        ctx.results.len() - failed.len(),
        ctx.results.len()
    );
    if failed.is_empty() {
        0
    } else {
        for (name, _, detail) in failed {
            eprintln!("FAILED: {name} -> {detail}");
        }
        1
    }
}

fn main() {
    #[cfg(unix)]
    std::process::exit(main_impl());
    #[cfg(not(unix))]
    {
        eprintln!("aegis-redteam targets Android/Linux (x86_64-linux-android / aarch64-linux-android)");
        std::process::exit(1);
    }
}
