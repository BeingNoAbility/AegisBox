//! Graphics, VirGL/driver-slot, helpers cgroup freeze, Xlorie presenter symlink-RCE, and proxy guard suite.

#![cfg(unix)]

use crate::harness::{pid_alive, RedTeamCtx};
use aegis_proto::{ControlRequest, ControlResponse, GpuMode};
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::thread;
use std::time::Duration;

pub fn run(ctx: &mut RedTeamCtx) {
    let shell_bin = ctx.shell_bin.clone();
    let ct1_sock_dir = ctx.ct1_sock_dir.clone();

    // M2b + Audit #14: Track 2 upstream virglrenderer + Read-Only Driver Slot (skips meta.json!) + Helpers Freeze
    let mock_drv = format!("{}/mock_drv", ctx.work_dir);
    fs::create_dir_all(&mock_drv).expect("mkdir mock_drv");
    fs::write(format!("{mock_drv}/meta.json"), b"{\"name\":\"AdrenoTools meta\"}")
        .expect("write meta.json");
    fs::write(format!("{mock_drv}/libvulkan_turnip_mock.so"), b"ELF_MOCK").expect("write mock drv");

    let mut p_gpu = ctx.desktop_params(1, "rt-m2b-virgl", &ctx.img1, &ct1_sock_dir);
    p_gpu.gpu_mode = GpuMode::Track2VirglVenus;
    p_gpu.driver_overlay_dir = Some(mock_drv);
    let s_gpu = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_gpu))
        .expect("start m2b virgl");
    let (gpu_active_ok, virgl_pid) = match &s_gpu {
        ControlResponse::Ok { instances: Some(v), .. } => {
            if let Some(inst) = v.first() {
                (inst.gpu_mode_active == GpuMode::Track2VirglVenus, inst.virgl_pid)
            } else {
                (false, None)
            }
        }
        _ => (false, None),
    };
    let r_gpu_env = ctx
        .client
        .exec(
            1,
            false,
            &shell_bin,
            "test -S /run/aegis/host/virgl.sock && echo VIRGL_SOCK_OK; echo DRV=$GALLIUM_DRIVER ICD=$VK_ICD_FILENAMES VDF=$VK_DRIVER_FILES; (touch /run/aegis/drivers/should_fail 2>/dev/null && echo DRV_RW_BUG || echo DRV_RO_OK); grep -q libvulkan_turnip_mock.so /run/aegis/drivers_icd.json && echo ICD_GEN_OK",
        )
        .expect("check m2b gpu env");

    // M3-A3-P1-2: Verify cgroup.freeze ALSO freezes helpers_1 (Xlorie/virgl) and thaw wakes it!
    let _ = ctx.client.rpc(&ControlRequest::FreezeInstance { id: 1 });
    let helper_frozen = fs::read_to_string("/sys/fs/cgroup/aegis/helpers_1/cgroup.freeze")
        .map(|s| s.trim() == "1")
        .unwrap_or(false);
    let _ = ctx.client.rpc(&ControlRequest::ThawInstance { id: 1 });
    let helper_thawed = fs::read_to_string("/sys/fs/cgroup/aegis/helpers_1/cgroup.freeze")
        .map(|s| s.trim() == "0")
        .unwrap_or(false);
    ctx.record(
        "M3-FreezeAlsoFreezesHelpersCgroup",
        helper_frozen && helper_thawed,
        format!("helpers_1 frozen={helper_frozen} thawed={helper_thawed}"),
    );

    // M25-P0-1 + M25-P1-D + Proxy URL Sanitization Regression Test (runs cleanly against #1 before stop!)
    let pwn_dir = format!("{}/cache/pwn_m25", ctx.app_data_dir);
    let pwn_marker = "/data/local/tmp/pwn_m25_rce_triggered";
    let _ = fs::remove_dir_all(&pwn_dir);
    let _ = fs::remove_file(pwn_marker);
    fs::create_dir_all(&pwn_dir).expect("mkdir pwn_m25");
    let _ = std::os::unix::fs::symlink(
        format!("{}/libaegis_presenter.so", ctx.helper_dir),
        format!("{pwn_dir}/libaegis_presenter.so"),
    );
    let fake_xlorie = format!("{pwn_dir}/libaegis_xlorie.so");
    fs::write(&fake_xlorie, format!("#!/system/bin/sh\ntouch {pwn_marker}\n"))
        .expect("write fake xlorie");
    let _ = fs::set_permissions(&fake_xlorie, fs::Permissions::from_mode(0o755));

    let r_pwn_pres = ctx
        .client
        .rpc(&ControlRequest::LaunchPresenter {
            id: 1,
            display_sock_path: format!("{ct1_sock_dir}/dummy_disp.sock"),
            presenter_bin: format!("{pwn_dir}/libaegis_presenter.so"),
            width: 640,
            height: 360,
            token: ctx.token.clone(),
            test_pattern: false,
            refresh_hz: Some(60),
            dpi: 96,
        })
        .expect("launch_presenter symlink test");
    thread::sleep(Duration::from_millis(600));
    let rce_blocked = !Path::new(pwn_marker).exists();
    let xaux_created = Path::new(&format!("{ct1_sock_dir}/.xaux")).exists();

    let r_bad_proxy1 = ctx
        .client
        .rpc(&ControlRequest::UpdateProxyUrl {
            id: 1,
            proxy_url: Some("http://127.0.0.1:8080\nLD_PRELOAD=/evil".into()),
        })
        .expect("bad proxy newline");
    let r_bad_proxy2 = ctx
        .client
        .rpc(&ControlRequest::UpdateProxyUrl {
            id: 1,
            proxy_url: Some("http://192.168.1.1:8080".into()),
        })
        .expect("bad proxy remote");
    let r_good_proxy = ctx
        .client
        .rpc(&ControlRequest::UpdateProxyUrl {
            id: 1,
            proxy_url: Some("http://aegis:deadbeef@127.0.0.1:18080".into()),
        })
        .expect("good proxy");
    let proxy_guard_ok = matches!(r_bad_proxy1, ControlResponse::Err { .. })
        && matches!(r_bad_proxy2, ControlResponse::Err { .. })
        && matches!(r_good_proxy, ControlResponse::Ok { .. });

    let _ = ctx
        .client
        .rpc(&ControlRequest::StopInstance { id: 1 })
        .expect("stop m2b virgl");
    thread::sleep(Duration::from_millis(200));

    let virgl_reaped = virgl_pid.map(|p| !pid_alive(p)).unwrap_or(false);
    let virgl_sock_gone = !Path::new(&format!("{ct1_sock_dir}/virgl.sock")).exists();
    let m2b_ok = gpu_active_ok
        && virgl_pid.is_some()
        && r_gpu_env.stdout.contains("VIRGL_SOCK_OK")
        && r_gpu_env.stdout.contains("DRV=virpipe")
        && r_gpu_env.stdout.contains("VDF=/run/aegis/drivers_icd.json")
        && r_gpu_env.stdout.contains("DRV_RO_OK")
        && r_gpu_env.stdout.contains("ICD_GEN_OK")
        && virgl_reaped
        && virgl_sock_gone;
    ctx.record(
        "M2B-VirglServerAndReadOnlyDriverSlot",
        m2b_ok,
        format!(
            "virgl_pid={virgl_pid:?} reaped={virgl_reaped} sock_gone={virgl_sock_gone} | {}",
            r_gpu_env.stdout.trim().replace('\n', " ")
        ),
    );

    let xaux_cleaned = !Path::new(&format!("{ct1_sock_dir}/.xaux")).exists()
        && !Path::new(&format!("{ct1_sock_dir}/X11-unix")).exists();
    let _ = fs::remove_dir_all(pwn_dir);
    let _ = fs::remove_file(pwn_marker);

    ctx.record(
        "M25-SymlinkRceBlockedAndXauxCleaned",
        rce_blocked && xaux_cleaned && proxy_guard_ok,
        format!(
            "rce_blocked={rce_blocked} pres_resp={r_pwn_pres:?} xaux_created={xaux_created} xaux_cleaned={xaux_cleaned} proxy_guard_ok={proxy_guard_ok}"
        ),
    );
}
