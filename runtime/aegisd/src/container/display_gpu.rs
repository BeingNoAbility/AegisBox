//! Display presenter (`libaegis_presenter.so`), standalone headless `Xlorie` (`libaegis_xlorie.so`),
//! and Track 2 `virgl_test_server` (`libaegis_virgl.so`) lifecycle helpers inside `helpers_<id>`.

use aegis_proto::GpuMode;
use std::io::Write;
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::caps::{close_fds_from, set_non_dumpable};
use crate::sys::{dup2_raw, lock_or_recover, prctl, setsid, to_cstr, waitpid_status};
use crate::unix_util::terminate_pid_bounded;

use super::ContainerRuntime;

const MIN_DISPLAY_WIDTH: u32 = 640;
const MAX_DISPLAY_WIDTH: u32 = 3840;
const MIN_DISPLAY_HEIGHT: u32 = 360;
const MAX_DISPLAY_HEIGHT: u32 = 2560;
const MAX_DISPLAY_PIXELS: u64 = 8_300_000;

fn validate_display_geometry(width: u32, height: u32) -> Result<(), String> {
    if !(MIN_DISPLAY_WIDTH..=MAX_DISPLAY_WIDTH).contains(&width)
        || !(MIN_DISPLAY_HEIGHT..=MAX_DISPLAY_HEIGHT).contains(&height)
    {
        return Err(format!(
            "invalid display resolution {width}x{height}: width must be {MIN_DISPLAY_WIDTH}..={MAX_DISPLAY_WIDTH}, height must be {MIN_DISPLAY_HEIGHT}..={MAX_DISPLAY_HEIGHT}"
        ));
    }
    let pixels = (width as u64).saturating_mul(height as u64);
    if pixels > MAX_DISPLAY_PIXELS {
        return Err(format!(
            "display resolution {width}x{height} ({pixels} px) exceeds 4K pixel budget ({MAX_DISPLAY_PIXELS} px)"
        ));
    }
    Ok(())
}

fn send_xlorie_ctrl_resize(host_socket_dir: &str, w: u32, h: u32, hz: u32, dpi: u32) -> bool {
    let ctrl_path = format!("{host_socket_dir}/.xaux/ctrl.sock");
    let Ok(mut sock) = UnixStream::connect(&ctrl_path) else {
        return false;
    };
    let _ = sock.set_write_timeout(Some(Duration::from_millis(500)));
    let mut payload = [0u8; 16];
    payload[0..4].copy_from_slice(&w.to_le_bytes());
    payload[4..8].copy_from_slice(&h.to_le_bytes());
    payload[8..12].copy_from_slice(&hz.to_le_bytes());
    payload[12..16].copy_from_slice(&dpi.to_le_bytes());
    sock.write_all(&payload).is_ok()
}

