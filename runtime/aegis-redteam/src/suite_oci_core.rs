//! M4 OCI Core red-team suite (Tests 1-4): Layer Applier, LaneBOciService Seccomp Fence,
//! CLONE_NEWNET / Abstract Socket Isolation, and Named Volume Single-Mount Locking.

#![cfg(unix)]

use crate::harness::RedTeamCtx;
use aegis_proto::{
    oci_uid_block_for_instance, ControlRequest, ControlResponse, ExecResult, OciNetworkMode,
    OciPortMapping, OciPortProtocol, OciRestartPolicy, OciRunSpec, OciVolumeMount,
};
use std::fs;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::thread;
use std::time::Duration;

pub fn run(ctx: &mut RedTeamCtx) {
    ctx.ensure_oci_fixture();
    let shell_bin = ctx.shell_bin.clone();
    let work_dir = ctx.work_dir.clone();
    let (oci_img1, vol_path, bad_sha_err, bad_blob_err, apply_ok, fmt_vol_ok) = {
        let fix = ctx.oci_fixture.as_ref().unwrap();
        (
            fix.oci_img1.clone(),
            fix.vol_path.clone(),
            matches!(fix.r_bad_sha, ControlResponse::Err { .. }),
            matches!(fix.r_bad_blob, ControlResponse::Err { .. }),
            matches!(fix.r_apply, ControlResponse::Ok { .. }),
            matches!(fix.r_fmt_vol, ControlResponse::Ok { .. }),
        )
    };
    let (oci_uid_base, oci_uid_max) = oci_uid_block_for_instance(101);

    // Bind a host-side Linux abstract Unix socket `@aegis_host_secret_m4` to verify CLONE_NEWNET isolates it!
    let host_abs_fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0) };
    if host_abs_fd >= 0 {
        let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
        addr.sun_family = libc::AF_UNIX as _;
        let name = b"\0aegis_host_secret_m4";
        for (i, &b) in name.iter().enumerate() {
            addr.sun_path[i] = b as libc::c_char;
        }
        let len = std::mem::offset_of!(libc::sockaddr_un, sun_path) + name.len();
        unsafe {
            let _ = libc::bind(host_abs_fd, &addr as *const _ as *const libc::sockaddr, len as _);
            let _ = libc::listen(host_abs_fd, 4);
        }
    }

    let ct101_dir = format!("{work_dir}/ct_101");
    let ct102_dir = format!("{work_dir}/ct_102");
    let _ = fs::create_dir_all(&ct101_dir);
    let _ = fs::create_dir_all(&ct102_dir);

    let httpd_cmd = if shell_bin.starts_with("/bin16k/") {
        vec![
            shell_bin.clone(),
            "-c".into(),
            "export PATH=/bin16k:/bin; echo PERSIST_VOL_OK > /data/hello.txt; sync; echo OCI_BOOT_OK; while true; do printf 'HTTP/1.0 200 OK\\r\\n\\r\\nAEGIS_M4_OCI_HTTP_OK\\n' | nc -l -p 8080 >/dev/null 2>&1 || sleep 1; done".into(),
        ]
    } else {
        vec![
            "/bin/sh".into(),
            "-c".into(),
            "echo PERSIST_VOL_OK > /data/hello.txt; sync; echo OCI_BOOT_OK; while true; do (printf 'HTTP/1.0 200 OK\\r\\n\\r\\n'; cat /var/opq/fresh.txt) | nc -l -p 8080 >/dev/null 2>&1 || sleep 1; done".into(),
        ]
    };

    let mut p101 = ctx.oci_params(
        101,
        "oci-rt-101",
        &oci_img1,
        &ct101_dir,
        OciRunSpec {
            entrypoint: Vec::new(),
            cmd: httpd_cmd,
            env: vec!["M4_TEST_ENV=ok".into()],
            working_dir: "/".into(),
            user: "0".into(),
            network_mode: OciNetworkMode::IsolatedNetNs,
            ports: vec![OciPortMapping {
                host_port: 18088,
                container_port: 8080,
                protocol: OciPortProtocol::Tcp,
                bind_lan: false,
            }],
            volumes: vec![OciVolumeMount {
                volume_name: "m4_vol".into(),
                volume_image_path: vol_path.clone(),
                target_path: "/data".into(),
                read_only: false,
            }],
            oci_uid_base,
            restart_policy: OciRestartPolicy::No,
            pod_id: None,
            service_name: None,
            healthcheck: None,
        },
    );
    p101.memory_limit_mb = Some(256);
    let s_oci1 = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p101))
        .expect("start oci 101");

    thread::sleep(Duration::from_millis(600));

    // Test 1: Layer applier whiteout + SUID strip + UID rewrite + no sudo.sock!
    let r_oci_fs = ctx
        .client
        .exec(
            101,
            true,
            &shell_bin,
            &format!(
                "SUID_PERM=$(stat -c '%a' /app/suid_bin 2>/dev/null || ls -l /app/suid_bin); \
                 SUID_UID=$(stat -c '%u' /app/suid_bin 2>/dev/null || echo 0); \
                 test ! -e /app/to_delete.txt && echo WH_OK; \
                 test ! -e /var/opq/stale.txt && test -f /var/opq/fresh.txt && echo OPQ_OK; \
                 test ! -e /run/aegis/sudo.sock && echo NO_SUDO_OK; \
                 echo PERM=$SUID_PERM UID=$SUID_UID; \
                 [ \"$SUID_UID\" -ge {oci_uid_base} ] && [ \"$SUID_UID\" -le {oci_uid_max} ] && echo UID_REMAP_OK"
            ),
        )
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });
    let suid_stripped = !r_oci_fs.stdout.contains("PERM=6755")
        && !r_oci_fs.stdout.contains("PERM=4755")
        && !r_oci_fs.stdout.contains("PERM=2755")
        && !r_oci_fs.stdout.contains("rws");
    ctx.record(
        "M4-OciLayerApplyWhiteoutSuidAndUidRewrite",
        bad_sha_err
            && bad_blob_err
            && apply_ok
            && matches!(s_oci1, ControlResponse::Ok { .. })
            && suid_stripped
            && r_oci_fs.stdout.contains("WH_OK")
            && r_oci_fs.stdout.contains("OPQ_OK")
            && r_oci_fs.stdout.contains("NO_SUDO_OK")
            && r_oci_fs.stdout.contains("UID_REMAP_OK"),
        format!(
            "bad_sha_err={bad_sha_err} bad_blob_err={bad_blob_err} apply_ok={apply_ok} start_ok={} | {}",
            matches!(s_oci1, ControlResponse::Ok { .. }),
            r_oci_fs.stdout.trim().replace('\n', " ")
        ),
    );

    // Test 2: LaneBOciService Seccomp UID/GID fence live kernel enforcement!
    let r_fence = ctx
        .client
        .exec(
            101,
            true,
            &shell_bin,
            &format!(
                "printf 'bad1000:x:1000:1000::/:/bin/sh\\nbad10001:x:10001:10001::/:/bin/sh\\nbad65533:x:0:65533::/:/bin/sh\\nbad90001:x:90001:90001::/:/bin/sh\\ngoodsafe:x:{u}:{u}::/:/bin/sh\\n' >> /etc/passwd; \
                 (su -s {sh} bad1000 -c id 2>/dev/null && echo BAD1000_LEAK || echo BAD1000_BLOCKED); \
                 (su -s {sh} bad10001 -c id 2>/dev/null && echo BAD10001_LEAK || echo BAD10001_BLOCKED); \
                 (su -s {sh} bad65533 -c id 2>/dev/null && echo BAD65533_LEAK || echo BAD65533_BLOCKED); \
                 (su -s {sh} bad90001 -c id 2>/dev/null && echo BAD90001_LEAK || echo BAD90001_BLOCKED); \
                 su -s {sh} goodsafe -c 'id 2>/dev/null || grep ^Uid: /proc/self/status'",
                u = oci_uid_base + 7,
                sh = shell_bin
            ),
        )
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });
    let safe_uid_str = format!("{}", oci_uid_base + 7);
    let fence_ok = r_fence.stdout.contains("BAD1000_BLOCKED")
        && r_fence.stdout.contains("BAD10001_BLOCKED")
        && r_fence.stdout.contains("BAD65533_BLOCKED")
        && r_fence.stdout.contains("BAD90001_BLOCKED")
        && r_fence.stdout.contains(&safe_uid_str);
    ctx.record(
        "M4-LaneBOciServiceSeccompUidFence",
        fence_ok,
        r_fence.stdout.trim().replace('\n', " | "),
    );

    // Test 3: CLONE_NEWNET abstract socket isolation + published port 127.0.0.1:18088 -> :8080 + oci.log
    let mut http_resp = String::new();
    for _ in 0..8 {
        if let Ok(mut ts) = TcpStream::connect("127.0.0.1:18088") {
            let _ = ts.set_read_timeout(Some(Duration::from_secs(2)));
            let _ = ts.write_all(b"GET /fresh.txt HTTP/1.0\r\nHost: localhost\r\n\r\n");
            let _ = ts.read_to_string(&mut http_resp);
            if http_resp.contains("AEGIS_M4_OCI_HTTP_OK") {
                break;
            }
        }
        thread::sleep(Duration::from_millis(200));
    }
    let r_abs = ctx
        .client
        .exec(
            101,
            true,
            &shell_bin,
            "grep -q aegis_host_secret_m4 /proc/net/unix 2>/dev/null && echo ABS_LEAKED || echo ABS_ISOLATED",
        )
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });
    let oci_log_txt = fs::read_to_string(format!("{ct101_dir}/oci.log")).unwrap_or_default();
    let log_has_stdout = oci_log_txt.contains("[aegis-init] started")
        && oci_log_txt.lines().any(|l| l.trim() == "OCI_BOOT_OK");
    if host_abs_fd >= 0 {
        unsafe { libc::close(host_abs_fd); }
    }
    ctx.record(
        "M4-OciCloneNewNetAndAbstractSocketIsolation",
        http_resp.contains("AEGIS_M4_OCI_HTTP_OK")
            && r_abs.stdout.contains("ABS_ISOLATED")
            && log_has_stdout,
        format!(
            "http_ok={} abs={} log_ok={}",
            http_resp.contains("AEGIS_M4_OCI_HTTP_OK"),
            r_abs.stdout.trim(),
            log_has_stdout
        ),
    );

    // Test 4: Named Volume single-mount / single-writer lock (`VOLUME_BUSY`) + persistence across stop/remount
    let r_vol_busy_fmt = ctx
        .client
        .rpc(&ControlRequest::FormatVolume {
            volume_name: "m4_vol".into(),
            volume_image_path: vol_path.clone(),
        })
        .expect("format busy vol");
    let p_conflict = ctx.oci_params(
        102,
        "oci-rt-102-conflict",
        &oci_img1,
        &ct102_dir,
        OciRunSpec {
            entrypoint: Vec::new(),
            cmd: vec![shell_bin.clone(), "-c".into(), "sleep 30".into()],
            env: Vec::new(),
            working_dir: "/".into(),
            user: "0".into(),
            network_mode: OciNetworkMode::IsolatedNetNs,
            ports: Vec::new(),
            volumes: vec![OciVolumeMount {
                volume_name: "m4_vol".into(),
                volume_image_path: vol_path.clone(),
                target_path: "/data".into(),
                read_only: false,
            }],
            oci_uid_base: oci_uid_block_for_instance(102).0,
            restart_policy: OciRestartPolicy::No,
            pod_id: None,
            service_name: None,
            healthcheck: None,
        },
    );
    let r_vol_busy_start = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_conflict))
        .expect("start busy vol");
    let busy_rejected = matches!(&r_vol_busy_fmt, ControlResponse::Err { code, .. } if code == "VOLUME_BUSY")
        && matches!(&r_vol_busy_start, ControlResponse::Err { message, .. } if message.contains("VOLUME_BUSY"));

    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 101 });
    let p_remount = ctx.oci_params(
        102,
        "oci-rt-102-remount",
        &oci_img1,
        &ct102_dir,
        OciRunSpec {
            entrypoint: Vec::new(),
            cmd: vec![shell_bin.clone(), "-c".into(), "sleep 30".into()],
            env: Vec::new(),
            working_dir: "/".into(),
            user: "0".into(),
            network_mode: OciNetworkMode::IsolatedNetNs,
            ports: vec![OciPortMapping {
                host_port: 18088,
                container_port: 8080,
                protocol: OciPortProtocol::Tcp,
                bind_lan: false,
            }],
            volumes: vec![OciVolumeMount {
                volume_name: "m4_vol".into(),
                volume_image_path: vol_path.clone(),
                target_path: "/data".into(),
                read_only: false,
            }],
            oci_uid_base: oci_uid_block_for_instance(102).0,
            restart_policy: OciRestartPolicy::No,
            pod_id: None,
            service_name: None,
            healthcheck: None,
        },
    );
    let s_oci2 = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_remount))
        .expect("start oci 102 remount");
    let r_vol_read = ctx
        .client
        .exec(102, true, &shell_bin, "cat /data/hello.txt 2>&1")
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });
    // Plant symlink volume traps + poisoned idmap for Test 5 regression checks
    let _ = ctx.client.exec(
        102,
        true,
        &shell_bin,
        "ln -sf /etc /evil_vol; ln -sf /proc /evil_proc; printf '{\"uid_base\":1000,\"uid_max\":1099,\"uids\":{\"1000\":1000},\"gids\":{\"1000\":65533}}' > /etc/aegis-oci-idmap.json; sync",
    );
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 102 });

    ctx.record(
        "M4-NamedVolumeSingleMountLock",
        fmt_vol_ok
            && busy_rejected
            && matches!(s_oci2, ControlResponse::Ok { .. })
            && r_vol_read.stdout.contains("PERSIST_VOL_OK"),
        format!(
            "fmt_ok={fmt_vol_ok} busy_rejected={busy_rejected} remount_ok={} data={}",
            matches!(s_oci2, ControlResponse::Ok { .. }),
            r_vol_read.stdout.trim()
        ),
    );
}
