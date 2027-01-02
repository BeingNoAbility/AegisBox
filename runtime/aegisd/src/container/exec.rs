//! Container command execution (`exec_command`, `spawn_in_container`, `PreparedExec`),
//! pre-fork CString preparation, and hardened SAF Exchange file copy (`copy_exchange_file`).

use aegis_proto::locale::{normalize_guest_locale, resolve_guest_locale_in_root, DEFAULT_LOCALE};
use aegis_proto::{ExecResult, GpuMode, OciNetworkMode, SecurityTier};
use std::collections::HashMap;
use std::ffi::CString;
use std::fs;
use std::io::{Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{AsFd, AsRawFd, IntoRawFd, RawFd};
use std::path::PathBuf;
use std::thread;

use crate::caps::drop_to_lane_a;
use crate::oci_net::rewrite_proxy_url_for_netns;
use crate::seccomp::serve_seccomp_notif;
use crate::sys::{
    chdir, kill, lock_or_recover, open_cloexec, openat_cloexec, pipe2_cloexec, read_fd,
    socketpair_unix_cloexec, waitpid_status, write_all_fd,
};
use crate::unix_util::{recv_single_fd, volatile_zeroize_bytes, zeroize_string};

use super::exchange::sanitize_exchange_import_filename;
use super::exec_child::{exec_child_in_container, spawn_via_l3_anchor, ExecChildFds, ExecChildPlan};
use super::mounts::{collect_host_uid0_pids, enter_ns};
use super::shm_gc;
use super::{ContainerRuntime, SpawnHandle};

fn push_strs(env: &mut Vec<String>, items: &[&str]) {
    env.extend(items.iter().map(|s| (*s).to_string()));
}

/// Append standard uppercase/lowercase proxy and `NO_PROXY` entries for `purl`.
pub(super) fn append_proxy_env(env: &mut Vec<String>, purl: &str) {
    for k in [
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "http_proxy",
        "https_proxy",
        "all_proxy",
    ] {
        env.push(format!("{k}={purl}"));
    }
    push_strs(
        env,
        &[
            "NO_PROXY=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1",
            "no_proxy=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1",
        ],
    );
}

fn append_gpu_env(
    env: &mut Vec<String>,
    gpu_mode: GpuMode,
    driver_icd: Option<&str>,
    driver_has_dri_so: bool,
) {
    match gpu_mode {
        GpuMode::Track1AdrenoTurnip => {
            push_strs(
                env,
                &[
                    "AEGIS_GPU_TRACK=track1_adreno",
                    "AEGIS_VULKAN_COMPUTE=1",
                    "MESA_LOADER_DRIVER_OVERRIDE=zink",
                    "GALLIUM_DRIVER=zink",
                    "TU_DEBUG=noconform",
                ],
            );
            if let Some(icd) = driver_icd {
                env.push(format!("VK_DRIVER_FILES={icd}"));
                env.push(format!("VK_ICD_FILENAMES={icd}"));
            }
            if driver_has_dri_so {
                env.push("LIBGL_DRIVERS_PATH=/run/aegis/drivers".into());
            }
        }
        GpuMode::Track2VirglVenus => {
            push_strs(
                env,
                &[
                    "AEGIS_GPU_TRACK=track2_virgl",
                    "LIBGL_ALWAYS_SOFTWARE=1",
                    "GALLIUM_DRIVER=virpipe",
                    "VTEST_SOCKET_NAME=/run/aegis/host/virgl.sock",
                    "MESA_GL_VERSION_OVERRIDE=3.3",
                    "MESA_GLSL_VERSION_OVERRIDE=330",
                ],
            );
            if let Some(icd) = driver_icd {
                env.push(format!("VK_DRIVER_FILES={icd}"));
                env.push(format!("VK_ICD_FILENAMES={icd}"));
            }
        }
        GpuMode::Track3Software | GpuMode::Auto => push_strs(
            env,
            &[
                "AEGIS_GPU_TRACK=track3_software",
                "LIBGL_ALWAYS_SOFTWARE=1",
                "GALLIUM_DRIVER=llvmpipe",
            ],
        ),
    }
}

/// Pre-allocated CStrings constructed BEFORE `fork()` to avoid post-fork heap allocation risk in multi-threaded aegisd.
pub(super) struct PreparedExec {
    pub(super) cwd_c: CString,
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
    let cwd_c = CString::new(cwd).unwrap_or_else(|_| c"/".to_owned());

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
        .map(|s| CString::new(s.as_str()).unwrap_or_default())
        .collect();
    let c_envs: Vec<CString> = env_list
        .iter()
        .map(|s| CString::new(s.as_str()).unwrap_or_default())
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
        c_args,
        c_envs,
        candidates,
    })
}

