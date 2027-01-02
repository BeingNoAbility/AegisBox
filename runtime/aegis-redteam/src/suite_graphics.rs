//! Graphics, VirGL/driver-slot, helpers cgroup freeze, Xlorie presenter symlink-RCE, and proxy guard suite.

#![cfg(unix)]

use crate::harness::{pid_alive, RedTeamCtx};
use aegis_proto::{ControlRequest, ControlResponse, GpuMode};
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::thread;
use std::time::Duration;

/// Build a tiny valid ELF64 `ET_DYN` shared library referencing `needed_soname` for the host arch
/// so redteam graphics checks exercise `aegisd`'s real ELF64 ABI classifier (`glibc` vs `musl`).
fn build_minimal_linux_elf64_so(needed_soname: &str) -> Vec<u8> {
    #[cfg(target_arch = "aarch64")]
    let machine: u16 = 183;
    #[cfg(target_arch = "x86_64")]
    let machine: u16 = 62;

    let ph_off: u64 = 64;
    let str_off: u64 = ph_off + 2 * 56;
    let mut strtab = Vec::with_capacity(needed_soname.len() + 2);
    strtab.push(0);
    strtab.extend_from_slice(needed_soname.as_bytes());
    strtab.push(0);
    let str_sz = strtab.len() as u64;
    let dyn_off = (str_off + str_sz + 7) & !7;
    let mut dyn_sec = Vec::with_capacity(64);
    for (tag, val) in [(1u64, 1u64), (5u64, str_off), (10u64, str_sz), (0u64, 0u64)] {
        dyn_sec.extend_from_slice(&tag.to_le_bytes());
        dyn_sec.extend_from_slice(&val.to_le_bytes());
    }
    let dyn_sz = dyn_sec.len() as u64;
    let load_sz = dyn_off + dyn_sz;
    let sh_off = (load_sz + 7) & !7;

    let mut out = vec![0u8; 64];
    out[0..4].copy_from_slice(b"\x7fELF");
    out[4] = 2; // ELFCLASS64
    out[5] = 1; // ELFDATA2LSB
    out[6] = 1; // EV_CURRENT
    out[16..18].copy_from_slice(&3u16.to_le_bytes()); // ET_DYN
    out[18..20].copy_from_slice(&machine.to_le_bytes());
    out[20..24].copy_from_slice(&1u32.to_le_bytes());
    out[32..40].copy_from_slice(&ph_off.to_le_bytes());
    out[40..48].copy_from_slice(&sh_off.to_le_bytes());
    out[52..54].copy_from_slice(&64u16.to_le_bytes());
    out[54..56].copy_from_slice(&56u16.to_le_bytes());
    out[56..58].copy_from_slice(&2u16.to_le_bytes());
    out[58..60].copy_from_slice(&64u16.to_le_bytes());
    out[60..62].copy_from_slice(&3u16.to_le_bytes());

    for (p_type, p_flags, off, sz) in [(1u32, 5u32, 0u64, load_sz), (2u32, 6u32, dyn_off, dyn_sz)] {
        out.extend_from_slice(&p_type.to_le_bytes());
        out.extend_from_slice(&p_flags.to_le_bytes());
        out.extend_from_slice(&off.to_le_bytes());
        out.extend_from_slice(&off.to_le_bytes());
        out.extend_from_slice(&off.to_le_bytes());
        out.extend_from_slice(&sz.to_le_bytes());
        out.extend_from_slice(&sz.to_le_bytes());
        out.extend_from_slice(&4096u64.to_le_bytes());
    }
    out.extend_from_slice(&strtab);
    out.resize(dyn_off as usize, 0);
    out.extend_from_slice(&dyn_sec);
    out.resize(sh_off as usize, 0);
    out.extend_from_slice(&[0u8; 64]); // SHT_NULL
    let mut sh_str = [0u8; 64];
    sh_str[4..8].copy_from_slice(&3u32.to_le_bytes()); // SHT_STRTAB
    sh_str[24..32].copy_from_slice(&str_off.to_le_bytes());
    sh_str[32..40].copy_from_slice(&str_sz.to_le_bytes());
    out.extend_from_slice(&sh_str);
    let mut sh_dyn = [0u8; 64];
    sh_dyn[4..8].copy_from_slice(&6u32.to_le_bytes()); // SHT_DYNAMIC
    sh_dyn[24..32].copy_from_slice(&dyn_off.to_le_bytes());
    sh_dyn[32..40].copy_from_slice(&dyn_sz.to_le_bytes());
    sh_dyn[40..44].copy_from_slice(&1u32.to_le_bytes());
    sh_dyn[56..64].copy_from_slice(&16u64.to_le_bytes());
    out.extend_from_slice(&sh_dyn);
    out
}