impl ContainerRuntime {
    /// Launch crash-isolated `aegis-presenter` (`u:r:su:s0` / `u:r:ksu:s0`, `PR_SET_DUMPABLE=0`)
    /// connected inward to App's `display_sock_path` and serving container's `host_socket_dir` Xlorie/X11!
    #[allow(clippy::too_many_arguments)]
    pub fn launch_presenter(
        self: &Arc<Self>,
        id: u32,
        display_sock_path: &str,
        presenter_bin: &str,
        width: u32,
        height: u32,
        token: &str,
        test_pattern: bool,
        refresh_hz: u32,
        dpi: u32,
    ) -> Result<i32, String> {
        validate_display_geometry(width, height)?;
        let hz = refresh_hz.clamp(30, 144);
        let target_dpi = if dpi == 0 { 96 } else { dpi.clamp(72, 384) };
        let canon_presenter = self.validate_presenter_bin(presenter_bin)?;

        let (
            host_socket_dir,
            lane_a_uid,
            leader_pid,
            existing_xlorie,
            existing_xlorie_params,
            old_presenter_pid,
        ) = {
            let mut guard = lock_or_recover(&self.instances);
            let inst = guard
                .get_mut(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            let old_pid = inst.presenter_pid.take();
            (
                inst.host_socket_dir.clone(),
                inst.lane_a_uid,
                inst.leader_pid,
                inst.xlorie_pid,
                inst.xlorie_params,
                old_pid,
            )
        };

        if let Some(old_pid) = old_presenter_pid {
            terminate_pid_bounded(old_pid, 500);
        }

        let mut cmd = std::process::Command::new(&canon_presenter);
        cmd.args([
            "--display-sock",
            display_sock_path,
            "--host-dir",
            &host_socket_dir,
            "--app-uid",
            &self.expected_app_uid.to_string(),
            "--lane-a-uid",
            &lane_a_uid.to_string(),
            "--width",
            &width.to_string(),
            "--height",
            &height.to_string(),
            "--refresh-hz",
            &hz.to_string(),
            "--token-stdin",
        ]);
        if test_pattern {
            cmd.arg("--test-pattern");
        }
        let mut child = cmd
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::inherit())
            .spawn()
            .map_err(|e| format!("spawn aegis-presenter failed: {e}"))?;

        if let Some(mut stdin) = child.stdin.take() {
            let _ = stdin.write_all(format!("{token}\n").as_bytes());
        }
        let ppid = child.id() as i32;
        let _ = self.cgroups.attach_helper_pid(id, ppid);

        if let Some(inst) = lock_or_recover(&self.instances).get_mut(&id) {
            inst.presenter_pid = Some(ppid);
        }

        let rt_reap = Arc::clone(self);
        let _ = thread::Builder::new()
            .name(format!("reap-pres-{id}"))
            .spawn(move || {
                let _ = child.wait();
                let mut was_active = false;
                if let Ok(mut guard) = rt_reap.instances.lock() {
                    if let Some(inst) = guard.get_mut(&id) {
                        if inst.presenter_pid == Some(ppid) {
                            inst.presenter_pid = None;
                            was_active = true;
                        }
                    }
                }
                if was_active {
                    rt_reap.external_input.release_if_instance(id);
                }
            });

        // Ensure standalone headless GPLv3 Xlorie (`libaegis_xlorie.so`) is running for this instance!
        let xlorie_alive = existing_xlorie
            .map(|p| p > 1 && Path::new(&format!("/proc/{p}")).exists())
            .unwrap_or(false);
        if !test_pattern {
            if !xlorie_alive {
                if let Some(xlorie_bin) = self.resolve_xlorie_bin(&canon_presenter) {
                    let _ = self.spawn_xlorie_for_instance(
                        id,
                        &xlorie_bin,
                        &host_socket_dir,
                        leader_pid,
                        width,
                        height,
                        hz,
                        target_dpi,
                    );
                }
            } else if existing_xlorie_params != Some((width, height, hz, target_dpi))
                && send_xlorie_ctrl_resize(&host_socket_dir, width, height, hz, target_dpi)
            {
                if let Some(inst) = lock_or_recover(&self.instances).get_mut(&id) {
                    inst.xlorie_params = Some((width, height, hz, target_dpi));
                }
            }
        }
        Ok(ppid)
    }

    fn resolve_xlorie_bin(&self, canon_presenter: &Path) -> Option<std::path::PathBuf> {
        canon_presenter
            .parent()
            .and_then(|d| {
                self.validate_trusted_helper_exe(
                    &d.join("libaegis_xlorie.so"),
                    "libaegis_xlorie.so",
                )
                .ok()
            })
            .or_else(|| {
                self.native_lib_dir.as_ref().and_then(|d| {
                    self.validate_trusted_helper_exe(
                        &d.join("libaegis_xlorie.so"),
                        "libaegis_xlorie.so",
                    )
                    .ok()
                })
            })
    }

    fn find_guest_xkb_dir(leader_pid: i32) -> Option<String> {
        [
            format!("/proc/{leader_pid}/root/usr/share/X11/xkb"),
            format!("/proc/{leader_pid}/root/usr/share/xkeyboard-config-2"),
        ]
        .into_iter()
        .find(|p| Path::new(p).is_dir())
    }

