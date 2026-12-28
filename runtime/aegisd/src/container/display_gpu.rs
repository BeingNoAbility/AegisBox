//! Display presenter (`libaegis_presenter.so`), standalone headless `Xlorie` (`libaegis_xlorie.so`),
//! and Track 2 `virgl_test_server` (`libaegis_virgl.so`) lifecycle helpers inside `helpers_<id>`.

use aegis_proto::GpuMode;
use std::ffi::CString;
use std::io::Write;
use std::path::Path;
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::caps::{close_fds_from, set_non_dumpable};
use crate::unix_util::terminate_pid_bounded;

use super::ContainerRuntime;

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
    ) -> Result<i32, String> {
        let hz = refresh_hz.clamp(30, 240);
        let canon_presenter = self.validate_presenter_bin(presenter_bin)?;

        let (host_socket_dir, lane_a_uid, leader_pid, existing_xlorie, old_presenter_pid) = {
            let mut guard = self.instances.lock().unwrap();
            let inst = guard
                .get_mut(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            let old_pid = inst.presenter_pid.take();
            (
                inst.host_socket_dir.clone(),
                inst.lane_a_uid,
                inst.leader_pid,
                inst.xlorie_pid,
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

        if let Some(inst) = self.instances.lock().unwrap().get_mut(&id) {
            inst.presenter_pid = Some(ppid);
        }

        let rt_reap = Arc::clone(self);
        let _ = thread::Builder::new()
            .name(format!("reap-pres-{id}"))
            .spawn(move || {
                let _ = child.wait();
                if let Ok(mut guard) = rt_reap.instances.lock() {
                    if let Some(inst) = guard.get_mut(&id) {
                        if inst.presenter_pid == Some(ppid) {
                            inst.presenter_pid = None;
                        }
                    }
                }
            });

        // Ensure standalone headless GPLv3 Xlorie (`libaegis_xlorie.so`) is running for this instance!
        let xlorie_alive = existing_xlorie
            .map(|p| p > 1 && Path::new(&format!("/proc/{p}")).exists())
            .unwrap_or(false);
        if !xlorie_alive && !test_pattern {
            let xlorie_bin_opt = canon_presenter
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
                });
            if let Some(xlorie_bin) = xlorie_bin_opt {
                let mut xcmd = std::process::Command::new(&xlorie_bin);
                xcmd.args([
                    "--host-dir",
                    &host_socket_dir,
                    "--display",
                    ":0",
                    "--width",
                    &width.to_string(),
                    "--height",
                    &height.to_string(),
                    "--refresh-hz",
                    &hz.to_string(),
                ]);
                let guest_xkb = [
                    format!("/proc/{leader_pid}/root/usr/share/X11/xkb"),
                    format!("/proc/{leader_pid}/root/usr/share/xkeyboard-config-2"),
                ]
                .into_iter()
                .find(|p| Path::new(p).is_dir());
                if let Some(ref xkb) = guest_xkb {
                    xcmd.args(["--xkb-dir", xkb]);
                }
                if let Ok(mut xchild) = xcmd
                    .stdin(std::process::Stdio::null())
                    .stdout(std::process::Stdio::null())
                    .stderr(std::process::Stdio::inherit())
                    .spawn()
                {
                    let xpid = xchild.id() as i32;
                    let _ = self.cgroups.attach_helper_pid(id, xpid);
                    if let Some(inst) = self.instances.lock().unwrap().get_mut(&id) {
                        inst.xlorie_pid = Some(xpid);
                    }
                    let rt_x = Arc::clone(self);
                    let _ = thread::Builder::new()
                        .name(format!("reap-xlorie-{id}"))
                        .spawn(move || {
                            let _ = xchild.wait();
                            if let Ok(mut guard) = rt_x.instances.lock() {
                                if let Some(inst) = guard.get_mut(&id) {
                                    if inst.xlorie_pid == Some(xpid) {
                                        inst.xlorie_pid = None;
                                    }
                                }
                            }
                        });
                }
            }
        }
        Ok(ppid)
    }

    pub fn stop_presenter(&self, id: u32) -> Result<(), String> {
        let old_pid = {
            let mut guard = self.instances.lock().unwrap();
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
    let bin_c = CString::new(virgl_bin).map_err(|e| e.to_string())?;
    let arg_sock = CString::new("--socket-path").unwrap();
    let arg_sock_val = CString::new(virgl_sock).map_err(|e| e.to_string())?;
    let arg_surf = CString::new("--use-egl-surfaceless").unwrap();
    let arg_gles = CString::new("--use-gles").unwrap();

    let orig_ppid = unsafe { libc::getpid() };
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork for virgl_test_server failed".into());
    }
    if pid == 0 {
        unsafe {
            let _ = libc::setsid();
            let _ = libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0);
            if libc::getppid() != orig_ppid {
                libc::_exit(1);
            }
            set_non_dumpable();
            let devnull = libc::open(b"/dev/null\0".as_ptr() as *const libc::c_char, libc::O_RDWR);
            if devnull >= 0 {
                let _ = libc::dup2(devnull, 0);
                let _ = libc::dup2(devnull, 1);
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
        let mut st: libc::c_int = 0;
        let done = unsafe { libc::waitpid(pid, &mut st, libc::WNOHANG) };
        if done == pid {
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
) -> GpuMode {
    if is_oci {
        return GpuMode::Track3Software;
    }
    match requested {
        GpuMode::Track3Software => GpuMode::Track3Software,
        GpuMode::Track1AdrenoTurnip | GpuMode::Auto => {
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