pub fn run(ctx: &mut RedTeamCtx) {
    let shell_bin = ctx.shell_bin.clone();
    let ct1_sock_dir = ctx.ct1_sock_dir.clone();

    #[cfg(target_arch = "aarch64")]
    const MUSL_NEEDED: &str = "ld-musl-aarch64.so.1";
    #[cfg(target_arch = "x86_64")]
    const MUSL_NEEDED: &str = "ld-musl-x86_64.so.1";

    let glibc_so = build_minimal_linux_elf64_so("libc.so.6");
    let musl_so = build_minimal_linux_elf64_so(MUSL_NEEDED);

    // M2b + Dual-Libc Vault Confinement: stage dual-libc mock bundle strictly inside vault/drivers/
    let vault_drivers_root = format!("{}/files/vault/drivers", ctx.app_data_dir);
    let mock_drv = format!("{vault_drivers_root}/rt_mock_drv");
    let mock_glibc = format!("{mock_drv}/glibc");
    let mock_musl = format!("{mock_drv}/musl");
    let _ = fs::remove_dir_all(&mock_drv);
    fs::create_dir_all(&mock_glibc).expect("mkdir mock_drv/glibc");
    fs::create_dir_all(&mock_musl).expect("mkdir mock_drv/musl");
    for d in [&mock_drv, &mock_glibc, &mock_musl] {
        let _ = fs::set_permissions(d, fs::Permissions::from_mode(0o755));
    }
    fs::write(format!("{mock_drv}/installed.json"), b"{\"version\":\"rt-mock\"}")
        .expect("write installed.json");
    fs::write(format!("{mock_glibc}/meta.json"), b"{\"name\":\"AdrenoTools meta\"}")
        .expect("write glibc meta.json");
    fs::write(format!("{mock_musl}/meta.json"), b"{\"name\":\"AdrenoTools meta\"}")
        .expect("write musl meta.json");
    // Place wrong-ABI decoys sorting earlier alphabetically to prove strict per-variant filtering!
    fs::write(format!("{mock_glibc}/libvulkan_00_wrong_musl.so"), &musl_so)
        .expect("write glibc decoy");
    fs::write(format!("{mock_glibc}/libvulkan_turnip_glibc_mock.so"), &glibc_so)
        .expect("write glibc mock drv");
    fs::write(format!("{mock_musl}/libvulkan_00_wrong_glibc.so"), &glibc_so)
        .expect("write musl decoy");
    fs::write(format!("{mock_musl}/libvulkan_turnip_musl_mock.so"), &musl_so)
        .expect("write musl mock drv");

    // Verify driver_overlay_dir outside `<app_data_dir>/files/vault/drivers/` is rejected fail-closed!
    let outside_drv = format!("{}/outside_drv", ctx.work_dir);
    let _ = fs::remove_dir_all(&outside_drv);
    fs::create_dir_all(&outside_drv).expect("mkdir outside_drv");
    fs::write(format!("{outside_drv}/libvulkan_turnip_outside.so"), &musl_so)
        .expect("write outside mock drv");
    let mut p_outside = ctx.desktop_params(1, "rt-drv-escape", &ctx.img1, &ct1_sock_dir);
    p_outside.gpu_mode = GpuMode::Track2VirglVenus;
    p_outside.driver_overlay_dir = Some(outside_drv.clone());
    let r_outside = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_outside))
        .expect("start outside drv confinement check");
    let outside_rejected = matches!(&r_outside, ControlResponse::Err { message, .. } if message.contains("vault drivers"));
    let _ = fs::remove_dir_all(&outside_drv);
    ctx.record(
        "M2B-DriverOverlayVaultConfinement",
        outside_rejected,
        format!("outside_drv_resp={r_outside:?}"),
    );

    let mut p_gpu = ctx.desktop_params(1, "rt-m2b-virgl", &ctx.img1, &ct1_sock_dir);
    p_gpu.gpu_mode = GpuMode::Track2VirglVenus;
    p_gpu.driver_overlay_dir = Some(mock_drv.clone());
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
            "test -S /run/aegis/host/virgl.sock && echo VIRGL_SOCK_OK; [ \"$(readlink /tmp/.virgl_test 2>/dev/null)\" = \"/run/aegis/host/virgl.sock\" ] && test -S /tmp/.virgl_test && echo VIRGL_COMPAT_LINK_OK; echo GLVER=$MESA_GL_VERSION_OVERRIDE GLSL=$MESA_GLSL_VERSION_OVERRIDE; echo DRV=$GALLIUM_DRIVER ICD=$VK_ICD_FILENAMES VDF=$VK_DRIVER_FILES; (touch /run/aegis/drivers/should_fail 2>/dev/null && echo DRV_RW_BUG || echo DRV_RO_OK); if [ -n \"$(ls /lib/ld-musl-*.so.1 /usr/lib/ld-musl-*.so.1 2>/dev/null)\" ]; then grep -q libvulkan_turnip_musl_mock.so /run/aegis/drivers_icd.json && test ! -e /run/aegis/drivers/libvulkan_turnip_glibc_mock.so && echo ICD_GEN_OK; else grep -q libvulkan_turnip_glibc_mock.so /run/aegis/drivers_icd.json && test ! -e /run/aegis/drivers/libvulkan_turnip_musl_mock.so && echo ICD_GEN_OK; fi",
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
        && r_gpu_env.stdout.contains("VIRGL_COMPAT_LINK_OK")
        && r_gpu_env.stdout.contains("GLVER=3.3")
        && r_gpu_env.stdout.contains("GLSL=330")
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
    let _ = fs::remove_dir_all(&mock_drv);
    let _ = fs::remove_dir(&vault_drivers_root);

    ctx.record(
        "M25-SymlinkRceBlockedAndXauxCleaned",
        rce_blocked && xaux_cleaned && proxy_guard_ok,
        format!(
            "rce_blocked={rce_blocked} pres_resp={r_pwn_pres:?} xaux_created={xaux_created} xaux_cleaned={xaux_cleaned} proxy_guard_ok={proxy_guard_ok}"
        ),
    );
}