    #[allow(clippy::too_many_arguments)]
    fn spawn_xlorie_for_instance(
        self: &Arc<Self>,
        id: u32,
        xlorie_bin: &Path,
        host_socket_dir: &str,
        leader_pid: i32,
        width: u32,
        height: u32,
        hz: u32,
        dpi: u32,
    ) -> Result<(), String> {
        let clamped_dpi = dpi.clamp(72, 384);
        let mut xcmd = std::process::Command::new(xlorie_bin);
        xcmd.args([
            "--host-dir",
            host_socket_dir,
            "--display",
            ":0",
            "--width",
            &width.to_string(),
            "--height",
            &height.to_string(),
            "--refresh-hz",
            &hz.to_string(),
            "--dpi",
            &clamped_dpi.to_string(),
        ]);
        let guest_xkb = Self::find_guest_xkb_dir(leader_pid);
        let has_xkb = guest_xkb.is_some();
        if let Some(ref xkb) = guest_xkb {
            xcmd.args(["--xkb-dir", xkb]);
        }
        let mut xchild = xcmd
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::inherit())
            .spawn()
            .map_err(|e| format!("spawn Xlorie {} failed: {e}", xlorie_bin.display()))?;
        let xpid = xchild.id() as i32;
        let _ = self.cgroups.attach_helper_pid(id, xpid);
        if let Some(inst) = lock_or_recover(&self.instances).get_mut(&id) {
            inst.xlorie_pid = Some(xpid);
            inst.xlorie_has_xkb = has_xkb;
            inst.xlorie_bin = Some(xlorie_bin.to_string_lossy().into_owned());
            inst.xlorie_params = Some((width, height, hz, clamped_dpi));
        }
        let rt_x = Arc::clone(self);
        let _ = thread::Builder::new()
            .name(format!("reap-xlorie-{id}"))
            .spawn(move || {
                let _ = xchild.wait();
                let mut was_active = false;
                if let Ok(mut guard) = rt_x.instances.lock() {
                    if let Some(inst) = guard.get_mut(&id) {
                        if inst.xlorie_pid == Some(xpid) {
                            inst.xlorie_pid = None;
                            was_active = true;
                        }
                    }
                }
                if was_active {
                    rt_x.external_input.release_if_instance(id);
                }
            });
        Ok(())
    }

    /// Smoothly restart `Xlorie` with `--xkb-dir` if it initially started before guest XKB keymaps
    /// were installed (e.g. fresh container desktop installation). Returns `true` if restarted.
    pub fn refresh_xlorie_xkb(self: &Arc<Self>, id: u32) -> Result<bool, String> {
        let (old_pid, has_xkb, leader_pid, host_socket_dir, stored_bin, params) = {
            let guard = lock_or_recover(&self.instances);
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            (
                inst.xlorie_pid,
                inst.xlorie_has_xkb,
                inst.leader_pid,
                inst.host_socket_dir.clone(),
                inst.xlorie_bin.clone(),
                inst.xlorie_params,
            )
        };
        if has_xkb || Self::find_guest_xkb_dir(leader_pid).is_none() {
            return Ok(false);
        }
        let (Some(stored_bin), Some((w, h, hz, dpi))) = (stored_bin, params) else {
            return Ok(false);
        };
        let Some(xpid) = old_pid else {
            return Ok(false);
        };
        let resolved_bin = self
            .validate_trusted_helper_exe(Path::new(&stored_bin), "libaegis_xlorie.so")
            .or_else(|_| {
                self.native_lib_dir
                    .as_ref()
                    .ok_or_else(|| "native_lib_dir unavailable".to_string())
                    .and_then(|d| {
                        self.validate_trusted_helper_exe(
                            &d.join("libaegis_xlorie.so"),
                            "libaegis_xlorie.so",
                        )
                    })
            })?;
        if xpid > 1 {
            terminate_pid_bounded(xpid, 500);
        }
        let _ = std::fs::remove_file(format!("{host_socket_dir}/X11-unix/X0"));
        let _ = std::fs::remove_file(format!("{host_socket_dir}/.X0-lock"));
        self.spawn_xlorie_for_instance(
            id,
            &resolved_bin,
            &host_socket_dir,
            leader_pid,
            w,
            h,
            hz,
            dpi,
        )?;
        // Brief poll (<= 1.2s) for new X0 socket to become ready before launching DE
        let x0 = format!("{host_socket_dir}/X11-unix/X0");
        for _ in 0..24 {
            if Path::new(&x0).exists() {
                break;
            }
            thread::sleep(Duration::from_millis(50));
        }
        Ok(true)
    }

    pub fn stop_presenter(&self, id: u32) -> Result<(), String> {
        self.external_input.release_if_instance(id);
        let old_pid = {
            let mut guard = lock_or_recover(&self.instances);
            guard.get_mut(&id).and_then(|i| i.presenter_pid.take())
        };
        if let Some(ppid) = old_pid {
            terminate_pid_bounded(ppid, 500);
        }
        Ok(())
    }
}

