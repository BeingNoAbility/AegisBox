//! Container command execution (`exec_command`, `spawn_in_container`, `PreparedExec`),
//! pre-fork CString preparation, and hardened SAF Exchange file copy (`copy_exchange_file`).

use aegis_proto::locale::{normalize_guest_locale, resolve_guest_locale_in_root, DEFAULT_LOCALE};
use aegis_proto::{ExecResult, GpuMode, OciNetworkMode, SecurityTier};
use std::collections::HashMap;
use std::ffi::CString;
use std::fs;
use std::io::{Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{FromRawFd, RawFd};
use std::path::PathBuf;
use std::thread;

use crate::caps::drop_to_lane_a;
use crate::oci_net::rewrite_proxy_url_for_netns;
use crate::seccomp::serve_seccomp_notif;
use crate::unix_util::{recv_single_fd, volatile_zeroize_bytes, zeroize_string};

use super::exec_child::{exec_child_in_container, spawn_via_l3_anchor};
use super::mounts::{collect_host_uid0_pids, enter_ns};
use super::{ContainerRuntime, SpawnHandle};

/// Pre-allocated CStrings constructed BEFORE `fork()` to avoid post-fork heap allocation risk in multi-threaded aegisd.
pub(super) struct PreparedExec {
    pub(super) cwd_c: CString,
    pub(super) root_c: CString,
    pub(super) c_args: Vec<CString>,
    pub(super) c_envs: Vec<CString>,
    pub(super) candidates: Vec<CString>,
}

impl Drop for PreparedExec {
    fn drop(&mut self) {
        for cs in self.c_envs.drain(..) {
            let mut bytes = cs.into_bytes_with_nul();
            volatile_zeroize_bytes(&mut bytes);
        }
    }
}

pub(super) fn prepare_exec(
    argv: &[String],
    cwd: &str,
    extra_env: &[String],
    lane_b: bool,
    lane_a_uid: u32,
) -> Result<PreparedExec, String> {
    if argv.is_empty() || argv[0].is_empty() {
        return Err("empty argv".into());
    }
    let cwd_c = CString::new(cwd).unwrap_or_else(|_| CString::new("/").unwrap());
    let root_c = CString::new("/").unwrap();

    let mut env_order: Vec<String> = Vec::new();
    let mut env_map: HashMap<String, String> = HashMap::new();
    let mut insert_env = |entry: String| {
        if let Some((k, v)) = entry.split_once('=') {
            if !env_map.contains_key(k) {
                env_order.push(k.to_string());
            }
            env_map.insert(k.to_string(), v.to_string());
        }
    };
    insert_env(
        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/run/aegis/bin".into(),
    );
    insert_env(format!(
        "HOME={}",
        if lane_b { "/root" } else { "/home/aegis" }
    ));
    insert_env(format!("USER={}", if lane_b { "root" } else { "aegis" }));
    insert_env(format!("AEGIS_LANE={}", if lane_b { "B" } else { "A" }));
    insert_env(format!("AEGIS_UID={}", if lane_b { 0 } else { lane_a_uid }));
    insert_env("LANG=C.UTF-8".into());
    for e in extra_env {
        if let Some((k, _)) = e.split_once('=') {
            // Protect hardcoded Lane B secure_path & identity vars from override!
            if lane_b && matches!(k, "PATH" | "HOME" | "USER" | "AEGIS_LANE" | "AEGIS_UID") {
                continue;
            }
            if !e.is_empty() {
                insert_env(e.clone());
            }
        }
    }
    let env_list: Vec<String> = env_order
        .into_iter()
        .filter_map(|k| env_map.remove(&k).map(|v| format!("{k}={v}")))
        .collect();

    let c_args: Vec<CString> = argv
        .iter()
        .map(|s| CString::new(s.as_str()).unwrap_or_else(|_| CString::new("").unwrap()))
        .collect();
    let c_envs: Vec<CString> = env_list
        .iter()
        .map(|s| CString::new(s.as_str()).unwrap_or_else(|_| CString::new("").unwrap()))
        .collect();

    let cmd = &argv[0];
    let cand_strs: Vec<String> = if cmd.contains('/') {
        vec![cmd.clone()]
    } else {
        vec![
            format!("/usr/local/bin/{cmd}"),
            format!("/usr/bin/{cmd}"),
            format!("/bin/{cmd}"),
            format!("/usr/sbin/{cmd}"),
            format!("/sbin/{cmd}"),
            format!("/run/aegis/bin/{cmd}"),
        ]
    };
    let candidates: Vec<CString> = cand_strs
        .into_iter()
        .filter_map(|s| CString::new(s).ok())
        .collect();

    Ok(PreparedExec {
        cwd_c,
        root_c,
        c_args,
        c_envs,
        candidates,
    })
}

pub(super) fn do_execve_prepared(prep: &PreparedExec) -> Result<(), String> {
    unsafe {
        if libc::chdir(prep.cwd_c.as_ptr()) != 0 {
            let _ = libc::chdir(prep.root_c.as_ptr());
        }
    }

    let mut ptr_args: Vec<*const libc::c_char> = prep.c_args.iter().map(|s| s.as_ptr()).collect();
    ptr_args.push(std::ptr::null());

    let mut ptr_envs: Vec<*const libc::c_char> = prep.c_envs.iter().map(|s| s.as_ptr()).collect();
    ptr_envs.push(std::ptr::null());

    for prog_c in &prep.candidates {
        unsafe {
            if libc::access(prog_c.as_ptr(), libc::X_OK) == 0 {
                libc::execve(prog_c.as_ptr(), ptr_args.as_ptr(), ptr_envs.as_ptr());
            }
        }
    }
    for prog_c in &prep.candidates {
        unsafe {
            libc::execve(prog_c.as_ptr(), ptr_args.as_ptr(), ptr_envs.as_ptr());
        }
    }
    Err(format!(
        "command not found or exec failed ({}): {}",
        prep.c_args
            .first()
            .map(|c| c.to_string_lossy())
            .unwrap_or_default(),
        std::io::Error::last_os_error()
    ))
}

impl ContainerRuntime {
    /// Update requested Linux host locale (`"C.UTF-8"` or `"zh_CN.UTF-8"`) for a running desktop
    /// instance and re-probe the container rootfs immediately for subsequent spawns.
    pub fn update_instance_locale(
        &self,
        id: u32,
        raw_locale: Option<String>,
    ) -> Result<(), String> {
        let normalized: Option<&'static str> = match raw_locale.as_deref().map(str::trim) {
            None | Some("") => Some(DEFAULT_LOCALE),
            Some(s) => match normalize_guest_locale(Some(s)) {
                Some(valid) => Some(valid),
                None => return Err(format!("unsupported locale: {s}")),
            },
        };
        let (leader_pid, inst_gen) = {
            let guard = self.instances.lock().unwrap();
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.is_oci {
                return Err("locale override is not supported for OCI containers".into());
            }
            (inst.leader_pid, inst.gen)
        };
        let resolved = resolve_guest_locale_in_root(
            &PathBuf::from(format!("/proc/{leader_pid}/root")),
            normalized,
        );
        let mut guard = self.instances.lock().unwrap();
        let inst = guard
            .get_mut(&id)
            .filter(|i| i.gen == inst_gen)
            .ok_or_else(|| format!("instance {id} is not running"))?;
        inst.requested_locale = normalized.map(str::to_string);
        inst.guest_locale = resolved;
        Ok(())
    }

    /// Execute a command inside Lane A (UID 60000+id) or Lane B (UID 0) capturing stdout & stderr.
    pub fn exec_command(
        self: &std::sync::Arc<Self>,
        id: u32,
        lane_b: bool,
        argv: Vec<String>,
        cwd: Option<String>,
    ) -> Result<ExecResult, String> {
        if argv.is_empty() {
            return Err("empty argv".into());
        }
        let mut out_pipe = [0i32; 2];
        let mut err_pipe = [0i32; 2];
        let devnull_c = CString::new("/dev/null").unwrap();
        let devnull_fd = unsafe { libc::open(devnull_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
        if devnull_fd < 0
            || unsafe { libc::pipe2(out_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
            || unsafe { libc::pipe2(err_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
        {
            if devnull_fd >= 0 {
                unsafe {
                    libc::close(devnull_fd);
                }
            }
            return Err("pipe creation failed".into());
        }

        let spawn_res = self.spawn_in_container(
            id,
            lane_b,
            &argv,
            cwd.as_deref().unwrap_or("/"),
            &[],
            [devnull_fd, out_pipe[1], err_pipe[1]],
            false,
        );

        unsafe {
            libc::close(devnull_fd);
            libc::close(out_pipe[1]);
            libc::close(err_pipe[1]);
        }

        let handle = match spawn_res {
            Ok(h) => h,
            Err(e) => {
                unsafe {
                    libc::close(out_pipe[0]);
                    libc::close(err_pipe[0]);
                }
                return Err(e);
            }
        };

        let mut out_file = unsafe { fs::File::from_raw_fd(out_pipe[0]) };
        let mut err_file = unsafe { fs::File::from_raw_fd(err_pipe[0]) };

        let t_out = thread::spawn(move || {
            let mut v = Vec::new();
            let _ = out_file.read_to_end(&mut v);
            v
        });
        let t_err = thread::spawn(move || {
            let mut v = Vec::new();
            let _ = err_file.read_to_end(&mut v);
            v
        });

        let exit_code = handle.wait_exit_code();
        let stdout = String::from_utf8_lossy(&t_out.join().unwrap_or_default()).into_owned();
        let stderr = String::from_utf8_lossy(&t_err.join().unwrap_or_default()).into_owned();

        Ok(ExecResult {
            exit_code,
            stdout,
            stderr,
        })
    }

    /// Spawn a process inside Lane A or Lane B wired to the provided `[stdin, stdout, stderr]` FDs.
    pub fn spawn_in_container(
        self: &std::sync::Arc<Self>,
        id: u32,
        lane_b: bool,
        argv: &[String],
        cwd: &str,
        extra_env: &[String],
        stdio_fds: [RawFd; 3],
        set_ctty: bool,
    ) -> Result<SpawnHandle, String> {
        let (
            inst_gen,
            leader_pid,
            lane_a_uid,
            mem_active,
            anchor_fd,
            audio_token,
            gpu_mode,
            driver_icd,
            driver_has_dri_so,
            has_sysvshm_shim,
            proxy_url,
            guest_tz,
            requested_locale,
            mut guest_locale,
            pid_ns_active,
            is_oci,
            oci_uid_range,
            oci_target_uid,
            oci_target_gid,
            oci_net_isolated,
            oci_egress_port,
            oci_tun_active,
            mut oci_env,
            oci_ctl_enabled,
            mut oci_ctl_token,
        ) = {
            let guard = self.instances.lock().unwrap();
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.state == aegis_proto::InstanceState::Frozen {
                return Err(format!(
                    "INSTANCE_FROZEN: instance {id} is paused; resume it first"
                ));
            }
            (
                inst.gen,
                inst.leader_pid,
                inst.lane_a_uid,
                inst.mem_controller_active,
                inst.anchor_ctrl_fd.clone(),
                inst.audio_token.clone(),
                inst.gpu_mode_active,
                inst.driver_icd_in_container.clone(),
                inst.driver_has_dri_so,
                inst.has_sysvshm_shim,
                inst.proxy_url.clone(),
                inst.guest_tz.clone(),
                inst.requested_locale.clone(),
                inst.guest_locale,
                inst.pid_ns_active,
                inst.is_oci,
                inst.oci_uid_range,
                inst.oci_target_uid,
                inst.oci_target_gid,
                inst.oci_network_mode == Some(OciNetworkMode::IsolatedNetNs),
                inst.oci_net_bridge.as_ref().map(|b| b.egress_port),
                inst.oci_tun_active,
                inst.oci_env.clone(),
                inst.oci_ctl_enabled,
                inst.oci_ctl_token.clone(),
            )
        };

        if !is_oci && guest_locale.degraded && requested_locale.is_some() {
            let reprobed = resolve_guest_locale_in_root(
                &PathBuf::from(format!("/proc/{leader_pid}/root")),
                requested_locale.as_deref(),
            );
            if !reprobed.degraded {
                guest_locale = reprobed;
                if let Some(inst) = self
                    .instances
                    .lock()
                    .unwrap()
                    .get_mut(&id)
                    .filter(|i| i.gen == inst_gen)
                {
                    inst.guest_locale = reprobed;
                }
            }
        }

        let mut merged_env: Vec<String> = Vec::new();
        let effective_proxy = match (
            proxy_url.as_deref(),
            oci_net_isolated,
            oci_egress_port,
            oci_tun_active,
        ) {
            (_, true, _, true) => None,
            (Some(u), true, Some(eport), false) => rewrite_proxy_url_for_netns(u, eport),
            (Some(u), false, _, _) => {
                // Desktop Linux workloads (`!is_oci`) route through aegisd's kernel-UID-gated
                // passwordless 127.0.53.1:<port> bridge (fixing Firefox/Electron 407 loops and
                // keeping credentials out of /proc/*/environ). HostWithWarning OCI keeps 127.0.0.1
                // auth URL since its synthetic UID 200_008_000+ is outside desktop UID allowlist.
                if !is_oci {
                    self.vpn_bridge_url().or_else(|| Some(u.to_string()))
                } else {
                    Some(u.to_string())
                }
            }
            _ => None,
        };
        if is_oci {
            for kv in &oci_env {
                if effective_proxy.is_some() {
                    if let Some((k, _)) = kv.split_once('=') {
                        if matches!(
                            k.to_ascii_uppercase().as_str(),
                            "HTTP_PROXY" | "HTTPS_PROXY" | "ALL_PROXY" | "NO_PROXY"
                        ) {
                            continue;
                        }
                    }
                }
                merged_env.push(kv.clone());
            }
            for kv in &mut oci_env {
                zeroize_string(kv);
            }
            oci_env.clear();
            merged_env.push("AEGIS_OCI=1".into());
        }
        if let Some(ref tz) = guest_tz {
            let oci_has_tz = is_oci
                && merged_env
                    .iter()
                    .any(|kv| kv.split_once('=').map(|(k, _)| k == "TZ").unwrap_or(false));
            if !oci_has_tz {
                merged_env.push(format!("TZ={tz}"));
            }
        }
        if !is_oci {
            merged_env.push(format!("LANG={}", guest_locale.lang));
            if let Some(lang_chain) = guest_locale.language {
                merged_env.push(format!("LANGUAGE={lang_chain}"));
            }
            if let Some(mloc) = guest_locale.musl_locpath {
                merged_env.push(format!("MUSL_LOCPATH={mloc}"));
            }
        }
        merged_env.extend(extra_env.iter().cloned());
        if !is_oci {
            merged_env.push("DISPLAY=:0".into());
            merged_env.push("AEGIS_AUDIO_SOCK=/run/aegis/host/pulse.sock".into());
            merged_env.push("AEGIS_DMABUF_SOCK=/run/aegis/host/dmabuf.sock".into());
            merged_env.push("MOZ_DISABLE_VAAPI=1".into());
            if !lane_b {
                // Path-based D-Bus & PulseAudio sockets inside RAM tmpfs /run/user/<uid> (immune
                // to L3/Tier-2 LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET and shared cleanly between DE
                // and OpenPty!). Strictly isolated to Lane A; never leaked into Lane B (UID 0).
                merged_env.push(format!("XDG_RUNTIME_DIR=/run/user/{lane_a_uid}"));
                merged_env.push(format!(
                    "DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/{lane_a_uid}/bus"
                ));
                merged_env.push(format!(
                    "PULSE_SERVER=unix:/run/user/{lane_a_uid}/pulse/native"
                ));
                merged_env.push(format!(
                    "PULSE_CLIENTCONFIG=/run/user/{lane_a_uid}/pulse/client.conf"
                ));
                merged_env.push("XDG_SESSION_TYPE=x11".into());
                merged_env.push("GDK_BACKEND=x11".into());
                merged_env.push("QT_QPA_PLATFORM=xcb".into());
                merged_env.push("MOZ_ENABLE_WAYLAND=0".into());
                merged_env.push("SDL_VIDEODRIVER=x11".into());
                merged_env.push("SDL_VIDEO_DRIVER=x11".into());
                merged_env.push("CLUTTER_BACKEND=x11".into());
                merged_env.push("ELECTRON_OZONE_PLATFORM_HINT=x11".into());
                aegis_proto::desktop_env::append_desktop_compat_env(
                    &mut merged_env,
                    self.probe.has_user_ns,
                    self.probe.has_pid_ns,
                );
                if !self.probe.has_sysvipc
                    && has_sysvshm_shim
                    && !merged_env.iter().any(|kv| kv.starts_with("LD_PRELOAD="))
                {
                    merged_env.push("LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so".into());
                }
                if let Some(ref atok) = audio_token {
                    merged_env.push(format!("AEGIS_AUDIO_TOKEN={atok}"));
                }
            }
            if oci_ctl_enabled {
                if let Some(ref mut ctok) = oci_ctl_token {
                    merged_env.push("AEGIS_OCI_CTL_SOCK=/run/aegis/host/oci-ctl.sock".into());
                    merged_env.push(format!("AEGIS_OCI_CTL_TOKEN={ctok}"));
                    zeroize_string(ctok);
                }
            }
            if let Some(ref mut ctok) = oci_ctl_token {
                zeroize_string(ctok);
            }
        }
        merged_env.push(format!("AEGIS_PAGE_SIZE={}", self.probe.page_size));
        if let Some(ref purl) = effective_proxy {
            merged_env.push(format!("HTTP_PROXY={purl}"));
            merged_env.push(format!("HTTPS_PROXY={purl}"));
            merged_env.push(format!("ALL_PROXY={purl}"));
            merged_env.push(format!("http_proxy={purl}"));
            merged_env.push(format!("https_proxy={purl}"));
            merged_env.push(format!("all_proxy={purl}"));
            merged_env.push("NO_PROXY=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1".into());
            merged_env.push("no_proxy=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1".into());
        }
        if !self.probe.has_sysvipc {
            merged_env.push("AEGIS_SYSVSHM_SHIM=/run/aegis/bin/libaegis-sysvshm.so".into());
        }
        match gpu_mode {
            GpuMode::Track1AdrenoTurnip => {
                merged_env.push("AEGIS_GPU_TRACK=track1_adreno".into());
                merged_env.push("AEGIS_VULKAN_COMPUTE=1".into());
                merged_env.push("MESA_LOADER_DRIVER_OVERRIDE=zink".into());
                merged_env.push("GALLIUM_DRIVER=zink".into());
                merged_env.push("TU_DEBUG=noconform".into());
                if let Some(ref icd) = driver_icd {
                    merged_env.push(format!("VK_DRIVER_FILES={icd}"));
                    merged_env.push(format!("VK_ICD_FILENAMES={icd}"));
                }
                if driver_has_dri_so {
                    merged_env.push("LIBGL_DRIVERS_PATH=/run/aegis/drivers".into());
                }
            }
            GpuMode::Track2VirglVenus => {
                merged_env.push("AEGIS_GPU_TRACK=track2_virgl".into());
                merged_env.push("LIBGL_ALWAYS_SOFTWARE=1".into());
                merged_env.push("GALLIUM_DRIVER=virpipe".into());
                merged_env.push("VTEST_SOCKET_NAME=/run/aegis/host/virgl.sock".into());
                merged_env.push("MESA_GL_VERSION_OVERRIDE=4.3".into());
                merged_env.push("MESA_GLSL_VERSION_OVERRIDE=430".into());
                if let Some(ref icd) = driver_icd {
                    merged_env.push(format!("VK_DRIVER_FILES={icd}"));
                    merged_env.push(format!("VK_ICD_FILENAMES={icd}"));
                }
            }
            GpuMode::Track3Software | GpuMode::Auto => {
                merged_env.push("AEGIS_GPU_TRACK=track3_software".into());
                merged_env.push("LIBGL_ALWAYS_SOFTWARE=1".into());
                merged_env.push("GALLIUM_DRIVER=llvmpipe".into());
            }
        }

        let exec_uid = if is_oci && !lane_b && oci_target_uid != 0 {
            oci_target_uid
        } else {
            lane_a_uid
        };
        let exec_gid = if is_oci && !lane_b && oci_target_uid != 0 {
            oci_target_gid
        } else {
            lane_a_uid
        };

        let prepared = prepare_exec(argv, cwd, &merged_env, lane_b, exec_uid)?;

        if let Some(ctrl_lock) = anchor_fd {
            let ctrl_fd = *ctrl_lock.lock().unwrap();
            let res =
                spawn_via_l3_anchor(ctrl_fd, lane_b, argv, cwd, &merged_env, stdio_fds, set_ctty);
            for kv in &mut merged_env {
                zeroize_string(kv);
            }
            return res;
        }
        for kv in &mut merged_env {
            zeroize_string(kv);
        }

        let host_root_pids = if !pid_ns_active
            && lane_b
            && self.probe.security_tier == SecurityTier::L1Stock515
        {
            collect_host_uid0_pids(&self.cgroups.list_pids(id))
        } else {
            Vec::new()
        };

        let need_notif = !pid_ns_active
            && lane_b
            && (matches!(
                self.probe.security_tier,
                SecurityTier::L1Stock515 | SecurityTier::L2LandlockFs
            ) || oci_uid_range.is_some());
        let mut notif_pair = [-1i32; 2];
        if need_notif {
            if unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    notif_pair.as_mut_ptr(),
                )
            } != 0
            {
                return Err("socketpair for seccomp user_notif failed".into());
            }
        }

        let mut go_pipe = [0i32; 2];
        if unsafe { libc::pipe2(go_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            if notif_pair[0] >= 0 {
                unsafe {
                    libc::close(notif_pair[0]);
                    libc::close(notif_pair[1]);
                }
            }
            return Err("pipe2 go_pipe failed".into());
        }

        let pid = unsafe { libc::fork() };
        if pid < 0 {
            unsafe {
                libc::close(go_pipe[0]);
                libc::close(go_pipe[1]);
                if notif_pair[0] >= 0 {
                    libc::close(notif_pair[0]);
                    libc::close(notif_pair[1]);
                }
            }
            return Err("fork spawn_in_container failed".into());
        }

        if pid == 0 {
            unsafe {
                libc::close(go_pipe[1]);
                if notif_pair[0] >= 0 {
                    libc::close(notif_pair[0]);
                }
            }
            let mut b = [0u8; 1];
            let _ = unsafe { libc::read(go_pipe[0], b.as_mut_ptr() as *mut libc::c_void, 1) };
            unsafe {
                libc::close(go_pipe[0]);
            }

            let err = exec_child_in_container(
                &self.probe,
                leader_pid,
                exec_uid,
                exec_gid,
                lane_b,
                pid_ns_active,
                oci_uid_range,
                oci_net_isolated,
                &prepared,
                stdio_fds,
                set_ctty,
                &host_root_pids,
                if need_notif { Some(notif_pair[1]) } else { None },
            );
            let msg = format!("aegisd exec error: {err}\n");
            unsafe {
                let _ = libc::write(2, msg.as_ptr() as *const libc::c_void, msg.len());
                libc::_exit(126);
            }
        }

        unsafe {
            libc::close(go_pipe[0]);
            if notif_pair[1] >= 0 {
                libc::close(notif_pair[1]);
            }
        }

        if let Err(e) = self.cgroups.attach_pid(id, pid, !mem_active) {
            unsafe {
                let _ = libc::kill(pid, libc::SIGKILL);
                libc::close(go_pipe[1]);
                if notif_pair[0] >= 0 {
                    libc::close(notif_pair[0]);
                }
                let mut st: libc::c_int = 0;
                let _ = libc::waitpid(pid, &mut st, 0);
            }
            return Err(format!(
                "fail-closed: attach child pid {pid} to cgroup failed: {e}"
            ));
        }
        unsafe {
            let _ = libc::write(go_pipe[1], b"G".as_ptr() as *const libc::c_void, 1);
            libc::close(go_pipe[1]);
        }

        if need_notif {
            match recv_single_fd(notif_pair[0]) {
                Ok(notif_fd) => {
                    unsafe {
                        libc::close(notif_pair[0]);
                    }
                    let cg = std::sync::Arc::clone(&self.cgroups);
                    let _ = thread::Builder::new()
                        .name(format!("seccomp-ct-{id}"))
                        .spawn(move || serve_seccomp_notif(notif_fd, id, cg, oci_uid_range));
                }
                Err(_) => unsafe {
                    libc::close(notif_pair[0]);
                },
            }
        }

        Ok(SpawnHandle { pid, wait_fd: None })
    }

    /// Safely copy a single SAF-staged host file into running container's `/home/aegis/Exchange/<safe_name>`.
    /// Hardened against both host path traversal AND container symlink privilege escalation.
    pub fn copy_exchange_file(
        &self,
        id: u32,
        host_src_path: &str,
        guest_filename: &str,
    ) -> Result<String, String> {
        let (leader_pid, lane_a_uid) = {
            let guard = self.instances.lock().unwrap();
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.state == aegis_proto::InstanceState::Frozen {
                return Err(format!(
                    "INSTANCE_FROZEN: instance {id} is paused; resume it first"
                ));
            }
            (inst.leader_pid, inst.lane_a_uid)
        };
        let safe_name: String = guest_filename
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
            .take(120)
            .collect();
        if safe_name.is_empty() || safe_name == "." || safe_name == ".." {
            return Err("invalid guest filename".into());
        }

        let app_root_canon = fs::canonicalize(&self.app_data_dir)
            .map_err(|e| format!("canonicalize app_data_dir failed: {e}"))?;
        let src_lmeta = fs::symlink_metadata(host_src_path)
            .map_err(|e| format!("stat host_src_path {host_src_path}: {e}"))?;
        if src_lmeta.file_type().is_symlink() {
            return Err("host_src_path must not be a symlink".into());
        }
        let src_canon = fs::canonicalize(host_src_path)
            .map_err(|e| format!("canonicalize host_src_path: {e}"))?;
        if !src_canon.starts_with(&app_root_canon) {
            return Err(format!(
                "host_src_path {} escapes app data directory {}",
                src_canon.display(),
                app_root_canon.display()
            ));
        }

        let src_c = CString::new(src_canon.as_os_str().as_bytes())
            .map_err(|_| "invalid NUL in host_src_path".to_string())?;
        let src_fd = unsafe {
            libc::open(
                src_c.as_ptr(),
                libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
            )
        };
        if src_fd < 0 {
            return Err(format!(
                "open host_src_path failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        let src_file = unsafe { fs::File::from_raw_fd(src_fd) };
        let fmeta = src_file
            .metadata()
            .map_err(|e| format!("fstat host_src_path failed: {e}"))?;
        if !fmeta.is_file() {
            return Err("host_src_path must be a regular file".into());
        }

        let safe_name_c =
            CString::new(safe_name.as_str()).map_err(|_| "invalid filename".to_string())?;
        let mut p = [0i32; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return Err("pipe2 failed".into());
        }
        let cpid = unsafe { libc::fork() };
        if cpid == 0 {
            unsafe {
                libc::close(p[0]);
            }
            let res = (|| -> Result<String, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                drop_to_lane_a(lane_a_uid, &[lane_a_uid])?;

                let home_c = CString::new("/home/aegis").unwrap();
                let home_fd = unsafe {
                    libc::open(
                        home_c.as_ptr(),
                        libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                    )
                };
                if home_fd < 0 {
                    return Err(format!(
                        "open /home/aegis failed: {}",
                        std::io::Error::last_os_error()
                    ));
                }

                let ex_c = CString::new("Exchange").unwrap();
                unsafe {
                    let _ = libc::mkdirat(home_fd, ex_c.as_ptr(), 0o755);
                }
                let ex_fd = unsafe {
                    libc::openat(
                        home_fd,
                        ex_c.as_ptr(),
                        libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                    )
                };
                unsafe {
                    libc::close(home_fd);
                }
                if ex_fd < 0 {
                    return Err(format!(
                        "open /home/aegis/Exchange (O_NOFOLLOW) rejected: {}",
                        std::io::Error::last_os_error()
                    ));
                }

                let dst_fd = unsafe {
                    libc::openat(
                        ex_fd,
                        safe_name_c.as_ptr(),
                        libc::O_WRONLY
                            | libc::O_CREAT
                            | libc::O_TRUNC
                            | libc::O_NOFOLLOW
                            | libc::O_CLOEXEC,
                        0o644,
                    )
                };
                unsafe {
                    libc::close(ex_fd);
                }
                if dst_fd < 0 {
                    return Err(format!(
                        "create /home/aegis/Exchange/{safe_name} (O_NOFOLLOW) rejected: {}",
                        std::io::Error::last_os_error()
                    ));
                }
                let mut dst = unsafe { fs::File::from_raw_fd(dst_fd) };
                let mut buf = [0u8; 65536];
                loop {
                    let n = unsafe {
                        libc::read(src_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len())
                    };
                    if n < 0 {
                        return Err(format!(
                            "read src failed: {}",
                            std::io::Error::last_os_error()
                        ));
                    }
                    if n == 0 {
                        break;
                    }
                    dst.write_all(&buf[..n as usize])
                        .map_err(|e| format!("write dst failed: {e}"))?;
                }
                Ok(format!("/home/aegis/Exchange/{safe_name}"))
            })();
            let msg = match res {
                Ok(path) => format!("OK:{path}"),
                Err(e) => format!("ERR:{e}"),
            };
            unsafe {
                let _ = libc::write(p[1], msg.as_ptr() as *const libc::c_void, msg.len());
                libc::close(p[1]);
                libc::_exit(0);
            }
        }
        unsafe {
            libc::close(p[1]);
        }
        let mut out = [0u8; 512];
        let n = unsafe { libc::read(p[0], out.as_mut_ptr() as *mut libc::c_void, out.len()) };
        unsafe {
            libc::close(p[0]);
            let mut st: libc::c_int = 0;
            let _ = libc::waitpid(cpid, &mut st, 0);
        }
        drop(src_file);
        let s = String::from_utf8_lossy(&out[..n.max(0) as usize]).to_string();
        if let Some(v) = s.strip_prefix("OK:") {
            Ok(v.to_string())
        } else {
            Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
        }
    }
}
