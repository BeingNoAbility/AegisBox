//! Display presenter (`libaegis_presenter.so`), standalone headless `Xlorie` (`libaegis_xlorie.so`),
//! and Track 2 `virgl_test_server` (`libaegis_virgl.so`) lifecycle helpers inside `helpers_<id>`.

use aegis_proto::GpuMode;
use std::fs;
use std::io::{Read, Write};
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd};
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::caps::{close_fds_from, set_non_dumpable};
use crate::sys::{
    dup2_raw, fstatat_nofollow, kill, lock_or_recover, open_cloexec, openat_cloexec, prctl, setsid,
    to_cstr, waitpid_status,
};
use crate::unix_util::{reap_pid_blocking, terminate_pid_bounded};

use super::ContainerRuntime;

const MIN_DISPLAY_WIDTH: u32 = 640;
const MAX_DISPLAY_WIDTH: u32 = 3840;
const MIN_DISPLAY_HEIGHT: u32 = 360;
const MAX_DISPLAY_HEIGHT: u32 = 2560;
const MAX_DISPLAY_PIXELS: u64 = 8_300_000;

const VCMD_CREATE_RENDERER: u32 = 8;
const VCMD_GET_CAPS2: u32 = 9;
const VTEST_CAPSET_VIRGL2: u32 = 2;
const VTEST_CANARY_NAME: &[u8] = b"aegis-canary";
// Cold GPU driver dlopen + eglInitialize + virgl_renderer_init takes ~235-600ms on real SoCs/AVDs,
// whereas genuine EGL init failure closes the socket (EOF) in <20ms; 1500ms avoids false downgrades
// while still catching hung GPU drivers quickly.
const VTEST_CANARY_TIMEOUT: Duration = Duration::from_millis(1500);
const VTEST_MAX_CAPS_BYTES: usize = 16 * 1024;
const MAX_VIRGL_RESPAWNS: u32 = 2;