/// Spawn upstream `virgl_test_server` (`libaegis_virgl.so`) in its own session/process group.
pub(super) fn spawn_virgl_server(virgl_bin: &str, virgl_sock: &str) -> Result<i32, String> {
    if !Path::new(virgl_bin).exists() {
        return Err(format!("virgl binary missing: {virgl_bin}"));
    }
    let bin_c = to_cstr(virgl_bin, "virgl_bin")?;
    let arg_sock = c"--socket-path";
    let arg_sock_val = to_cstr(virgl_sock, "virgl_sock")?;
    let arg_surf = c"--use-egl-surfaceless";
    let arg_gles = c"--use-gles";

    let orig_ppid = std::process::id() as libc::pid_t;
    // SAFETY: The child branch invokes only async-signal-safe syscalls on pre-allocated CStrings
    // and terminates via `execv`/`_exit` without allocating or acquiring locks.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork for virgl_test_server failed".into());
    }
    if pid == 0 {
        let _ = setsid();
        let _ = prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL as _, 0, 0, 0);
        // SAFETY: Post-fork child checks parent liveness, redirects stdio to `/dev/null` without
        // `OwnedFd` (which could double-close across `close_fds_from(3)`), then invokes `execv`
        // with NUL-terminated pointers valid for the call and exits via `_exit(127)` on failure.
        unsafe {
            if libc::getppid() != orig_ppid {
                libc::_exit(1);
            }
            set_non_dumpable();
            let devnull = libc::open(c"/dev/null".as_ptr(), libc::O_RDWR);
            if devnull >= 0 {
                let _ = dup2_raw(devnull, 0);
                let _ = dup2_raw(devnull, 1);
                if devnull > 2 {
                    libc::close(devnull);
                }
            }
            close_fds_from(3);
            let argv = [
                bin_c.as_ptr(),
                arg_sock.as_ptr(),
                arg_sock_val.as_ptr(),
                arg_surf.as_ptr(),
                arg_gles.as_ptr(),
                std::ptr::null(),
            ];
            libc::execv(bin_c.as_ptr(), argv.as_ptr());
            libc::_exit(127);
        }
    }

    for _ in 0..30 {
        if Path::new(virgl_sock).exists() {
            return Ok(pid);
        }
        if matches!(waitpid_status(pid, libc::WNOHANG), Ok((done, _)) if done == pid) {
            return Err("virgl_test_server exited immediately".into());
        }
        thread::sleep(Duration::from_millis(50));
    }
    Ok(pid)
}

pub(super) fn select_effective_gpu_mode(
    is_oci: bool,
    requested: GpuMode,
    has_kgsl: bool,
    has_virgl: bool,
    has_valid_linux_driver_icd: bool,
) -> GpuMode {
    if is_oci {
        return GpuMode::Track3Software;
    }
    match requested {
        GpuMode::Track3Software => GpuMode::Track3Software,
        GpuMode::Auto => {
            if has_kgsl && has_valid_linux_driver_icd {
                GpuMode::Track1AdrenoTurnip
            } else if has_virgl {
                GpuMode::Track2VirglVenus
            } else {
                GpuMode::Track3Software
            }
        }
        GpuMode::Track1AdrenoTurnip => {
            if has_kgsl {
                GpuMode::Track1AdrenoTurnip
            } else if has_virgl {
                GpuMode::Track2VirglVenus
            } else {
                GpuMode::Track3Software
            }
        }
        GpuMode::Track2VirglVenus => {
            if has_virgl {
                GpuMode::Track2VirglVenus
            } else {
                GpuMode::Track3Software
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gpu_mode_selection_requires_valid_linux_driver_for_auto_track1() {
        // Auto + KGSL without valid Linux driver overlay -> falls through to Track 2 VirGL
        assert_eq!(
            select_effective_gpu_mode(false, GpuMode::Auto, true, true, false),
            GpuMode::Track2VirglVenus
        );
        // Auto + KGSL with valid Linux driver overlay -> selects Track 1 Turnip
        assert_eq!(
            select_effective_gpu_mode(false, GpuMode::Auto, true, true, true),
            GpuMode::Track1AdrenoTurnip
        );
        // Explicit Track 1 + KGSL without host overlay -> preserves power-user in-guest Turnip
        assert_eq!(
            select_effective_gpu_mode(false, GpuMode::Track1AdrenoTurnip, true, true, false),
            GpuMode::Track1AdrenoTurnip
        );
        // Explicit Track 1 without KGSL -> falls back to Track 2 VirGL
        assert_eq!(
            select_effective_gpu_mode(false, GpuMode::Track1AdrenoTurnip, false, true, true),
            GpuMode::Track2VirglVenus
        );
        // OCI containers always stay on Track 3 Software
        assert_eq!(
            select_effective_gpu_mode(true, GpuMode::Auto, true, true, true),
            GpuMode::Track3Software
        );
        assert_eq!(
            select_effective_gpu_mode(true, GpuMode::Track1AdrenoTurnip, true, true, true),
            GpuMode::Track3Software
        );
    }
}
