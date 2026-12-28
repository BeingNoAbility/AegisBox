//! M4 Audit Hardening Regression & M4.5 (UDP NAT, Multi-Volume RW+RO, Symlink oci.log, CrashLoopBackOff) suite.

#![cfg(unix)]

use crate::harness::{make_sparse_file, RedTeamCtx, OCI_VOL_DIR};
use aegis_proto::{
    oci_uid_block_for_instance, ControlRequest, ControlResponse, ExecResult, InstanceState,
    OciNetworkMode, OciPortMapping, OciPortProtocol, OciRestartPolicy, OciRunSpec, OciVolumeMount,
    PowerProfile,
};
use std::fs;
use std::net::UdpSocket;
use std::os::unix::fs::PermissionsExt;
use std::thread;
use std::time::Duration;

pub fn run(ctx: &mut RedTeamCtx) {
    ctx.ensure_oci_fixture();
    let shell_bin = ctx.shell_bin.clone();
    let work_dir = ctx.work_dir.clone();
    let ct102_dir = format!("{work_dir}/ct_102");
    let _ = fs::create_dir_all(&ct102_dir);

    let (oci_img1, vol_path) = {
        let fix = ctx.oci_fixture.as_ref().unwrap();
        (fix.oci_img1.clone(), fix.vol_path.clone())
    };
    let (oci102_base, oci102_max) = oci_uid_block_for_instance(102);

    let make_oci102 = |ctx_ref: &RedTeamCtx, user: &str, cmd: Vec<String>, vol_target: Option<&str>| {
        ctx_ref.oci_params(
            102,
            "oci-rt-102-audit",
            &oci_img1,
            &ct102_dir,
            OciRunSpec {
                entrypoint: Vec::new(),
                cmd,
                env: Vec::new(),
                working_dir: "/".into(),
                user: user.into(),
                network_mode: OciNetworkMode::IsolatedNetNs,
                ports: Vec::new(),
                volumes: vol_target
                    .map(|t| {
                        vec![OciVolumeMount {
                            volume_name: "m4_vol".into(),
                            volume_image_path: vol_path.clone(),
                            target_path: t.into(),
                            read_only: false,
                        }]
                    })
                    .unwrap_or_default(),
                oci_uid_base: oci102_base,
                restart_policy: OciRestartPolicy::No,
                pod_id: None,
                service_name: None,
                healthcheck: None,
            },
        )
    };

    // Test 5 (Round 1 Audit Regression): Symlink volume trap, unknown user, poisoned idmap, auto-exit
    let p_leaf = make_oci102(ctx, "0", vec![shell_bin.clone(), "-c".into(), "sleep 10".into()], Some("/evil_vol"));
    let r_sym_vol_leaf = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_leaf))
        .expect("symlink leaf vol test");
    let p_parent = make_oci102(ctx, "0", vec![shell_bin.clone(), "-c".into(), "sleep 10".into()], Some("/evil_proc/sub"));
    let r_sym_vol_parent = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_parent))
        .expect("symlink parent vol test");
    let sym_vol_blocked = matches!(r_sym_vol_leaf, ControlResponse::Err { .. })
        && matches!(r_sym_vol_parent, ControlResponse::Err { .. });

    let p_unk = make_oci102(ctx, "nonexistent_nonroot", vec![shell_bin.clone(), "-c".into(), "id".into()], Some("/data"));
    let r_unknown_user = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_unk))
        .expect("unknown user test");
    let unknown_user_blocked = matches!(r_unknown_user, ControlResponse::Err { .. });

    let p_poison = make_oci102(
        ctx,
        "1000:1000",
        vec![
            shell_bin.clone(),
            "-c".into(),
            "grep -E '^(Uid|Gid|Groups):' /proc/self/status; exit 42".into(),
        ],
        Some("/data"),
    );
    let r_poison = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_poison))
        .expect("poisoned idmap test");
    let poison_started = matches!(r_poison, ControlResponse::Ok { .. });
    thread::sleep(Duration::from_millis(600));
    let poison_log = fs::read_to_string(format!("{ct102_dir}/oci.log")).unwrap_or_default();
    let uid_line = poison_log.lines().find(|l| l.starts_with("Uid:")).unwrap_or("");
    let gid_line = poison_log.lines().find(|l| l.starts_with("Gid:")).unwrap_or("");
    let parsed_uid = uid_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(0);
    let parsed_gid = gid_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(0);
    let poison_safe = parsed_uid >= oci102_base
        && parsed_uid <= oci102_max
        && parsed_gid >= oci102_base
        && parsed_gid <= oci102_max
        && parsed_uid != 1000
        && parsed_gid != 65533;

    let r_exec_exited = ctx
        .client
        .rpc(&ControlRequest::ExecCommand {
            id: 102,
            lane_b: false,
            argv: vec![shell_bin.clone(), "-c".into(), "true".into()],
            cwd: Some("/".into()),
        })
        .expect("exec exited oci");
    let exec_rejected_after_exit = matches!(r_exec_exited, ControlResponse::Err { .. });
    let list_after_exit = ctx
        .client
        .rpc(&ControlRequest::ListInstances)
        .expect("list after exit");
    let exit_42_recorded = match &list_after_exit {
        ControlResponse::Ok { instances: Some(v), .. } => v
            .iter()
            .any(|i| i.id == 102 && i.state == InstanceState::Stopped && i.oci_exit_code == Some(42)),
        _ => false,
    };
    let p_restart = make_oci102(ctx, "0", vec![shell_bin.clone(), "-c".into(), "sleep 10".into()], Some("/data"));
    let r_restart = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_restart))
        .expect("restart after auto-exit");
    let restart_ok = matches!(r_restart, ControlResponse::Ok { .. });
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 102 });

    ctx.record(
        "M4-AuditHardeningRegression",
        sym_vol_blocked
            && unknown_user_blocked
            && poison_started
            && poison_safe
            && exec_rejected_after_exit
            && exit_42_recorded
            && restart_ok,
        format!(
            "sym_vol_blk={sym_vol_blocked} unk_user_blk={unknown_user_blocked} poison_uid={parsed_uid}:{parsed_gid} (safe={poison_safe}) exec_exited_blk={exec_rejected_after_exit} exit42={exit_42_recorded} restart_ok={restart_ok}"
        ),
    );

    // Test 6 (M4.5 v1.1.1): Custom -e + Multi-Volume RW+RO + UDP -p NAT + symlink oci.log + --restart CrashLoopBackOff
    let vol_ro_path = format!("{OCI_VOL_DIR}/m4_vol_ro.img");
    make_sparse_file(&vol_ro_path, 32 * 1024 * 1024).expect("make m4_vol_ro.img");
    let r_fmt_ro = ctx
        .client
        .rpc(&ControlRequest::FormatVolume {
            volume_name: "m4_vol_ro".into(),
            volume_image_path: vol_ro_path.clone(),
        })
        .expect("format m4_vol_ro");

    let mut bad_env_params = make_oci102(ctx, "0", vec![shell_bin.clone(), "-c".into(), "sleep 5".into()], None);
    bad_env_params.oci.as_mut().unwrap().env = vec!["BAD-ENV-KEY=1".into()];
    let r_bad_env = ctx
        .client
        .rpc(&ControlRequest::StartInstance(bad_env_params))
        .expect("bad env test");
    let bad_env_rejected = matches!(r_bad_env, ControlResponse::Err { .. });

    let mut m45_params = make_oci102(ctx, "0", vec![shell_bin.clone(), "-c".into(), "sleep 30".into()], None);
    m45_params.power_profile = PowerProfile::Server;
    {
        let o = m45_params.oci.as_mut().unwrap();
        o.env = vec!["CUSTOM_M45=hello_v111".into(), "AEGIS_OCI=0".into()];
        o.ports = vec![
            OciPortMapping {
                host_port: 18089,
                container_port: 8089,
                protocol: OciPortProtocol::Tcp,
                bind_lan: false,
            },
            OciPortMapping {
                host_port: 18089,
                container_port: 8089,
                protocol: OciPortProtocol::Udp,
                bind_lan: false,
            },
        ];
        o.volumes = vec![
            OciVolumeMount {
                volume_name: "m4_vol".into(),
                volume_image_path: vol_path.clone(),
                target_path: "/data".into(),
                read_only: false,
            },
            OciVolumeMount {
                volume_name: "m4_vol_ro".into(),
                volume_image_path: vol_ro_path.clone(),
                target_path: "/cfg".into(),
                read_only: true,
            },
        ];
    }
    let r_m45_start = ctx
        .client
        .rpc(&ControlRequest::StartInstance(m45_params.clone()))
        .expect("start m45");
    let leader_102 = match &r_m45_start {
        ControlResponse::Ok { instances: Some(v), .. } => v.first().and_then(|i| i.leader_pid),
        _ => None,
    };
    let r_m45_chk = ctx
        .client
        .exec(
            102,
            true,
            &shell_bin,
            "echo ENV=$CUSTOM_M45 RES=$AEGIS_OCI; \
             cat /data/hello.txt; \
             (touch /cfg/ro_should_fail 2>&1 || echo RO_BLOCKED)",
        )
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });
    let r_oci_trim = ctx
        .client
        .rpc(&ControlRequest::TrimInstance { id: 102 })
        .expect("trim oci 102");

    if let Ok(probe_cli) = UdpSocket::bind("127.0.0.1:0") {
        let _ = probe_cli.send_to(b"POLLERR_PROBE", "127.0.0.1:18089");
    }
    thread::sleep(Duration::from_millis(80));

    let mut udp_echo_ok = false;
    if let Some(lpid) = leader_102 {
        let cpid = unsafe { libc::fork() };
        if cpid == 0 {
            let ns_c = std::ffi::CString::new(format!("/proc/{lpid}/ns/net")).unwrap();
            let nfd = unsafe { libc::open(ns_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
            if nfd >= 0 && unsafe { libc::setns(nfd, libc::CLONE_NEWNET) } == 0 {
                unsafe { libc::close(nfd); }
                if let Ok(srv) = UdpSocket::bind("127.0.0.1:8089") {
                    let _ = srv.set_read_timeout(Some(Duration::from_secs(3)));
                    let mut b = [0u8; 256];
                    if let Ok((n, peer)) = srv.recv_from(&mut b) {
                        if &b[..n] == b"PING_UDP_M45" {
                            let _ = srv.send_to(b"PONG_UDP_M45", peer);
                        }
                    }
                }
            }
            unsafe { libc::_exit(0); }
        }
        if cpid > 0 {
            thread::sleep(Duration::from_millis(150));
            if let Ok(cli) = UdpSocket::bind("127.0.0.1:0") {
                let _ = cli.set_read_timeout(Some(Duration::from_secs(2)));
                if cli.send_to(b"PING_UDP_M45", "127.0.0.1:18089").is_ok() {
                    let mut rbuf = [0u8; 64];
                    if let Ok((rn, _)) = cli.recv_from(&mut rbuf) {
                        udp_echo_ok = &rbuf[..rn] == b"PONG_UDP_M45";
                    }
                }
            }
            let mut st: libc::c_int = 0;
            unsafe { let _ = libc::waitpid(cpid, &mut st, 0); }
        }
    }

    let canary_path = format!("{work_dir}/oci_log_canary.txt");
    fs::write(&canary_path, b"CANARY_INTACT_M45\n").expect("write oci.log canary");
    let _ = fs::set_permissions(&canary_path, fs::Permissions::from_mode(0o600));
    let _ = ctx.client.exec(
        102,
        true,
        &shell_bin,
        &format!("rm -f /run/aegis/host/oci.log && ln -s {canary_path} /run/aegis/host/oci.log"),
    );

    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 102 });
    let r_udp_rebind = ctx
        .client
        .rpc(&ControlRequest::StartInstance(m45_params))
        .expect("udp rebind start");
    let udp_rebind_ok = matches!(r_udp_rebind, ControlResponse::Ok { .. });
    let canary_content = fs::read_to_string(&canary_path).unwrap_or_default();
    let canary_mode = fs::metadata(&canary_path)
        .map(|m| m.permissions().mode() & 0o777)
        .unwrap_or(0);
    let oci_log_not_symlink = fs::symlink_metadata(format!("{ct102_dir}/oci.log"))
        .map(|m| m.file_type().is_file())
        .unwrap_or(false);
    let oci_log_symlink_blocked =
        canary_content == "CANARY_INTACT_M45\n" && canary_mode == 0o600 && oci_log_not_symlink;
    let _ = fs::remove_file(&canary_path);
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 102 });

    // 6c. --restart=on-failure exponential backoff + 5-crash/60s CrashLoopBackOff breaker
    let mut crash_params = make_oci102(ctx, "0", vec![shell_bin.clone(), "-c".into(), "exit 9".into()], None);
    crash_params.oci.as_mut().unwrap().restart_policy = OciRestartPolicy::OnFailure;
    let r_crash_start = ctx
        .client
        .rpc(&ControlRequest::StartInstance(crash_params))
        .expect("start crash loop");
    let mut crash_loop_tripped = false;
    let mut observed_restarts: u32 = 0;
    for _ in 0..44 {
        thread::sleep(Duration::from_millis(500));
        if let Ok(ControlResponse::Ok { instances: Some(v), .. }) =
            ctx.client.rpc(&ControlRequest::ListInstances)
        {
            if let Some(inst) = v.iter().find(|i| i.id == 102) {
                observed_restarts = inst.oci_restart_count;
                if inst.oci_crash_loop && inst.state == InstanceState::Stopped {
                    crash_loop_tripped = true;
                    break;
                }
            }
        }
    }
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 102 });
    let _ = fs::remove_file(&vol_ro_path);

    let m45_ok = matches!(r_fmt_ro, ControlResponse::Ok { .. })
        && bad_env_rejected
        && matches!(r_m45_start, ControlResponse::Ok { .. })
        && r_m45_chk.stdout.contains("ENV=hello_v111")
        && r_m45_chk.stdout.contains("RES=1")
        && r_m45_chk.stdout.contains("PERSIST_VOL_OK")
        && (r_m45_chk.stdout.contains("Read-only") || r_m45_chk.stdout.contains("RO_BLOCKED"))
        && matches!(r_oci_trim, ControlResponse::Ok { .. })
        && udp_echo_ok
        && udp_rebind_ok
        && oci_log_symlink_blocked
        && matches!(r_crash_start, ControlResponse::Ok { .. })
        && crash_loop_tripped
        && observed_restarts == 4;
    ctx.record(
        "M45-UdpMultiVolRoEnvAndRestartBreaker",
        m45_ok,
        format!(
            "bad_env_blk={bad_env_rejected} udp_echo={udp_echo_ok} udp_rebind={udp_rebind_ok} log_sym_blk={oci_log_symlink_blocked} trim_ok={} crash_loop={crash_loop_tripped} restarts={observed_restarts} | {}",
            matches!(r_oci_trim, ControlResponse::Ok { .. }),
            r_m45_chk.stdout.trim().replace('\n', " ")
        ),
    );
}