pub(super) struct VirglReaperConfig {
    pub(super) id: u32,
    pub(super) inst_gen: u64,
    pub(super) initial_pid: i32,
    pub(super) virgl_bin: String,
    pub(super) virgl_sock: String,
    pub(super) virgl_stop: Arc<AtomicBool>,
}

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
            "--display-sock", display_sock_path,
            "--host-dir", &host_socket_dir,
            "--app-uid", &self.expected_app_uid.to_string(),
            "--lane-a-uid", &lane_a_uid.to_string(),
            "--width", &width.to_string(),
            "--height", &height.to_string(),
            "--refresh-hz", &hz.to_string(),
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
            "--host-dir", host_socket_dir,
            "--display", ":0",
            "--width", &width.to_string(),
            "--height", &height.to_string(),
            "--refresh-hz", &hz.to_string(),
            "--dpi", &clamped_dpi.to_string(),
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
        let _ = fs::remove_file(format!("{host_socket_dir}/X11-unix/X0"));
        let _ = fs::remove_file(format!("{host_socket_dir}/.X0-lock"));
        self.spawn_xlorie_for_instance(id, &resolved_bin, &host_socket_dir, leader_pid, w, h, hz, dpi)?;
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

    pub(super) fn try_start_virgl_for_instance(
        &self,
        inst_id: u32,
        virgl_bin: Option<&Path>,
        host_socket_dir: &str,
    ) -> Option<i32> {
        let vbin = virgl_bin?;
        let virgl_sock = format!("{host_socket_dir}/virgl.sock");
        let _ = fs::remove_file(&virgl_sock);
        match spawn_virgl_server(&vbin.to_string_lossy(), &virgl_sock) {
            Ok(vp) => {
                if let Err(e) = self.cgroups.attach_helper_pid(inst_id, vp) {
                    eprintln!(
                        "[aegisd] warning: attach virgl pid {vp} to helpers cgroup failed: {e}"
                    );
                }
                Some(vp)
            }
            Err(e) => {
                eprintln!("[aegisd] Track 2 virgl_test_server warning: {e}");
                None
            }
        }
    }

    pub(super) fn fallback_auto_track1_missing_vulkan_loader(
        &self,
        inst_id: u32,
        leader_pid: i32,
        virgl_bin: Option<&Path>,
        host_socket_dir: &str,
    ) -> (GpuMode, Option<i32>) {
        eprintln!(
            "[aegisd] GUEST_VULKAN_LOADER_MISSING (Auto mode): libvulkan.so.1 absent in guest rootfs; falling back from Track 1 Turnip to Track 2 VirGL (install libvulkan1 / vulkan-loader for Turnip)."
        );
        if let Some(vp) = self.try_start_virgl_for_instance(inst_id, virgl_bin, host_socket_dir) {
            if let Err(e) = create_guest_virgl_compat_symlink(leader_pid) {
                eprintln!(
                    "[aegisd] warning: create /tmp/.virgl_test compat symlink for inst_{inst_id} failed: {e}"
                );
            }
            (GpuMode::Track2VirglVenus, Some(vp))
        } else {
            (GpuMode::Track3Software, None)
        }
    }

    /// Spawn a zero-polling crash reaper for `virgl_test_server` blocking on `waitpid(pid, 0)`.
    /// Allows up to `MAX_VIRGL_RESPAWNS` (2) canary-verified respawns before downgrading to Track 3.
    pub(super) fn spawn_virgl_reaper(self: &Arc<Self>, cfg: VirglReaperConfig) {
        let rt = Arc::clone(self);
        let _ = thread::Builder::new()
            .name(format!("reap-virgl-{}", cfg.id))
            .spawn(move || rt.run_virgl_reaper_loop(cfg));
    }

    fn run_virgl_reaper_loop(&self, cfg: VirglReaperConfig) {
        let mut cur_pid = cfg.initial_pid;
        let mut respawns = 0u32;
        loop {
            while let Err(e) = waitpid_status(cur_pid, 0) {
                if e.kind() != std::io::ErrorKind::Interrupted {
                    break;
                }
            }
            if cfg.virgl_stop.load(Ordering::SeqCst)
                || !lock_or_recover(&self.instances)
                    .get(&cfg.id)
                    .is_some_and(|i| i.gen == cfg.inst_gen && i.virgl_pid == Some(cur_pid))
            {
                break;
            }
            let _ = fs::remove_file(&cfg.virgl_sock);

            if respawns < MAX_VIRGL_RESPAWNS {
                respawns += 1;
                eprintln!(
                    "[aegisd] Track 2 VirGL (pid={cur_pid}) crashed on inst_{}; respawn attempt {respawns}/{MAX_VIRGL_RESPAWNS}",
                    cfg.id
                );
                match spawn_virgl_server(&cfg.virgl_bin, &cfg.virgl_sock) {
                    Ok(new_vp) => {
                        if self.commit_virgl_respawn(&cfg, new_vp) {
                            cur_pid = new_vp;
                            continue;
                        }
                        kill_and_reap_virgl_pid(new_vp);
                        break;
                    }
                    Err(e) => eprintln!(
                        "[aegisd] Track 2 VirGL respawn {respawns}/{MAX_VIRGL_RESPAWNS} failed on inst_{}: {e}",
                        cfg.id
                    ),
                }
            }

            if !cfg.virgl_stop.load(Ordering::SeqCst) {
                let mut guard = lock_or_recover(&self.instances);
                if let Some(inst) = guard.get_mut(&cfg.id).filter(|i| i.gen == cfg.inst_gen) {
                    inst.virgl_pid = None;
                    inst.gpu_mode_active = GpuMode::Track3Software;
                    drop(guard);
                    let _ = fs::remove_file(&cfg.virgl_sock);
                    eprintln!(
                        "[aegisd] Track 2 VirGL crashed/unavailable -> downgraded inst_{} to Track3Software",
                        cfg.id
                    );
                }
            }
            break;
        }
    }

    fn commit_virgl_respawn(&self, cfg: &VirglReaperConfig, new_vp: i32) -> bool {
        if cfg.virgl_stop.load(Ordering::SeqCst) {
            return false;
        }
        let _ = self.cgroups.attach_helper_pid(cfg.id, new_vp);
        let mut guard = lock_or_recover(&self.instances);
        if cfg.virgl_stop.load(Ordering::SeqCst) {
            return false;
        }
        if let Some(inst) = guard.get_mut(&cfg.id).filter(|i| i.gen == cfg.inst_gen) {
            inst.virgl_pid = Some(new_vp);
            return true;
        }
        false
    }
}