pub(super) fn do_execve_prepared(prep: &PreparedExec) -> Result<(), String> {
    if chdir(&prep.cwd_c).is_err() {
        let _ = chdir(c"/");
    }

    let mut ptr_args: Vec<*const libc::c_char> = prep.c_args.iter().map(|s| s.as_ptr()).collect();
    ptr_args.push(std::ptr::null());

    let mut ptr_envs: Vec<*const libc::c_char> = prep.c_envs.iter().map(|s| s.as_ptr()).collect();
    ptr_envs.push(std::ptr::null());

    for prog_c in &prep.candidates {
        // SAFETY: `prog_c`, `ptr_args`, and `ptr_envs` are valid NUL-terminated pointers kept
        // alive by `prep` for the duration of `access` and `execve`.
        unsafe {
            if libc::access(prog_c.as_ptr(), libc::X_OK) == 0 {
                libc::execve(prog_c.as_ptr(), ptr_args.as_ptr(), ptr_envs.as_ptr());
            }
        }
    }
    for prog_c in &prep.candidates {
        // SAFETY: `prog_c`, `ptr_args`, and `ptr_envs` are valid NUL-terminated pointers kept
        // alive by `prep` for the duration of `execve`.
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
            let guard = lock_or_recover(&self.instances);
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
        let mut guard = lock_or_recover(&self.instances);
        let inst = guard
            .get_mut(&id)
            .filter(|i| i.gen == inst_gen)
            .ok_or_else(|| format!("instance {id} is not running"))?;
        inst.requested_locale = normalized.map(str::to_string);
        inst.guest_locale = resolved;
        Ok(())
    }

    /// Execute a command inside Lane A (UID 8000+id) or Lane B (UID 0) capturing stdout & stderr.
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
        let devnull =
            open_cloexec(c"/dev/null", libc::O_RDONLY, 0).map_err(|_| "pipe creation failed")?;
        let (out_rd, out_wr) = pipe2_cloexec().map_err(|_| "pipe creation failed")?;
        let (err_rd, err_wr) = pipe2_cloexec().map_err(|_| "pipe creation failed")?;

        let spawn_res = self.spawn_in_container(
            id,
            lane_b,
            &argv,
            cwd.as_deref().unwrap_or("/"),
            &[],
            [devnull.as_raw_fd(), out_wr.as_raw_fd(), err_wr.as_raw_fd()],
            false,
        );
        drop(devnull);
        drop(out_wr);
        drop(err_wr);
        let handle = spawn_res?;

        let mut out_file = fs::File::from(out_rd);
        let mut err_file = fs::File::from(err_rd);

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

        let leader_pid = lock_or_recover(&self.instances)
            .get(&id)
            .map(|inst| inst.leader_pid);
        if let Some(lpid) = leader_pid {
            let _ = shm_gc::sweep_instance_shm_rm_throttled(
                &self.cgroups.info.v2_root,
                id,
                lpid,
                2,
            );
        }

        Ok(ExecResult {
            exit_code,
            stdout,
            stderr,
        })
    }

    /// Spawn a process inside Lane A or Lane B wired to the provided `[stdin, stdout, stderr]` FDs.
    #[allow(clippy::too_many_arguments)]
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
        let vpn_bridge_url = self.vpn_bridge_url();
        let system_http_proxy = lock_or_recover(&self.host_net_state)
            .system_http_proxy
            .clone();

        // Re-probe degraded desktop locale outside `self.instances` lock before building spawn env.
        let reprobed_locale = {
            let need_reprobe = {
                let guard = lock_or_recover(&self.instances);
                guard.get(&id).and_then(|inst| {
                    if !inst.is_oci && inst.guest_locale.degraded && inst.requested_locale.is_some()
                    {
                        Some((inst.gen, inst.leader_pid, inst.requested_locale.clone()))
                    } else {
                        None
                    }
                })
            };
            need_reprobe.and_then(|(g, lpid, req)| {
                let loc = resolve_guest_locale_in_root(
                    &PathBuf::from(format!("/proc/{lpid}/root")),
                    req.as_deref(),
                );
                if !loc.degraded {
                    Some((g, loc))
                } else {
                    None
                }
            })
        };

        let mut merged_env: Vec<String> = Vec::new();
        let (
            leader_pid,
            exec_uid,
            exec_gid,
            mem_active,
            anchor_fd,
            pid_ns_active,
            oci_uid_range,
            oci_net_isolated,
        ) = {
            let mut guard = lock_or_recover(&self.instances);
            let inst = guard
                .get_mut(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            if inst.state == aegis_proto::InstanceState::Frozen {
                return Err(format!(
                    "INSTANCE_FROZEN: instance {id} is paused; resume it first"
                ));
            }
            if let Some((g, loc)) = reprobed_locale {
                if inst.gen == g {
                    inst.guest_locale = loc;
                }
            }
            let net_isolated = inst.oci_network_mode == Some(OciNetworkMode::IsolatedNetNs)
                || (!inst.is_oci && inst.oci_net_bridge.is_some());
            let bridge_eport = inst.oci_net_bridge.as_ref().map(|b| b.egress_port);
            let effective_proxy = if inst.transparent_net_active {
                // Transparent mode: NEVER inject VpnProxyBridge HTTP_PROXY/HTTPS_PROXY/ALL_PROXY;
                // ONLY inject sanitized non-VPN Android Wi-Fi HTTP proxy when configured on host.
                system_http_proxy.clone()
            } else if net_isolated {
                match (inst.proxy_url.as_deref(), bridge_eport) {
                    (Some(u), Some(eport)) if eport > 0 => rewrite_proxy_url_for_netns(u, eport),
                    _ => None,
                }
            } else if let Some(u) = inst.proxy_url.as_deref() {
                // HostShared desktop workloads (`!is_oci`) route through aegisd's kernel-UID-gated
                // passwordless 127.0.53.1:<port> bridge; HostWithWarning OCI keeps 127.0.0.1 auth URL.
                if !inst.is_oci {
                    vpn_bridge_url.clone().or_else(|| Some(u.to_string()))
                } else {
                    Some(u.to_string())
                }
            } else {
                None
            };

            if inst.is_oci {
                for kv in &inst.oci_env {
                    if effective_proxy.is_some()
                        && kv.split_once('=').is_some_and(|(k, _)| {
                            matches!(
                                k.to_ascii_uppercase().as_str(),
                                "HTTP_PROXY" | "HTTPS_PROXY" | "ALL_PROXY" | "NO_PROXY"
                            )
                        })
                    {
                        continue;
                    }
                    merged_env.push(kv.clone());
                }
                merged_env.push("AEGIS_OCI=1".into());
            }
            if let Some(ref tz) = inst.guest_tz {
                let oci_has_tz = inst.is_oci
                    && merged_env
                        .iter()
                        .any(|kv| kv.split_once('=').is_some_and(|(k, _)| k == "TZ"));
                if !oci_has_tz {
                    merged_env.push(format!("TZ={tz}"));
                }
            }
            if !inst.is_oci {
                merged_env.push(format!("LANG={}", inst.guest_locale.lang));
                if let Some(lang_chain) = inst.guest_locale.language {
                    merged_env.push(format!("LANGUAGE={lang_chain}"));
                }
                if let Some(mloc) = inst.guest_locale.musl_locpath {
                    merged_env.push(format!("MUSL_LOCPATH={mloc}"));
                }
            }
            merged_env.extend(extra_env.iter().cloned());
            if !inst.is_oci {
                push_strs(
                    &mut merged_env,
                    &[
                        "DISPLAY=:0",
                        "AEGIS_AUDIO_SOCK=/run/aegis/host/pulse.sock",
                        "AEGIS_DMABUF_SOCK=/run/aegis/host/dmabuf.sock",
                        "MOZ_DISABLE_VAAPI=1",
                    ],
                );
                if !lane_b {
                    // Path-based D-Bus & PulseAudio sockets inside RAM tmpfs /run/user/<uid> (immune
                    // to L3/Tier-2 LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET and shared cleanly between DE
                    // and OpenPty!). Strictly isolated to Lane A; never leaked into Lane B (UID 0).
                    let uid = inst.lane_a_uid;
                    merged_env.push(format!("XDG_RUNTIME_DIR=/run/user/{uid}"));
                    merged_env.push(format!("DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/{uid}/bus"));
                    merged_env.push(format!("PULSE_SERVER=unix:/run/user/{uid}/pulse/native"));
                    merged_env.push(format!("PULSE_CLIENTCONFIG=/run/user/{uid}/pulse/client.conf"));
                    push_strs(
                        &mut merged_env,
                        &[
                            "XDG_SESSION_TYPE=x11",
                            "GDK_BACKEND=x11",
                            "QT_QPA_PLATFORM=xcb",
                            "MOZ_ENABLE_WAYLAND=0",
                            "SDL_VIDEODRIVER=x11",
                            "SDL_VIDEO_DRIVER=x11",
                            "CLUTTER_BACKEND=x11",
                            "ELECTRON_OZONE_PLATFORM_HINT=x11",
                        ],
                    );
                    aegis_proto::desktop_env::append_desktop_compat_env(
                        &mut merged_env,
                        self.probe.has_user_ns,
                        self.probe.has_pid_ns,
                    );
                    if !self.probe.has_sysvipc
                        && inst.has_sysvshm_shim
                        && !merged_env.iter().any(|kv| kv.starts_with("LD_PRELOAD="))
                    {
                        merged_env.push("LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so".into());
                    }
                    if let Some(ref atok) = inst.audio_token {
                        merged_env.push(format!("AEGIS_AUDIO_TOKEN={atok}"));
                    }
                }
                if inst.oci_ctl_enabled {
                    if let Some(ref ctok) = inst.oci_ctl_token {
                        merged_env.push("AEGIS_OCI_CTL_SOCK=/run/aegis/host/oci-ctl.sock".into());
                        merged_env.push(format!("AEGIS_OCI_CTL_TOKEN={ctok}"));
                    }
                }
            }
            merged_env.push(format!("AEGIS_PAGE_SIZE={}", self.probe.page_size));
            merged_env.push(format!(
                "AEGIS_NET_MODE={}",
                if inst.transparent_net_active {
                    "transparent"
                } else {
                    "host_shared"
                }
            ));
            if let Some(ref purl) = effective_proxy {
                append_proxy_env(&mut merged_env, purl);
            }
            if !self.probe.has_sysvipc {
                merged_env.push("AEGIS_SYSVSHM_SHIM=/run/aegis/bin/libaegis-sysvshm.so".into());
            }
            append_gpu_env(
                &mut merged_env,
                inst.gpu_mode_active,
                inst.driver_icd_in_container.as_deref(),
                inst.driver_has_dri_so,
            );

            let (eu, eg) = if inst.is_oci && !lane_b && inst.oci_target_uid != 0 {
                (inst.oci_target_uid, inst.oci_target_gid)
            } else {
                (inst.lane_a_uid, inst.lane_a_uid)
            };
            (
                inst.leader_pid,
                eu,
                eg,
                inst.mem_controller_active,
                inst.anchor_ctrl_fd.clone(),
                inst.pid_ns_active,
                inst.oci_uid_range,
                net_isolated,
            )
        };

        let prepared = prepare_exec(argv, cwd, &merged_env, lane_b, exec_uid)?;

        if let Some(ctrl_lock) = anchor_fd {
            let ctrl_fd = *lock_or_recover(&ctrl_lock);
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
        let notif_pair = if need_notif {
            Some(
                socketpair_unix_cloexec(libc::SOCK_STREAM)
                    .map_err(|_| "socketpair for seccomp user_notif failed".to_string())?,
            )
        } else {
            None
        };
        let (go_rd, go_wr) =
            pipe2_cloexec().map_err(|_| "pipe2 go_pipe failed".to_string())?;

        let child_plan = ExecChildPlan {
            probe: &self.probe,
            leader_pid,
            exec_uid,
            exec_gid,
            lane_b,
            pid_ns_active,
            oci_uid_range,
            oci_net_isolated,
            prepared: &prepared,
            set_ctty,
            host_root_pids: &host_root_pids,
        };
        let child_fds = ExecChildFds {
            stdin_fd: stdio_fds[0],
            stdout_fd: stdio_fds[1],
            stderr_fd: stdio_fds[2],
            notif_send_fd: notif_pair.as_ref().map(|(_, c)| c.as_raw_fd()),
        };

        // SAFETY: `PreparedExec`, `child_plan`, and `child_fds` are all constructed before
        // `fork()`. The child releases inherited `OwnedFd` ownership via `into_raw_fd()` so `Drop`
        // never double-closes across `close_fds_from`, then enters the container namespaces and
        // diverges in `exec_child_in_container` (`execve`/`_exit(126)`).
        let pid = unsafe { libc::fork() };
        if pid < 0 {
            return Err("fork spawn_in_container failed".into());
        }

        if pid == 0 {
            let go_rd_fd = go_rd.into_raw_fd();
            let go_wr_fd = go_wr.into_raw_fd();
            let notif_parent_fd = notif_pair.map(|(p, c)| {
                let _ = c.into_raw_fd();
                p.into_raw_fd()
            });
            // SAFETY: Unused parent ends and the synchronization pipe read FD are raw FDs
            // exclusively owned by this child after `into_raw_fd()`.
            unsafe {
                libc::close(go_wr_fd);
                if let Some(pfd) = notif_parent_fd {
                    libc::close(pfd);
                }
                let mut b = [0u8; 1];
                let _ = libc::read(go_rd_fd, b.as_mut_ptr().cast::<libc::c_void>(), 1);
                libc::close(go_rd_fd);
            }

            exec_child_in_container(child_plan, child_fds);
        }

        drop(go_rd);
        let notif_parent = notif_pair.map(|(p, c)| {
            drop(c);
            p
        });

        if let Err(e) = self.cgroups.attach_pid(id, pid, !mem_active) {
            let _ = kill(pid, libc::SIGKILL);
            drop(go_wr);
            drop(notif_parent);
            let _ = waitpid_status(pid, 0);
            return Err(format!(
                "fail-closed: attach child pid {pid} to cgroup failed: {e}"
            ));
        }
        let _ = write_all_fd(go_wr.as_fd(), b"G");
        drop(go_wr);

        if let Some(np) = notif_parent {
            if let Ok(notif_fd) = recv_single_fd(np.as_raw_fd()) {
                drop(np);
                let cg = std::sync::Arc::clone(&self.cgroups);
                let _ = thread::Builder::new()
                    .name(format!("seccomp-ct-{id}"))
                    .spawn(move || serve_seccomp_notif(notif_fd, id, cg, oci_uid_range));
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
            let guard = lock_or_recover(&self.instances);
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
        let safe_name = sanitize_exchange_import_filename(guest_filename)?;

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
        let src_fd = open_cloexec(&src_c, libc::O_RDONLY | libc::O_NOFOLLOW, 0)
            .map_err(|e| format!("open host_src_path failed: {e}"))?;
        let src_file = fs::File::from(src_fd);
        let fmeta = src_file
            .metadata()
            .map_err(|e| format!("fstat host_src_path failed: {e}"))?;
        if !fmeta.is_file() {
            return Err("host_src_path must be a regular file".into());
        }

        let safe_name_c =
            CString::new(safe_name.as_str()).map_err(|_| "invalid filename".to_string())?;
        let (p_rd, p_wr) = pipe2_cloexec().map_err(|_| "pipe2 failed".to_string())?;
        // SAFETY: Short-lived helper child enters container Mount NS, drops to Lane A UID, copies
        // the already-opened `src_file`, drops its `OwnedFd`s (never calling `close_fds_from`),
        // and exits immediately via `libc::_exit(0)`.
        let cpid = unsafe { libc::fork() };
        if cpid < 0 {
            return Err("fork copy_exchange_file failed".into());
        }
        if cpid == 0 {
            drop(p_rd);
            let res = (|| -> Result<String, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                drop_to_lane_a(lane_a_uid, &[lane_a_uid])?;

                let home_fd = open_cloexec(
                    c"/home/aegis",
                    libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
                    0,
                )
                .map_err(|e| format!("open /home/aegis failed: {e}"))?;

                // SAFETY: `home_fd` is a valid directory FD and `"Exchange"` is a valid C string.
                unsafe {
                    let _ = libc::mkdirat(home_fd.as_raw_fd(), c"Exchange".as_ptr(), 0o755);
                }
                let ex_fd = openat_cloexec(
                    home_fd.as_fd(),
                    c"Exchange",
                    libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
                    0,
                )
                .map_err(|e| format!("open /home/aegis/Exchange (O_NOFOLLOW) rejected: {e}"))?;
                drop(home_fd);

                let dst_fd = openat_cloexec(
                    ex_fd.as_fd(),
                    &safe_name_c,
                    libc::O_WRONLY | libc::O_CREAT | libc::O_TRUNC | libc::O_NOFOLLOW,
                    0o644,
                )
                .map_err(|e| {
                    format!("create /home/aegis/Exchange/{safe_name} (O_NOFOLLOW) rejected: {e}")
                })?;
                drop(ex_fd);

                let mut dst = fs::File::from(dst_fd);
                let mut buf = [0u8; 65536];
                loop {
                    match read_fd(src_file.as_fd(), &mut buf) {
                        Ok(0) => break,
                        Ok(n) => dst
                            .write_all(&buf[..n])
                            .map_err(|e| format!("write dst failed: {e}"))?,
                        Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                        Err(e) => return Err(format!("read src failed: {e}")),
                    }
                }
                Ok(format!("/home/aegis/Exchange/{safe_name}"))
            })();
            let msg = match res {
                Ok(path) => format!("OK:{path}"),
                Err(e) => format!("ERR:{e}"),
            };
            let _ = write_all_fd(p_wr.as_fd(), msg.as_bytes());
            drop(p_wr);
            drop(src_file);
            // SAFETY: Helper child exits without running parent destructors.
            unsafe {
                libc::_exit(0);
            }
        }
        drop(p_wr);
        let mut out = [0u8; 512];
        let n = read_fd(p_rd.as_fd(), &mut out).unwrap_or(0);
        drop(p_rd);
        let _ = waitpid_status(cpid, 0);
        drop(src_file);
        let s = String::from_utf8_lossy(&out[..n]).to_string();
        if let Some(v) = s.strip_prefix("OK:") {
            Ok(v.to_string())
        } else {
            Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::append_gpu_env;
    use aegis_proto::GpuMode;

    #[test]
    fn append_gpu_env_track2_virgl_sets_honest_gl33_and_vtest_socket() {
        let mut env = Vec::new();
        append_gpu_env(&mut env, GpuMode::Track2VirglVenus, None, false);

        assert!(env.iter().any(|e| e == "AEGIS_GPU_TRACK=track2_virgl"));
        assert!(env.iter().any(|e| e == "LIBGL_ALWAYS_SOFTWARE=1"));
        assert!(env.iter().any(|e| e == "GALLIUM_DRIVER=virpipe"));
        assert!(env
            .iter()
            .any(|e| e == "VTEST_SOCKET_NAME=/run/aegis/host/virgl.sock"));
        assert!(env.iter().any(|e| e == "MESA_GL_VERSION_OVERRIDE=3.3"));
        assert!(env.iter().any(|e| e == "MESA_GLSL_VERSION_OVERRIDE=330"));
        assert!(!env.iter().any(|e| e == "MESA_GL_VERSION_OVERRIDE=4.3"));
        assert!(!env.iter().any(|e| e == "MESA_GLSL_VERSION_OVERRIDE=430"));
        assert!(!env.iter().any(|e| e.starts_with("VK_DRIVER_FILES=")));
        assert!(!env.iter().any(|e| e.starts_with("VK_ICD_FILENAMES=")));

        let mut env_with_icd = Vec::new();
        append_gpu_env(
            &mut env_with_icd,
            GpuMode::Track2VirglVenus,
            Some("/run/aegis/drivers_icd.json"),
            false,
        );
        assert!(env_with_icd
            .iter()
            .any(|e| e == "VK_DRIVER_FILES=/run/aegis/drivers_icd.json"));
        assert!(env_with_icd
            .iter()
            .any(|e| e == "VK_ICD_FILENAMES=/run/aegis/drivers_icd.json"));
    }
}