fn kill_and_reap_virgl_pid(pid: i32) {
    if pid > 1 {
        let _ = kill(-pid, libc::SIGKILL);
        let _ = kill(pid, libc::SIGKILL);
        reap_pid_blocking(pid);
    }
}

/// Exercise `virgl_test_server`'s forked EGL initialization via a bounded (`<= 1.5s`) vtest handshake.
pub(super) fn probe_virgl_vtest_canary(virgl_sock: &str) -> Result<(), String> {
    // Brief retry handles the micro-window between bind() and listen() on virgl_test_server.
    let mut stream = None;
    for attempt in 0..5 {
        match UnixStream::connect(virgl_sock) {
            Ok(s) => {
                stream = Some(s);
                break;
            }
            Err(e) if e.kind() == std::io::ErrorKind::ConnectionRefused && attempt < 4 => {
                thread::sleep(Duration::from_millis(10));
            }
            Err(e) => return Err(format!("connect {virgl_sock} failed: {e}")),
        }
    }
    let Some(mut stream) = stream else {
        return Err(format!("connect {virgl_sock} failed: connection refused"));
    };
    stream
        .set_read_timeout(Some(VTEST_CANARY_TIMEOUT))
        .map_err(|e| format!("set_read_timeout: {e}"))?;
    stream
        .set_write_timeout(Some(VTEST_CANARY_TIMEOUT))
        .map_err(|e| format!("set_write_timeout: {e}"))?;

    // Frame 1: VCMD_CREATE_RENDERER (8) + "aegis-canary"; Frame 2: VCMD_GET_CAPS2 (9).
    // Forked vtest worker runs `virgl_egl_init()` before dispatching commands.
    let mut req = Vec::with_capacity(16 + VTEST_CANARY_NAME.len());
    req.extend_from_slice(&(VTEST_CANARY_NAME.len() as u32).to_ne_bytes());
    req.extend_from_slice(&VCMD_CREATE_RENDERER.to_ne_bytes());
    req.extend_from_slice(VTEST_CANARY_NAME);
    req.extend_from_slice(&0u32.to_ne_bytes());
    req.extend_from_slice(&VCMD_GET_CAPS2.to_ne_bytes());
    stream
        .write_all(&req)
        .map_err(|e| format!("write vtest canary: {e}"))?;

    // `vtest_send_caps2` returns hdr[0] = max_size + 1, hdr[1] = 2 (capset v2), then `max_size` B.
    let mut hdr = [0u8; 8];
    stream
        .read_exact(&mut hdr)
        .map_err(|e| format!("read vtest caps2 hdr: {e}"))?;
    let len_plus_one = u32::from_ne_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
    let tag = u32::from_ne_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]);
    if tag != VTEST_CAPSET_VIRGL2 {
        return Err(format!("bad vtest caps2 tag {tag} (expected {VTEST_CAPSET_VIRGL2})"));
    }
    let payload_len = len_plus_one.saturating_sub(1) as usize;
    if len_plus_one <= 1 || payload_len > VTEST_MAX_CAPS_BYTES {
        return Err(format!(
            "bad vtest caps2 payload len {payload_len} (max {VTEST_MAX_CAPS_BYTES})"
        ));
    }
    let mut caps = vec![0u8; payload_len];
    stream
        .read_exact(&mut caps)
        .map_err(|e| format!("read vtest caps2 payload ({payload_len} B): {e}"))?;
    let _ = stream.shutdown(std::net::Shutdown::Both);
    Ok(())
}

/// Safely create `/proc/{leader_pid}/root/tmp/.virgl_test -> /run/aegis/host/virgl.sock`
/// using `openat(..., O_NOFOLLOW)` + `unlinkat` + `symlinkat` without following symlinks at `/tmp`.
pub(super) fn create_guest_virgl_compat_symlink(leader_pid: i32) -> Result<(), String> {
    let root_path = format!("/proc/{leader_pid}/root");
    let root_c = to_cstr(&root_path, "leader_root")?;
    let root_fd = open_cloexec(&root_c, libc::O_RDONLY | libc::O_DIRECTORY, 0)
        .map_err(|e| format!("open {root_path} failed: {e}"))?;
    ensure_virgl_compat_symlink_in_root_fd(root_fd.as_fd())
}

fn ensure_virgl_compat_symlink_in_root_fd(root_fd: BorrowedFd<'_>) -> Result<(), String> {
    let tmp_fd = openat_cloexec(
        root_fd,
        c"tmp",
        libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
        0,
    )
    .map_err(|e| format!("openat(tmp, O_NOFOLLOW) failed: {e}"))?;

    match fstatat_nofollow(tmp_fd.as_fd(), c".virgl_test") {
        Ok(st) if (st.st_mode & libc::S_IFMT) == libc::S_IFDIR => {
            return Err("/tmp/.virgl_test exists and is a directory".into());
        }
        Ok(_) => {
            // SAFETY: `tmp_fd` is a valid open directory FD and `c".virgl_test"` is a
            // NUL-terminated C string; `flags = 0` removes only non-directory entries.
            if unsafe { libc::unlinkat(tmp_fd.as_raw_fd(), c".virgl_test".as_ptr(), 0) } != 0 {
                let err = std::io::Error::last_os_error();
                if err.kind() != std::io::ErrorKind::NotFound {
                    return Err(format!("unlinkat(.virgl_test) failed: {err}"));
                }
            }
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(e) => return Err(format!("fstatat(.virgl_test) failed: {e}")),
    }

    // SAFETY: `tmp_fd` is a valid open directory FD and both target and linkpath are
    // valid NUL-terminated C strings.
    let rc = unsafe {
        libc::symlinkat(
            c"/run/aegis/host/virgl.sock".as_ptr(),
            tmp_fd.as_raw_fd(),
            c".virgl_test".as_ptr(),
        )
    };
    if rc != 0 {
        return Err(format!("symlinkat(/tmp/.virgl_test): {}", std::io::Error::last_os_error()));
    }
    Ok(())
}

/// Spawn upstream `virgl_test_server` (`libaegis_virgl.so`) in its own session/process group
/// and verify live EGL initialization via `probe_virgl_vtest_canary` before returning `Ok(pid)`.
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

    let exited = |p: i32| matches!(waitpid_status(p, libc::WNOHANG), Ok((d, _)) if d == p);
    let mut sock_ready = false;
    for _ in 0..30 {
        if Path::new(virgl_sock).exists() {
            sock_ready = true;
            break;
        }
        if exited(pid) {
            let _ = fs::remove_file(virgl_sock);
            return Err("VIRGL_EGL_CANARY_FAILED: virgl_test_server exited immediately".into());
        }
        thread::sleep(Duration::from_millis(50));
    }
    if !sock_ready {
        kill_and_reap_virgl_pid(pid);
        let _ = fs::remove_file(virgl_sock);
        return Err("VIRGL_EGL_CANARY_FAILED: virgl.sock did not appear".into());
    }
    if let Err(msg) = probe_virgl_vtest_canary(virgl_sock) {
        if !exited(pid) {
            kill_and_reap_virgl_pid(pid);
        }
        let _ = fs::remove_file(virgl_sock);
        return Err(format!("VIRGL_EGL_CANARY_FAILED: {msg}"));
    }
    if exited(pid) {
        let _ = fs::remove_file(virgl_sock);
        return Err("VIRGL_EGL_CANARY_FAILED: virgl_test_server exited after canary".into());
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

    #[test]
    fn virgl_vtest_canary_validates_framing_and_roundtrip_against_mock_listener() {
        use std::os::unix::net::UnixListener;

        let dir = std::env::temp_dir().join(format!("aegis_vtest_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        // 1. Valid mock server verifies VCMD_CREATE_RENDERER + VCMD_GET_CAPS2 wire bytes
        let sock_ok = dir.join("ok.sock");
        let l_ok = UnixListener::bind(&sock_ok).unwrap();
        let t_ok = thread::spawn(move || {
            let (mut conn, _) = l_ok.accept().unwrap();
            let mut req = [0u8; 28];
            conn.read_exact(&mut req).unwrap();
            assert_eq!(u32::from_ne_bytes([req[0], req[1], req[2], req[3]]), 12);
            assert_eq!(u32::from_ne_bytes([req[4], req[5], req[6], req[7]]), VCMD_CREATE_RENDERER);
            assert_eq!(&req[8..20], VTEST_CANARY_NAME);
            assert_eq!(u32::from_ne_bytes([req[20], req[21], req[22], req[23]]), 0);
            assert_eq!(u32::from_ne_bytes([req[24], req[25], req[26], req[27]]), VCMD_GET_CAPS2);

            let mut resp = Vec::with_capacity(8 + 128);
            resp.extend_from_slice(&129u32.to_ne_bytes());
            resp.extend_from_slice(&VTEST_CAPSET_VIRGL2.to_ne_bytes());
            resp.extend_from_slice(&[0xA5u8; 128]);
            conn.write_all(&resp).unwrap();
        });
        assert!(probe_virgl_vtest_canary(&sock_ok.to_string_lossy()).is_ok());
        t_ok.join().unwrap();

        // 2. Immediate EOF (worker aborted in virgl_egl_init) -> Err
        let sock_eof = dir.join("eof.sock");
        let l_eof = UnixListener::bind(&sock_eof).unwrap();
        let t_eof = thread::spawn(move || drop(l_eof.accept().unwrap()));
        assert!(probe_virgl_vtest_canary(&sock_eof.to_string_lossy()).is_err());
        t_eof.join().unwrap();

        // 3. Wrong tag / zero / oversized caps length -> Err
        for (tag, len_p1) in [
            (99u32, 65u32),
            (VTEST_CAPSET_VIRGL2, 0u32),
            (VTEST_CAPSET_VIRGL2, 1u32),
            (VTEST_CAPSET_VIRGL2, (VTEST_MAX_CAPS_BYTES as u32) + 2),
        ] {
            let sock = dir.join(format!("bad_{tag}_{len_p1}.sock"));
            let l = UnixListener::bind(&sock).unwrap();
            let t = thread::spawn(move || {
                let (mut conn, _) = l.accept().unwrap();
                let mut req = [0u8; 28];
                let _ = conn.read_exact(&mut req);
                let mut hdr = [0u8; 8];
                hdr[0..4].copy_from_slice(&len_p1.to_ne_bytes());
                hdr[4..8].copy_from_slice(&tag.to_ne_bytes());
                let _ = conn.write_all(&hdr);
            });
            assert!(probe_virgl_vtest_canary(&sock.to_string_lossy()).is_err());
            t.join().unwrap();
        }
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn ensure_virgl_compat_symlink_replaces_stale_and_rejects_symlinks_and_dirs() {
        let dir = std::env::temp_dir().join(format!("aegis_vsym_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let root_ok = dir.join("root_ok");
        fs::create_dir_all(root_ok.join("tmp")).unwrap();
        fs::write(root_ok.join("tmp/.virgl_test"), b"stale").unwrap();
        let root_c = to_cstr(&root_ok.to_string_lossy(), "root_ok").unwrap();
        let root_fd = open_cloexec(&root_c, libc::O_RDONLY | libc::O_DIRECTORY, 0).unwrap();
        assert!(ensure_virgl_compat_symlink_in_root_fd(root_fd.as_fd()).is_ok());
        assert_eq!(
            fs::read_link(root_ok.join("tmp/.virgl_test")).unwrap(),
            Path::new("/run/aegis/host/virgl.sock")
        );

        let _ = fs::remove_file(root_ok.join("tmp/.virgl_test"));
        fs::create_dir(root_ok.join("tmp/.virgl_test")).unwrap();
        assert!(ensure_virgl_compat_symlink_in_root_fd(root_fd.as_fd()).is_err());

        let (root_sym, outside) = (dir.join("root_sym"), dir.join("outside"));
        fs::create_dir_all(&root_sym).unwrap();
        fs::create_dir_all(&outside).unwrap();
        std::os::unix::fs::symlink(&outside, root_sym.join("tmp")).unwrap();
        let sym_c = to_cstr(&root_sym.to_string_lossy(), "root_sym").unwrap();
        let sym_fd = open_cloexec(&sym_c, libc::O_RDONLY | libc::O_DIRECTORY, 0).unwrap();
        assert!(ensure_virgl_compat_symlink_in_root_fd(sym_fd.as_fd()).is_err());
        assert!(!outside.join(".virgl_test").exists());
        let _ = fs::remove_dir_all(&dir);
    }
}
