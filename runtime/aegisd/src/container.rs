//! Hardened AegisBox Container Runtime (M1 Core).
//! Implements:
//! - Private Mount NS (MS_PRIVATE) + optional UTS NS + pivot_root + umount2(old_root, MNT_DETACH)
//! - Minimal synthetic /dev (no /dev/block/*, /dev/mem, /dev/binder) + RO masked /sys + procfs hidepid=2,gid=65533
//! - Lane A (UID 60000+inst_id, setsid, CapDrop all, NO_NEW_PRIVS, static BPF)
//! - Lane B (UID 0 via non-SUID aegis-sudo proxy):
//!   - L3 (Landlock ABI >= 6): shared aegis-anchor domain (FS + SCOPE_SIGNAL + SCOPE_ABSTRACT_UNIX_SOCKET) + static BPF
//!   - L2 (Landlock ABI 1..5): aegisd setns + dynamic Landlock FS (/proc 0 write) + 4-branch SECCOMP USER_NOTIF
//!   - L1 (GKI 5.15): aegisd setns + sub-Mount-NS RO procfs + static host UID 0 PID masks + 4-branch SECCOMP USER_NOTIF
//! - Interactive PTY bridge over reverse-connected Unix socket to App

use aegis_proto::{
    instance_uid, is_allowed_oci_gid, is_allowed_oci_uid, is_oci_uid_block_tun_safe,
    is_valid_oci_uid_block, ExecResult,
    GpuMode, InstanceState, InstanceSummary, OciCtlRequest, OciCtlResponse, OciHealthCheckSpec,
    OciHealthStatus, OciNetworkMode, OciPortMapping, OciRestartPolicy, OciVolumeMount, PodSummary,
    PowerProfile, ProbeReport, SecurityTier, StartInstanceParams, SudoPolicy, SudoProxyRequest,
    SudoProxyResponse, AID_INET_GID, OCI_UID_BLOCK_SIZE, PROCFS_HIDEPID_GID, PTY_MSG_DATA,
    PTY_MSG_EXIT, PTY_MSG_RESIZE,
};
use std::collections::{HashMap, HashSet, VecDeque};
use std::ffi::CString;
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{AsRawFd, FromRawFd, RawFd};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crate::caps::{
    close_fds_from, drop_to_l3_anchor, drop_to_lane_a, drop_to_lane_b, drop_to_lane_b_oci,
    set_no_new_privs, set_non_dumpable,
};
use crate::cgroup::HybridCgroupManager;
use crate::landlock::apply_container_landlock;
use crate::oci::{
    resolve_oci_user_in_root, validate_confined_volume_image_path, validate_volume_name,
    validate_volume_target_path,
};
use crate::oci_net::{
    bring_up_loopback, extract_proxy_port, rewrite_proxy_url_for_netns, OciNetBridge,
};
use crate::oci_tun::NetRelayConfig;
use crate::seccomp::{install_seccomp, serve_seccomp_notif, SeccompProfile};
use crate::storage::{
    attach_loop_autoclear, check_host_data_reserve, fstrim_fd, fstrim_path, mount_ext4_loop,
    mount_ext4_loop_ro, restore_parent_selinux_context, run_e2fsck,
};

const RLIMIT_NPROC_DEFAULT: u64 = 4096;
const MAX_CONCURRENT_SUDO: usize = 16;
const MAX_SUDO_REQ_BYTES: u64 = 65536;
const MAX_CONCURRENT_OCI_CTL: usize = 8;
const MAX_OCI_CTL_REQ_BYTES: u64 = 16384;
const MAX_OCI_CTL_LOG_BYTES: usize = 32 * 1024;
const MAX_ACTIVE_PODS: usize = 16;
const MAX_OCI_ENV_VARS: usize = 128;
const MAX_OCI_ENV_TOTAL_BYTES: usize = 64 * 1024;
const OCI_CRASH_LOOP_WINDOW_SECS: u64 = 60;
const OCI_CRASH_LOOP_MAX_CRASHES: usize = 5;
const OCI_SHORT_RUN_SECS: u64 = 15;

/// Volatile-overwrite every byte of a secret string in RAM before drop (`PR_SET_DUMPABLE=0` defense-in-depth).
pub(crate) fn zeroize_string(s: &mut String) {
    // SAFETY: Overwriting UTF-8 bytes with 0x00 leaves valid UTF-8 (all NULs) before clear().
    let bytes = unsafe { s.as_bytes_mut() };
    for b in bytes.iter_mut() {
        unsafe { std::ptr::write_volatile(b, 0u8); }
    }
    std::sync::atomic::compiler_fence(Ordering::SeqCst);
    s.clear();
}

pub(crate) fn zeroize_start_params(params: &mut StartInstanceParams) {
    if let Some(ref mut s) = params.audio_token {
        zeroize_string(s);
    }
    if let Some(ref mut s) = params.sudo_token {
        zeroize_string(s);
    }
    if let Some(ref mut s) = params.proxy_url {
        zeroize_string(s);
    }
    if let Some(ref mut s) = params.net_relay_token {
        zeroize_string(s);
    }
    if let Some(ref mut s) = params.oci_ctl_token {
        zeroize_string(s);
    }
    if let Some(ref mut oci) = params.oci {
        for kv in &mut oci.env {
            zeroize_string(kv);
        }
        oci.env.clear();
    }
}

/// Validate & sanitize custom OCI `-e KEY=VALUE` entries (never logging secret values!).
/// - Max 128 variables, max 64 KiB total bytes
/// - Key strictly matches `^[A-Za-z_][A-Za-z0-9_]*$`, zero NUL bytes
/// - Strips reserved keys `AEGIS_OCI` / `AEGIS_PAGE_SIZE`, plus proxy keys when `strip_proxy == true`
/// - Deduplicates by key preserving the LAST value (so user `-e` overrides image `Config.Env`).
pub(crate) fn sanitize_oci_env(raw_env: &[String], strip_proxy: bool) -> Result<Vec<String>, String> {
    if raw_env.len() > MAX_OCI_ENV_VARS {
        return Err(format!(
            "too many OCI env vars (max {MAX_OCI_ENV_VARS}, got {})",
            raw_env.len()
        ));
    }
    let mut total_bytes: usize = 0;
    let mut order: Vec<String> = Vec::with_capacity(raw_env.len());
    let mut values: HashMap<String, String> = HashMap::with_capacity(raw_env.len());

    for entry in raw_env {
        total_bytes = total_bytes.saturating_add(entry.len());
        if total_bytes > MAX_OCI_ENV_TOTAL_BYTES {
            return Err(format!(
                "OCI env exceeds {MAX_OCI_ENV_TOTAL_BYTES} byte limit"
            ));
        }
        if entry.as_bytes().contains(&0) {
            return Err("OCI env entry contains illegal NUL byte".into());
        }
        let Some((k, v)) = entry.split_once('=') else {
            return Err("OCI env entry must be formatted as KEY=VALUE".into());
        };
        if k.is_empty() || k.len() > 128 {
            return Err(format!("invalid OCI env key length: {}", k.len()));
        }
        let kb = k.as_bytes();
        let first_ok = kb[0].is_ascii_alphabetic() || kb[0] == b'_';
        let rest_ok = kb[1..].iter().all(|b| b.is_ascii_alphanumeric() || *b == b'_');
        if !first_ok || !rest_ok {
            return Err(format!("invalid OCI env key name '{k}'"));
        }
        if matches!(k, "AEGIS_OCI" | "AEGIS_PAGE_SIZE") {
            continue;
        }
        if strip_proxy
            && matches!(
                k.to_ascii_uppercase().as_str(),
                "HTTP_PROXY" | "HTTPS_PROXY" | "ALL_PROXY" | "NO_PROXY"
            )
        {
            continue;
        }
        if !values.contains_key(k) {
            order.push(k.to_string());
        }
        values.insert(k.to_string(), v.to_string());
    }

    Ok(order
        .into_iter()
        .filter_map(|k| values.remove(&k).map(|v| format!("{k}={v}")))
        .collect())
}

#[derive(Default)]
struct OciRestartTracker {
    restart_count: u32,
    backoff_step: u32,
    recent_crashes: VecDeque<Instant>,
    crash_loop: bool,
}

/// Pre-allocated CStrings constructed BEFORE `fork()` to avoid post-fork heap allocation risk in multi-threaded aegisd.
struct PreparedExec {
    cwd_c: CString,
    root_c: CString,
    c_args: Vec<CString>,
    c_envs: Vec<CString>,
    candidates: Vec<CString>,
}

impl Drop for PreparedExec {
    fn drop(&mut self) {
        for cs in self.c_envs.drain(..) {
            let mut bytes = cs.into_bytes_with_nul();
            for b in &mut bytes {
                unsafe { std::ptr::write_volatile(b, 0u8); }
            }
            std::sync::atomic::compiler_fence(Ordering::SeqCst);
        }
    }
}

fn prepare_exec(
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
    insert_env("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/run/aegis/bin".into());
    insert_env(format!("HOME={}", if lane_b { "/root" } else { "/home/aegis" }));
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

pub struct RunningInstance {
    pub id: u32,
    pub gen: u64,
    pub name: String,
    pub state: InstanceState,
    pub leader_pid: i32,
    pub lane_a_uid: u32,
    pub mem_controller_active: bool,
    pub image_path: String,
    pub overlay_delta_path: Option<String>,
    pub host_socket_dir: String,
    pub audio_token: Option<String>,
    pub presenter_pid: Option<i32>,
    pub xlorie_pid: Option<i32>,
    pub gpu_mode_active: GpuMode,
    pub virgl_pid: Option<i32>,
    pub driver_icd_in_container: Option<String>,
    pub driver_has_dri_so: bool,
    pub sudo_policy: SudoPolicy,
    pub sudo_token: Option<String>,
    pub proxy_url: Option<String>,
    pub power_profile: PowerProfile,
    pub pid_ns_active: bool,
    pub sudo_inflight: Arc<AtomicUsize>,
    pub sudo_stop: Arc<AtomicBool>,
    /// Daemon-only directory FD to mounted `/mnt/ov_upper` ext4 (closed inside container; used by FITRIM on OverlayFS!)
    pub ov_upper_fd: Option<RawFd>,
    /// On L3 (Landlock ABI >= 6), holds serialized socketpair fd to aegis-anchor for spawning inside shared Landlock domain.
    pub anchor_ctrl_fd: Option<Arc<Mutex<RawFd>>>,
    /// M4 / M4.5 / M5a OCI container runtime state
    pub is_oci: bool,
    pub oci_uid_range: Option<(u32, u32)>,
    pub oci_target_uid: u32,
    pub oci_target_gid: u32,
    pub oci_network_mode: Option<OciNetworkMode>,
    pub oci_ports: Vec<OciPortMapping>,
    pub oci_net_bridge: Option<Arc<OciNetBridge>>,
    pub oci_pod_id: Option<String>,
    pub oci_service_name: Option<String>,
    pub oci_tun_active: bool,
    pub oci_health_status: Arc<Mutex<Option<OciHealthStatus>>>,
    pub oci_health_failing_streak: Arc<AtomicU32>,
    pub cancel_health: Arc<AtomicBool>,
    pub oci_restart_policy: OciRestartPolicy,
    pub oci_restart_count: u32,
    pub started_at: Instant,
    pub cancel_restart: Arc<AtomicBool>,
    oci_env: Vec<String>,
    oci_restart_params: Option<Box<StartInstanceParams>>,
    /// M5a strictly opt-in desktop `oci-ctl.sock` CLI state (default OFF!)
    pub oci_ctl_enabled: bool,
    pub oci_ctl_token: Option<String>,
    pub oci_ctl_stop: Arc<AtomicBool>,
    pub oci_ctl_wake_wr: Mutex<Option<fs::File>>,
    pub oci_ctl_inflight: Arc<AtomicUsize>,
}

impl Drop for RunningInstance {
    fn drop(&mut self) {
        if let Some(ref mut p) = self.oci_restart_params {
            zeroize_start_params(p);
        }
        for kv in &mut self.oci_env {
            zeroize_string(kv);
        }
        self.oci_env.clear();
        if let Some(ref mut s) = self.proxy_url {
            zeroize_string(s);
        }
        if let Some(ref mut s) = self.sudo_token {
            zeroize_string(s);
        }
        if let Some(ref mut s) = self.audio_token {
            zeroize_string(s);
        }
        if let Some(ref mut s) = self.oci_ctl_token {
            zeroize_string(s);
        }
    }
}

pub struct PodState {
    pub pod_id: String,
    pub name: String,
    pub holder_pid: i32,
    pub bridge: Arc<OciNetBridge>,
    pub members: Mutex<HashMap<u32, Option<String>>>,
    pub stopping: AtomicBool,
}

struct ExitedOciRecord {
    name: String,
    lane_a_uid: u32,
    oci_uid_base: Option<u32>,
    oci_network_mode: Option<OciNetworkMode>,
    oci_ports: Vec<OciPortMapping>,
    oci_pod_id: Option<String>,
    oci_service_name: Option<String>,
    exit_code: i32,
    restart_count: u32,
    crash_loop: bool,
}

struct OciVolumeRollbackGuard<'a> {
    rt: &'a ContainerRuntime,
    inst_id: u32,
    inst_gen: u64,
    armed: bool,
}

impl<'a> Drop for OciVolumeRollbackGuard<'a> {
    fn drop(&mut self) {
        if self.armed {
            self.rt.release_oci_volumes_for_gen(self.inst_id, self.inst_gen);
        }
    }
}

pub struct SpawnHandle {
    pub pid: i32,
    pub wait_fd: Option<RawFd>,
}

impl SpawnHandle {
    pub fn wait_exit_code(self) -> i32 {
        if let Some(fd) = self.wait_fd {
            let mut buf = [0u8; 4];
            let mut off = 0;
            while off < 4 {
                let n = unsafe {
                    libc::read(
                        fd,
                        buf[off..].as_mut_ptr() as *mut libc::c_void,
                        4 - off,
                    )
                };
                if n <= 0 {
                    break;
                }
                off += n as usize;
            }
            unsafe { libc::close(fd); }
            if off == 4 {
                i32::from_ne_bytes(buf)
            } else {
                1
            }
        } else {
            let mut status: libc::c_int = 0;
            let _ = unsafe { libc::waitpid(self.pid, &mut status, 0) };
            if libc::WIFEXITED(status) {
                libc::WEXITSTATUS(status)
            } else if libc::WIFSIGNALED(status) {
                128 + libc::WTERMSIG(status)
            } else {
                1
            }
        }
    }
}

pub struct ContainerRuntime {
    pub probe: ProbeReport,
    pub cgroups: Arc<HybridCgroupManager>,
    pub expected_app_uid: u32,
    pub app_data_dir: String,
    pub native_lib_dir: Option<PathBuf>,
    pub dns_app_port: Arc<AtomicU16>,
    /// M5a: shared App `0700` reverse-connect `AF_UNIX` raw TCP/UDP net relay endpoint
    pub net_relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    next_inst_gen: AtomicU64,
    next_pod_seq: AtomicU32,
    /// Per-instance lifecycle mutex strictly serializing start_instance, stop_instance, and reap-oci cleanup!
    lifecycle_locks: Mutex<HashMap<u32, Arc<Mutex<()>>>>,
    /// Strictly LIVE (Running / Frozen) instances ONLY — exited OCI containers are immediately removed
    /// so a recycled leader_pid can NEVER be entered via setns()!
    pub instances: Mutex<HashMap<u32, RunningInstance>>,
    /// M5a: explicit Opt-In Pods holding shared `CLONE_NEWNET` (`pod_net_fd`) + Pod DNS + `aegis0` TUN.
    pub pods: Mutex<HashMap<String, Arc<PodState>>>,
    /// Exit codes of recently exited OCI containers (no leader_pid retained!).
    exited_oci_codes: Mutex<HashMap<u32, ExitedOciRecord>>,
    /// Active backoff sleepers for OCI `--restart` so `stop_instance` / `stop_all` cancel immediately.
    pending_restarts: Mutex<HashMap<u32, Arc<AtomicBool>>>,
    /// Set to `true` on daemon shutdown/uninstall so racing `--restart` threads NEVER revive a container!
    shutting_down: AtomicBool,
    /// Single-writer / single-mount Named Volume locks (`canonical_path -> (owner_inst_id, owner_gen, flock File)`).
    pub mounted_volumes: Mutex<HashMap<PathBuf, (u32, u64, fs::File)>>,
}

impl ContainerRuntime {
    pub fn new(
        probe: ProbeReport,
        cgroups: Arc<HybridCgroupManager>,
        expected_app_uid: u32,
        app_data_dir: String,
        dns_app_port: Arc<AtomicU16>,
    ) -> Self {
        let native_lib_dir = fs::read_link("/proc/self/exe")
            .ok()
            .and_then(|p| p.parent().map(|d| d.to_path_buf()))
            .and_then(|d| fs::canonicalize(&d).ok().or(Some(d)));
        Self {
            probe,
            cgroups,
            expected_app_uid,
            app_data_dir,
            native_lib_dir,
            dns_app_port,
            net_relay_cfg: Arc::new(Mutex::new(None)),
            next_inst_gen: AtomicU64::new(1),
            next_pod_seq: AtomicU32::new(1),
            lifecycle_locks: Mutex::new(HashMap::new()),
            instances: Mutex::new(HashMap::new()),
            pods: Mutex::new(HashMap::new()),
            exited_oci_codes: Mutex::new(HashMap::new()),
            pending_restarts: Mutex::new(HashMap::new()),
            shutting_down: AtomicBool::new(false),
            mounted_volumes: Mutex::new(HashMap::new()),
        }
    }

    /// Validate and update the active App `0700` reverse-connect `AF_UNIX` net relay config.
    pub fn update_net_relay(
        &self,
        sock_path: Option<String>,
        token: Option<String>,
    ) -> Result<(), String> {
        let Some(sp) = sock_path.map(|s| s.trim().to_string()).filter(|s| !s.is_empty()) else {
            *self.net_relay_cfg.lock().unwrap() = None;
            return Ok(());
        };
        let Some(tok) = token.map(|t| t.trim().to_string()).filter(|t| t.len() == 64) else {
            return Err("net_relay_token must be a 64-char hex 256-bit token".into());
        };
        // Confine socket path strictly inside `<app_data_dir>/cache/run/` (no traversal or symlink escape!)
        let run_root = PathBuf::from(&self.app_data_dir).join("cache/run");
        let run_canon = fs::canonicalize(&run_root)
            .map_err(|e| format!("canonicalize cache/run failed: {e}"))?;
        let sock_p = Path::new(&sp);
        let parent = sock_p
            .parent()
            .ok_or_else(|| "invalid net_relay_sock_path".to_string())?;
        let parent_canon = fs::canonicalize(parent)
            .map_err(|e| format!("canonicalize net_relay_sock parent failed: {e}"))?;
        if !parent_canon.starts_with(&run_canon) {
            return Err(format!(
                "net_relay_sock_path {} escapes {}",
                sp,
                run_canon.display()
            ));
        }
        let fname = sock_p
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|n| !n.is_empty() && !n.contains('/') && *n != "." && *n != "..")
            .ok_or_else(|| "invalid net_relay_sock filename".to_string())?;
        let safe_path = parent_canon.join(fname).to_string_lossy().into_owned();
        *self.net_relay_cfg.lock().unwrap() = Some(NetRelayConfig {
            sock_path: safe_path,
            token: tok,
            expected_app_uid: self.expected_app_uid,
        });
        Ok(())
    }

    /// M5a: Create an explicit Opt-In Pod holding a shared `CLONE_NEWNET` (`pod_net_fd`) +
    /// Pod sibling DNS (`127.0.53.1:53`) + transparent `aegis0` `smoltcp` TUN outbound.
    pub fn create_pod(
        &self,
        pod_id: String,
        name: String,
        net_relay_sock_path: Option<String>,
        net_relay_token: Option<String>,
        proxy_url: Option<String>,
        app_dns_port: Option<u16>,
    ) -> Result<PodSummary, String> {
        if self.shutting_down.load(Ordering::SeqCst) {
            return Err("daemon is shutting down".into());
        }
        validate_pod_id(&pod_id)?;
        if !self.probe.has_net_ns {
            return Err("kernel does not support CLONE_NEWNET for Pods".into());
        }
        if let Some(p) = app_dns_port {
            if p > 0 {
                self.dns_app_port.store(p, Ordering::SeqCst);
            }
        }
        if net_relay_sock_path.is_some() && net_relay_token.is_some() {
            self.update_net_relay(net_relay_sock_path, net_relay_token)?;
        }
        let validated_proxy = sanitize_proxy_url(proxy_url)?;
        let host_proxy_port = extract_proxy_port(validated_proxy.as_deref()).unwrap_or(0);

        {
            let guard = self.pods.lock().unwrap();
            if guard.contains_key(&pod_id) {
                return Err(format!("pod '{pod_id}' already exists"));
            }
            if guard.len() >= MAX_ACTIVE_PODS {
                return Err(format!("too many active pods (max {MAX_ACTIVE_PODS})"));
            }
        }

        // Spawn tiny hardened sleeping Pod NetNS holder process (`unshare(CLONE_NEWNET) + lo UP`)
        let holder_pid = spawn_pod_netns_holder()?;
        if let Err(e) = self.cgroups.attach_pod_holder_pid(&pod_id, holder_pid) {
            terminate_pid_bounded(holder_pid, 300);
            return Err(format!("attach pod holder to cgroup failed: {e}"));
        }

        let has_relay = self.net_relay_cfg.lock().unwrap().is_some();
        let enable_tun = self.probe.has_netns_tun && has_relay;
        let pod_bridge_id = 0x10000u32.saturating_add(self.next_pod_seq.fetch_add(1, Ordering::Relaxed));
        let bridge = match OciNetBridge::start(
            pod_bridge_id,
            holder_pid,
            &[],
            Arc::clone(&self.dns_app_port),
            host_proxy_port,
            enable_tun,
            Arc::clone(&self.net_relay_cfg),
        ) {
            Ok(b) => Arc::new(b),
            Err(e) => {
                self.cgroups.kill_and_cleanup_pod(&pod_id);
                reap_pid_blocking(holder_pid);
                return Err(format!("start pod netns bridge failed: {e}"));
            }
        };

        let tun_active = bridge.tun_active;
        let display_name = if name.trim().is_empty() {
            pod_id.clone()
        } else {
            name.trim().to_string()
        };
        let state = Arc::new(PodState {
            pod_id: pod_id.clone(),
            name: display_name.clone(),
            holder_pid,
            bridge,
            members: Mutex::new(HashMap::new()),
            stopping: AtomicBool::new(false),
        });
        {
            let mut guard = self.pods.lock().unwrap();
            if self.shutting_down.load(Ordering::SeqCst) {
                state.bridge.stop();
                self.cgroups.kill_and_cleanup_pod(&pod_id);
                reap_pid_blocking(holder_pid);
                return Err("daemon is shutting down".into());
            }
            if guard.contains_key(&pod_id) {
                state.bridge.stop();
                self.cgroups.kill_and_cleanup_pod(&pod_id);
                reap_pid_blocking(holder_pid);
                return Err(format!("pod '{pod_id}' already exists"));
            }
            guard.insert(pod_id.clone(), state);
        }

        Ok(PodSummary {
            pod_id,
            name: display_name,
            holder_pid,
            member_ids: Vec::new(),
            service_hosts: Vec::new(),
            tun_active,
        })
    }

    pub fn list_pods(&self) -> Vec<PodSummary> {
        let pods: Vec<Arc<PodState>> = self.pods.lock().unwrap().values().cloned().collect();
        let mut out = Vec::with_capacity(pods.len());
        for p in pods {
            let mut member_ids: Vec<u32> = p.members.lock().unwrap().keys().copied().collect();
            member_ids.sort_unstable();
            out.push(PodSummary {
                pod_id: p.pod_id.clone(),
                name: p.name.clone(),
                holder_pid: p.holder_pid,
                member_ids,
                service_hosts: p.bridge.list_service_hosts(),
                tun_active: p.bridge.tun_active,
            });
        }
        out.sort_by(|a, b| a.pod_id.cmp(&b.pod_id));
        out
    }

    /// Stop an explicit Opt-In Pod: stops every member container cleanly first, then tears down
    /// the shared Pod bridge (`aegis0` TUN + DNS + egress), holder process, and cgroup slice!
    pub fn stop_pod(&self, pod_id: &str) -> Result<(), String> {
        let pod_opt = self.pods.lock().unwrap().get(pod_id).cloned();
        let Some(pod) = pod_opt else {
            self.cgroups.kill_and_cleanup_pod(pod_id);
            return Ok(());
        };

        // Mark stopping FIRST so no racing start_instance_inner can attach a new member to this dying Pod!
        pod.stopping.store(true, Ordering::SeqCst);
        loop {
            let member_ids: Vec<u32> = pod.members.lock().unwrap().keys().copied().collect();
            if member_ids.is_empty() {
                break;
            }
            for mid in member_ids {
                let _ = self.stop_instance(mid, 2500);
                // Ensure member entry is cleared even if stop_instance saw it already exited
                pod.members.lock().unwrap().remove(&mid);
            }
        }

        self.pods.lock().unwrap().remove(pod_id);
        pod.bridge.stop();
        self.cgroups.kill_and_cleanup_pod(pod_id);
        terminate_pid_bounded(pod.holder_pid, 300);
        Ok(())
    }

    pub fn stop_all_pods(&self) {
        let ids: Vec<String> = self.pods.lock().unwrap().keys().cloned().collect();
        for pid in ids {
            let _ = self.stop_pod(&pid);
        }
    }

    fn lifecycle_mutex(&self, id: u32) -> Arc<Mutex<()>> {
        let mut map = self.lifecycle_locks.lock().unwrap();
        Arc::clone(map.entry(id).or_insert_with(|| Arc::new(Mutex::new(()))))
    }

    pub fn is_volume_in_use(&self, volume_image_path: &str) -> bool {
        let target = fs::canonicalize(volume_image_path)
            .unwrap_or_else(|_| PathBuf::from(volume_image_path));
        self.mounted_volumes.lock().unwrap().contains_key(&target)
    }

    /// Validate and atomically acquire single-writer/single-mount OS `flock(LOCK_EX | LOCK_NB)`
    /// locks for all Named Volumes requested by an OCI container. Rolls back all acquired locks
    /// if any volume is already mounted (`VOLUME_BUSY`) or fails validation/e2fsck!
    fn acquire_oci_volumes(
        &self,
        inst_id: u32,
        inst_gen: u64,
        volumes: &[OciVolumeMount],
    ) -> Result<Vec<(String, String, bool)>, String> {
        if volumes.len() > 16 {
            return Err("too many named volumes per container (max 16)".into());
        }
        let mut seen_targets = HashSet::new();
        let mut seen_paths = HashSet::new();
        let mut acquired: Vec<(PathBuf, fs::File, String, bool)> = Vec::with_capacity(volumes.len());

        let res = (|| -> Result<(), String> {
            for vol in volumes {
                validate_volume_name(&vol.volume_name)?;
                let norm_target = validate_volume_target_path(&vol.target_path)?;
                if !seen_targets.insert(norm_target.clone()) {
                    return Err(format!("duplicate volume target path '{norm_target}'"));
                }
                let canon = validate_confined_volume_image_path(
                    &self.app_data_dir,
                    &vol.volume_image_path,
                )?;
                if !seen_paths.insert(canon.clone()) {
                    return Err(format!(
                        "VOLUME_BUSY: volume '{}' specified multiple times in same container",
                        vol.volume_name
                    ));
                }
                {
                    let guard = self.mounted_volumes.lock().unwrap();
                    if let Some((owner, _, _)) = guard.get(&canon) {
                        return Err(format!(
                            "VOLUME_BUSY: volume '{}' is already mounted by container #{owner}",
                            vol.volume_name
                        ));
                    }
                }
                let cpath = CString::new(canon.as_os_str().as_bytes())
                    .map_err(|_| "NUL in volume path".to_string())?;
                let fd = unsafe {
                    libc::open(
                        cpath.as_ptr(),
                        libc::O_RDWR | libc::O_CLOEXEC | libc::O_NOFOLLOW,
                    )
                };
                if fd < 0 {
                    return Err(format!(
                        "open volume '{}' failed: {}",
                        vol.volume_name,
                        std::io::Error::last_os_error()
                    ));
                }
                let lock_file = unsafe { fs::File::from_raw_fd(fd) };
                if unsafe { libc::flock(lock_file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0
                {
                    return Err(format!(
                        "VOLUME_BUSY: volume '{}' is locked by another writer",
                        vol.volume_name
                    ));
                }
                let _ = run_e2fsck(&canon.to_string_lossy());
                acquired.push((canon, lock_file, norm_target, vol.read_only));
            }
            Ok(())
        })();

        if let Err(e) = res {
            drop(acquired);
            return Err(e);
        }

        let mut mount_specs = Vec::with_capacity(acquired.len());
        let mut guard = self.mounted_volumes.lock().unwrap();
        // Double-check under lock so concurrent start_instance calls can NEVER both succeed!
        for (canon, _, _, _) in &acquired {
            if let Some((owner, _, _)) = guard.get(canon) {
                return Err(format!(
                    "VOLUME_BUSY: volume {} is already mounted by container #{owner}",
                    canon.display()
                ));
            }
        }
        for (canon, lock_file, norm_target, ro) in acquired {
            mount_specs.push((canon.to_string_lossy().into_owned(), norm_target, ro));
            guard.insert(canon, (inst_id, inst_gen, lock_file));
        }
        Ok(mount_specs)
    }

    /// Release Named Volume locks strictly belonging to `(inst_id, inst_gen)` so an old reaper can
    /// NEVER release or re-label volumes mounted by a newer generation of the same container ID!
    fn release_oci_volumes_for_gen(&self, inst_id: u32, inst_gen: u64) {
        let released: Vec<PathBuf> = {
            let mut guard = self.mounted_volumes.lock().unwrap();
            let keys: Vec<PathBuf> = guard
                .iter()
                .filter_map(|(k, (owner, gen, _))| {
                    if *owner == inst_id && *gen == inst_gen {
                        Some(k.clone())
                    } else {
                        None
                    }
                })
                .collect();
            for k in &keys {
                guard.remove(k); // Dropping File releases OS flock immediately!
            }
            keys
        };
        for p in released {
            restore_parent_selinux_context(&p.to_string_lossy());
        }
    }

    /// Verify a directory (non-symlink) is owned by root (0) or system (1000) and not group/world writable.
    fn is_root_or_system_unwritable_dir(dir: &Path) -> bool {
        let Ok(cpath) = CString::new(dir.as_os_str().as_bytes()) else {
            return false;
        };
        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        if unsafe { libc::lstat(cpath.as_ptr(), &mut st) } != 0 {
            return false;
        }
        (st.st_mode & libc::S_IFMT) == libc::S_IFDIR
            && (st.st_uid == 0 || st.st_uid == 1000)
            && (st.st_mode & 0o022) == 0
    }

    /// Verify a regular file (non-symlink) is owned by root (0) or system (1000) and not group/world writable.
    fn is_root_or_system_unwritable_reg(file: &Path) -> bool {
        let Ok(cpath) = CString::new(file.as_os_str().as_bytes()) else {
            return false;
        };
        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        if unsafe { libc::lstat(cpath.as_ptr(), &mut st) } != 0 {
            return false;
        }
        (st.st_mode & libc::S_IFMT) == libc::S_IFREG
            && (st.st_uid == 0 || st.st_uid == 1000)
            && (st.st_mode & 0o022) == 0
    }

    /// Verify that a canonicalized directory is either `aegisd`'s own startup `nativeLibraryDir`
    /// OR the PackageManager-owned `/data/app/[~~<rand>/]<pkg>-<rand>/lib/<abi>` directory created
    /// by a live APK upgrade (`adb install -r`) while `aegisd` stayed alive, with EVERY intermediate
    /// directory verified as root/system-owned and non-group/world-writable.
    fn is_trusted_pkg_native_lib_dir(&self, canon_dir: &Path) -> bool {
        if let Some(ref own_dir) = self.native_lib_dir {
            if canon_dir == own_dir.as_path() {
                return Self::is_root_or_system_unwritable_dir(canon_dir);
            }
        }
        let pkg = Path::new(&self.app_data_dir)
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("");
        if pkg.is_empty() {
            return false;
        }
        let Ok(rel) = canon_dir.strip_prefix("/data/app") else {
            return false;
        };
        let comps: Vec<&str> = rel
            .components()
            .filter_map(|c| c.as_os_str().to_str())
            .collect();
        // Exact PackageManager hierarchy:
        // Android 11+: /data/app/~~<rand>/<pkg>-<rand>/lib/<abi>  (4 components under /data/app)
        // Legacy:      /data/app/<pkg>-<rand>/lib/<abi>           (3 components under /data/app)
        let (pkg_comp, lib_comp, abi_comp) = match comps.as_slice() {
            [rand_dir, pkg_c, lib_c, abi_c] if rand_dir.starts_with("~~") => (*pkg_c, *lib_c, *abi_c),
            [pkg_c, lib_c, abi_c] => (*pkg_c, *lib_c, *abi_c),
            _ => return false,
        };
        if lib_comp != "lib" || !matches!(abi_comp, "arm64" | "arm64-v8a" | "x86_64") {
            return false;
        }
        let pkg_prefix = format!("{pkg}-");
        if !pkg_comp.starts_with(&pkg_prefix) {
            return false;
        }
        // Verify /data/app and EVERY intermediate directory down to <abi>
        let mut cur = PathBuf::from("/data/app");
        if !Self::is_root_or_system_unwritable_dir(&cur) {
            return false;
        }
        for comp in comps {
            cur.push(comp);
            if !Self::is_root_or_system_unwritable_dir(&cur) {
                return false;
            }
        }
        true
    }

    /// Anchor `helper_bin_dir` to `aegisd`'s own (or live-upgraded PackageManager-owned) `nativeLibraryDir`.
    /// Fail-Closed if `native_lib_dir` is unavailable, and returns the canonical `PathBuf` for downstream use!
    pub fn validate_helper_bin_dir(&self, dir: &str) -> Result<PathBuf, String> {
        let Some(ref own_dir) = self.native_lib_dir else {
            return Err("fail-closed: aegisd startup native_lib_dir is unavailable".into());
        };
        let canon = fs::canonicalize(dir)
            .map_err(|e| format!("invalid helper_bin_dir {dir}: {e}"))?;
        if !self.is_trusted_pkg_native_lib_dir(&canon) {
            return Err(format!(
                "helper_bin_dir {} must match trusted package nativeLibraryDir (startup: {})",
                canon.display(),
                own_dir.display()
            ));
        }
        Ok(canon)
    }

    /// Anchor `presenter_bin` strictly to `aegisd`'s own (or live-upgraded PackageManager-owned) `nativeLibraryDir`.
    /// Fail-Closed if `native_lib_dir` is unavailable, and returns the canonical `PathBuf` for downstream use!
    pub fn validate_presenter_bin(&self, bin: &str) -> Result<PathBuf, String> {
        let Some(ref own_dir) = self.native_lib_dir else {
            return Err("fail-closed: aegisd startup native_lib_dir is unavailable".into());
        };
        let canon = fs::canonicalize(bin)
            .map_err(|e| format!("invalid presenter_bin {bin}: {e}"))?;
        let fname = canon.file_name().and_then(|n| n.to_str()).unwrap_or("");
        let parent_ok = canon
            .parent()
            .map(|p| self.is_trusted_pkg_native_lib_dir(p))
            .unwrap_or(false);
        let file_ok = Self::is_root_or_system_unwritable_reg(&canon);
        if !parent_ok
            || !file_ok
            || (fname != "libaegis_presenter.so" && fname != "aegis-presenter")
        {
            return Err(format!(
                "presenter_bin {} must reside in trusted package nativeLibraryDir (startup: {})",
                canon.display(),
                own_dir.display()
            ));
        }
        Ok(canon)
    }

    /// Validate a trusted helper executable (e.g., libaegis_xlorie.so / libaegis_virgl.so) inside a canonical dir.
    fn validate_trusted_helper_exe(&self, candidate: &Path, expected_name: &str) -> Result<PathBuf, String> {
        let canon = fs::canonicalize(candidate)
            .map_err(|e| format!("canonicalize {} failed: {e}", candidate.display()))?;
        let fname = canon.file_name().and_then(|n| n.to_str()).unwrap_or("");
        let parent_ok = canon
            .parent()
            .map(|p| self.is_trusted_pkg_native_lib_dir(p))
            .unwrap_or(false);
        if fname != expected_name || !parent_ok || !Self::is_root_or_system_unwritable_reg(&canon) {
            return Err(format!(
                "untrusted helper executable rejected: {}",
                canon.display()
            ));
        }
        Ok(canon)
    }

    pub fn list_instances(&self) -> Vec<InstanceSummary> {
        let mut out: Vec<InstanceSummary> = {
            let guard = self.instances.lock().unwrap();
            guard
                .values()
                .map(|inst| {
                    let pids = self.cgroups.list_pids(inst.id);
                    let mem = self.cgroups.memory_usage_bytes(inst.id);
                    InstanceSummary {
                        id: inst.id,
                        name: inst.name.clone(),
                        state: inst.state,
                        lane_a_uid: inst.lane_a_uid,
                        security_tier: self.probe.security_tier,
                        leader_pid: Some(inst.leader_pid),
                        task_count: pids.len(),
                        memory_bytes: mem,
                        overlay_active: inst.overlay_delta_path.is_some(),
                        presenter_pid: inst.presenter_pid,
                        xlorie_pid: inst.xlorie_pid,
                        gpu_mode_active: inst.gpu_mode_active,
                        virgl_pid: inst.virgl_pid,
                        power_profile: inst.power_profile,
                        pid_ns_active: inst.pid_ns_active,
                        is_oci: inst.is_oci,
                        oci_network_mode: inst.oci_network_mode,
                        oci_ports: inst.oci_ports.clone(),
                        oci_uid_base: inst.oci_uid_range.map(|(b, _)| b),
                        oci_exit_code: None,
                        oci_restart_count: inst.oci_restart_count,
                        oci_crash_loop: false,
                        oci_pod_id: inst.oci_pod_id.clone(),
                        oci_service_name: inst.oci_service_name.clone(),
                        oci_tun_active: inst.oci_tun_active,
                        oci_health_status: *inst.oci_health_status.lock().unwrap(),
                        oci_health_failing_streak: inst
                            .oci_health_failing_streak
                            .load(Ordering::Relaxed),
                        oci_ctl_enabled: inst.oci_ctl_enabled,
                    }
                })
                .collect()
        };
        let live_ids: HashSet<u32> = out.iter().map(|s| s.id).collect();
        let exited = self.exited_oci_codes.lock().unwrap();
        for (&id, rec) in exited.iter() {
            if live_ids.contains(&id) {
                continue;
            }
            out.push(InstanceSummary {
                id,
                name: rec.name.clone(),
                state: InstanceState::Stopped,
                lane_a_uid: rec.lane_a_uid,
                security_tier: self.probe.security_tier,
                leader_pid: None,
                task_count: 0,
                memory_bytes: 0,
                overlay_active: false,
                presenter_pid: None,
                xlorie_pid: None,
                gpu_mode_active: GpuMode::Track3Software,
                virgl_pid: None,
                power_profile: PowerProfile::Balanced,
                pid_ns_active: false,
                is_oci: true,
                oci_network_mode: rec.oci_network_mode,
                oci_ports: rec.oci_ports.clone(),
                oci_uid_base: rec.oci_uid_base,
                oci_exit_code: Some(rec.exit_code),
                oci_restart_count: rec.restart_count,
                oci_crash_loop: rec.crash_loop,
                oci_pod_id: rec.oci_pod_id.clone(),
                oci_service_name: rec.oci_service_name.clone(),
                oci_tun_active: false,
                oci_health_status: None,
                oci_health_failing_streak: 0,
                oci_ctl_enabled: false,
            });
        }
        out
    }

    /// Returns true if `image_path` (canonicalized) is currently mounted as base or delta by ANY running instance.
    pub fn is_image_in_use(&self, image_path: &str) -> bool {
        let target = fs::canonicalize(image_path).unwrap_or_else(|_| PathBuf::from(image_path));
        let guard = self.instances.lock().unwrap();
        guard.values().any(|inst| {
            let base = fs::canonicalize(&inst.image_path)
                .unwrap_or_else(|_| PathBuf::from(&inst.image_path));
            if base == target {
                return true;
            }
            if let Some(ref dp) = inst.overlay_delta_path {
                let delta = fs::canonicalize(dp).unwrap_or_else(|_| PathBuf::from(dp));
                if delta == target {
                    return true;
                }
            }
            false
        })
    }

    pub fn start_instance(self: &Arc<Self>, params: StartInstanceParams) -> Result<InstanceSummary, String> {
        // Cancel any previous pending automatic restart sleeper for this instance ID
        if let Some(flag) = self.pending_restarts.lock().unwrap().remove(&params.id) {
            flag.store(true, Ordering::SeqCst);
        }
        self.start_instance_with_restart(params, OciRestartTracker::default(), None)
    }

    fn start_instance_with_restart(
        self: &Arc<Self>,
        mut params: StartInstanceParams,
        restart_tracker: OciRestartTracker,
        pending_cancel: Option<Arc<AtomicBool>>,
    ) -> Result<InstanceSummary, String> {
        let res = self.start_instance_inner(&mut params, restart_tracker, pending_cancel);
        zeroize_start_params(&mut params);
        res
    }

    fn start_instance_inner(
        self: &Arc<Self>,
        params: &mut StartInstanceParams,
        restart_tracker: OciRestartTracker,
        pending_cancel: Option<Arc<AtomicBool>>,
    ) -> Result<InstanceSummary, String> {
        let lc_mu = self.lifecycle_mutex(params.id);
        let _lc_guard = lc_mu.lock().unwrap();

        // Race-free shutdown & restart-cancellation check strictly UNDER lifecycle lock!
        if self.shutting_down.load(Ordering::SeqCst) {
            return Err("daemon is shutting down".into());
        }
        if let Some(ref cf) = pending_cancel {
            {
                let mut pr = self.pending_restarts.lock().unwrap();
                if pr.get(&params.id).map(|f| Arc::ptr_eq(f, cf)).unwrap_or(false) {
                    pr.remove(&params.id);
                }
            }
            if cf.load(Ordering::SeqCst) {
                return Err("automatic restart cancelled".into());
            }
        } else {
            // External start_instance: cancel any stale sleeper that raced before we grabbed _lc_guard
            if let Some(flag) = self.pending_restarts.lock().unwrap().remove(&params.id) {
                flag.store(true, Ordering::SeqCst);
            }
        }

        {
            let guard = self.instances.lock().unwrap();
            if guard.contains_key(&params.id) {
                return Err(format!("instance {} is already running", params.id));
            }
        }
        let inst_gen = self.next_inst_gen.fetch_add(1, Ordering::Relaxed);

        check_host_data_reserve()?;
        if !Path::new(&params.image_path).exists() {
            return Err(format!("image not found: {}", params.image_path));
        }

        // Run fast journal check before mounting base (and delta if OverlayFS checkpoint is active!)
        let _ = run_e2fsck(&params.image_path);
        let overlay_active = params
            .overlay_delta_path
            .as_deref()
            .map(|p| !p.is_empty() && Path::new(p).exists())
            .unwrap_or(false);
        if overlay_active {
            if let Some(ref dp) = params.overlay_delta_path {
                let _ = run_e2fsck(dp);
            }
        }

        let is_oci = params.oci.is_some();

        // M5a: Update App reverse-connect `AF_UNIX` net relay config if supplied with StartInstance
        if params.net_relay_sock_path.is_some() && params.net_relay_token.is_some() {
            self.update_net_relay(
                params.net_relay_sock_path.clone(),
                params.net_relay_token.clone(),
            )?;
        }

        // M5a: Validate strictly opt-in desktop `oci-ctl.sock` CLI config (NEVER enabled on OCI containers!)
        let enable_oci_ctl = if is_oci {
            false
        } else {
            params.enable_oci_ctl
        };
        if enable_oci_ctl {
            let tok_ok = params
                .oci_ctl_token
                .as_deref()
                .map(|t| t.len() >= 32)
                .unwrap_or(false);
            if !tok_ok {
                return Err("fail-closed: enable_oci_ctl requires >= 32-char oci_ctl_token".into());
            }
        }

        // Prepare per-instance host socket dir (owned by App, chmod 0755 so Lane A can traverse /run/aegis/host/)
        fs::create_dir_all(&params.host_socket_dir)
            .map_err(|e| format!("create host_socket_dir failed: {e}"))?;
        let dir_c = CString::new(params.host_socket_dir.as_str()).unwrap();
        unsafe {
            let _ = libc::chmod(dir_c.as_ptr(), 0o755);
        }
        // Only desktop instances need X11-unix/ and fb/ directories under ct_<id>/
        if !is_oci {
            let x11_dir = format!("{}/X11-unix", params.host_socket_dir);
            let _ = fs::create_dir_all(&x11_dir);
            if let Ok(xc) = CString::new(x11_dir.as_str()) {
                unsafe { let _ = libc::chmod(xc.as_ptr(), 0o1777); }
            }
            let fb_dir = format!("{}/fb", params.host_socket_dir);
            let _ = fs::create_dir_all(&fb_dir);
            let lane_a_uid_pre = instance_uid(params.id);
            if let Ok(fc) = CString::new(fb_dir.as_str()) {
                unsafe {
                    let _ = libc::chown(fc.as_ptr(), lane_a_uid_pre, lane_a_uid_pre);
                    let _ = libc::chmod(fc.as_ptr(), 0o755);
                }
            }
        }

        let validated_proxy_url = sanitize_proxy_url(params.proxy_url.clone())?;

        // M4 / M5a: Validate OCI spec, Pod membership, Healthcheck, & acquire exclusive Named Volume locks BEFORE fork!
        let mut oci_uid_range: Option<(u32, u32)> = None;
        let mut oci_isolated_net = false;
        let mut oci_vol_specs: Vec<(String, String, bool)> = Vec::new();
        let mut oci_cmd_argv: Vec<String> = Vec::new();
        let mut oci_pod_state: Option<Arc<PodState>> = None;
        let mut oci_pod_net_file: Option<fs::File> = None;
        let mut oci_service_name: Option<String> = None;
        let mut oci_healthcheck: Option<OciHealthCheckSpec> = None;
        let mut vol_guard = OciVolumeRollbackGuard {
            rt: self,
            inst_id: params.id,
            inst_gen,
            armed: false,
        };
        if let Some(ref mut oci) = params.oci {
            let uid_base = oci.oci_uid_base;
            let uid_max = uid_base.saturating_add(OCI_UID_BLOCK_SIZE - 1);
            if !is_valid_oci_uid_block(uid_base, uid_max) {
                return Err(format!("invalid OCI UID block {uid_base}..={uid_max}"));
            }
            // Validate & sanitize custom `-e` env BEFORE fork (never logs secret values!)
            oci.env = sanitize_oci_env(&oci.env, false)?;
            oci_cmd_argv.extend(oci.entrypoint.iter().cloned());
            oci_cmd_argv.extend(oci.cmd.iter().cloned());
            if oci_cmd_argv.is_empty() || oci_cmd_argv[0].is_empty() {
                return Err("OCI container requires a non-empty Entrypoint or Cmd".into());
            }
            if let Some(ref raw_pod_id) = oci.pod_id.clone().filter(|s| !s.trim().is_empty()) {
                validate_pod_id(raw_pod_id)?;
                if oci.network_mode != OciNetworkMode::IsolatedNetNs {
                    return Err("Pod member containers MUST use isolated_net_ns (host network refused)".into());
                }
                let pod = self
                    .pods
                    .lock()
                    .unwrap()
                    .get(raw_pod_id)
                    .cloned()
                    .ok_or_else(|| format!("pod '{raw_pod_id}' does not exist"))?;
                if pod.stopping.load(Ordering::SeqCst) {
                    return Err(format!("pod '{raw_pod_id}' is stopping"));
                }
                let ns_path = CString::new(format!("/proc/{}/ns/net", pod.holder_pid)).unwrap();
                let nfd = unsafe { libc::open(ns_path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
                if nfd < 0 {
                    return Err(format!(
                        "open pod '{}' netns failed: {}",
                        raw_pod_id,
                        std::io::Error::last_os_error()
                    ));
                }
                oci_pod_net_file = Some(unsafe { fs::File::from_raw_fd(nfd) });
                oci_pod_state = Some(pod);
                oci_isolated_net = true;
            } else if oci.network_mode == OciNetworkMode::IsolatedNetNs {
                if !self.probe.has_net_ns {
                    return Err("kernel does not support CLONE_NEWNET for isolated OCI networking".into());
                }
                oci_isolated_net = true;
            }
            if let Some(ref sname) = oci.service_name.clone().filter(|s| !s.trim().is_empty()) {
                let norm = validate_service_name(sname)?;
                oci_service_name = Some(norm);
            }
            if let Some(ref hc) = oci.healthcheck {
                let is_none = hc.test_cmd.first().map(|s| s.eq_ignore_ascii_case("NONE")).unwrap_or(false);
                if !is_none && (!hc.test_cmd.is_empty() || hc.tcp_port.is_some()) {
                    oci_healthcheck = Some(hc.clone());
                }
            }
            // Validate published port ranges up front before spawning (allow same port on TCP + UDP!)
            if oci.ports.len() > 32 {
                return Err("too many published OCI ports (max 32)".into());
            }
            let mut seen_hp = HashSet::new();
            for p in &oci.ports {
                if p.host_port < 1024 {
                    return Err(format!("privileged host port {} refused (must be >= 1024)", p.host_port));
                }
                if p.container_port == 0 {
                    return Err("OCI container_port must be >= 1".into());
                }
                if !seen_hp.insert((p.host_port, p.protocol)) {
                    return Err(format!(
                        "duplicate published host port {}/{:?}",
                        p.host_port, p.protocol
                    ));
                }
            }
            oci_vol_specs = self.acquire_oci_volumes(params.id, inst_gen, &oci.volumes)?;
            vol_guard.armed = true;
            oci_uid_range = Some((uid_base, uid_max));

            // Pre-create App-readable oci.log inside ct_<id>/ with native App UID + app_data_file MCS label!
            // Hardened against container symlink attack (`M45-A1-P0-1`):
            // - Never use Path::exists() or path-based chown/chmod (all follow symlinks!).
            // - Inspect via symlink_metadata; unlink any symlink or non-regular file;
            // - Open strictly with O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, verify S_ISREG via fstat,
            //   and operate strictly on the verified FD (`ftruncate`, `fchown`, `fchmod`)!
            let oci_log_host = format!("{}/oci.log", params.host_socket_dir);
            if let Ok(md) = fs::symlink_metadata(&oci_log_host) {
                if !md.file_type().is_file() {
                    let _ = fs::remove_file(&oci_log_host);
                }
            }
            let lc = CString::new(oci_log_host.as_str())
                .map_err(|_| "invalid oci.log path".to_string())?;
            let log_fd = unsafe {
                libc::open(
                    lc.as_ptr(),
                    libc::O_RDWR | libc::O_CREAT | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                    0o666,
                )
            };
            if log_fd < 0 {
                return Err(format!(
                    "open oci.log (O_NOFOLLOW) refused: {}",
                    std::io::Error::last_os_error()
                ));
            }
            let mut st: libc::stat = unsafe { std::mem::zeroed() };
            let is_reg = unsafe { libc::fstat(log_fd, &mut st) } == 0
                && (st.st_mode & libc::S_IFMT) == libc::S_IFREG;
            if !is_reg {
                unsafe { libc::close(log_fd); }
                return Err("oci.log is not a regular file (symlink/special rejected)".into());
            }
            // On fresh manual start (restart_count == 0), truncate log; preserve across auto-restarts!
            if restart_tracker.restart_count == 0 {
                unsafe { let _ = libc::ftruncate(log_fd, 0); }
            }
            unsafe {
                let _ = libc::fchown(log_fd, self.expected_app_uid, self.expected_app_uid);
                let _ = libc::fchmod(log_fd, 0o666);
                libc::close(log_fd);
            }
            restore_parent_selinux_context(&oci_log_host);
        }

        // Re-validate canonical helper_bin_dir & libaegis_virgl.so right before execution (zero TOCTOU!)
        // RAII vol_guard automatically releases any acquired Named Volumes on early return!
        let canon_helper_dir = self.validate_helper_bin_dir(&params.helper_bin_dir)?;
        let virgl_bin_canon = if is_oci {
            None
        } else {
            self.validate_trusted_helper_exe(
                &canon_helper_dir.join("libaegis_virgl.so"),
                "libaegis_virgl.so",
            )
            .ok()
        };
        let effective_gpu_mode = if is_oci {
            GpuMode::Track3Software
        } else {
            match params.gpu_mode {
                GpuMode::Track3Software => GpuMode::Track3Software,
                GpuMode::Track1AdrenoTurnip => {
                    if self.probe.has_kgsl {
                        GpuMode::Track1AdrenoTurnip
                    } else if virgl_bin_canon.is_some() {
                        GpuMode::Track2VirglVenus
                    } else {
                        GpuMode::Track3Software
                    }
                }
                GpuMode::Track2VirglVenus => {
                    if virgl_bin_canon.is_some() {
                        GpuMode::Track2VirglVenus
                    } else {
                        GpuMode::Track3Software
                    }
                }
                GpuMode::Auto => {
                    if !params.enable_gpu_passthrough {
                        GpuMode::Track3Software
                    } else if self.probe.has_kgsl {
                        GpuMode::Track1AdrenoTurnip
                    } else if virgl_bin_canon.is_some() {
                        GpuMode::Track2VirglVenus
                    } else {
                        GpuMode::Track3Software
                    }
                }
            }
        };

        // If Track 2 (VirGL/Venus) is active, launch upstream virgl_test_server in its own process group
        // AND attach it into dedicated cgroup v2 `/sys/fs/cgroup/aegis/helpers_<id>/` so ALL forked workers
        // inherit the slice and die atomically via cgroup.kill=1 on stop/uninstall!
        let mut virgl_pid: Option<i32> = None;
        if effective_gpu_mode == GpuMode::Track2VirglVenus {
            if let Some(ref vbin) = virgl_bin_canon {
                let virgl_sock = format!("{}/virgl.sock", params.host_socket_dir);
                let _ = fs::remove_file(&virgl_sock);
                match spawn_virgl_server(&vbin.to_string_lossy(), &virgl_sock) {
                    Ok(vp) => {
                        if let Err(e) = self.cgroups.attach_helper_pid(params.id, vp) {
                            eprintln!("[aegisd] warning: attach virgl pid {vp} to helpers cgroup failed: {e}");
                        }
                        virgl_pid = Some(vp);
                    }
                    Err(e) => eprintln!("[aegisd] Track 2 virgl_test_server warning: {e}"),
                }
            }
        }

        // Pre-compute container ICD JSON path & DRI presence for read-only external driver overlay
        let (driver_icd_in_container, driver_has_dri_so) = params
            .driver_overlay_dir
            .as_deref()
            .filter(|d| !d.is_empty() && Path::new(d).is_dir())
            .map(discover_driver_overlay)
            .unwrap_or((None, false));

        // Create Hybrid Cgroup slice & apply initial PowerProfile (Balanced / Performance / Server)
        let mem_active = self
            .cgroups
            .create_instance_slice(params.id, params.memory_limit_mb)?;
        let _ = self.cgroups.apply_power_profile(params.id, params.power_profile);

        let lane_a_uid = oci_uid_range.map(|(b, _)| b).unwrap_or_else(|| instance_uid(params.id));
        let use_pid_ns = self.probe.has_pid_ns;
        let use_l3_anchor = !is_oci && !use_pid_ns && self.probe.security_tier == SecurityTier::L3LandlockV6;

        // Snapshot host UID 0 PIDs before fork (for L1 OCI LaneBOciService static /proc PID bind-masks)
        let oci_host_root_pids = if is_oci && !use_pid_ns && self.probe.security_tier == SecurityTier::L1Stock515 {
            collect_host_uid0_pids(&HashSet::new())
        } else {
            Vec::new()
        };

        // Optional pipe for OCI CLONE_NEWNET bridge readiness (parent writes egress_port u16 after binding DNS/egress)
        let mut oci_net_sync_pipe = [-1i32; 2];
        if oci_isolated_net {
            if unsafe { libc::pipe2(oci_net_sync_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
                let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                return Err("pipe2 for OCI netns sync failed".into());
            }
        }

        // Optional socketpair for OCI LaneBOciService SECCOMP_RET_USER_NOTIF listener FD on L1/L2
        let need_oci_notif = is_oci
            && !use_pid_ns
            && matches!(
                self.probe.security_tier,
                SecurityTier::L1Stock515 | SecurityTier::L2LandlockFs
            );
        let mut oci_notif_pair = [-1i32; 2];
        if need_oci_notif {
            if unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    oci_notif_pair.as_mut_ptr(),
                )
            } != 0
            {
                if oci_net_sync_pipe[0] >= 0 {
                    unsafe {
                        libc::close(oci_net_sync_pipe[0]);
                        libc::close(oci_net_sync_pipe[1]);
                    }
                }
                let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                return Err("socketpair for OCI seccomp user_notif failed".into());
            }
        }

        // Ready pipe to report mount/pivot_root success/failure cleanly back to aegisd
        let mut ready_pipe = [0i32; 2];
        if unsafe { libc::pipe2(ready_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            if oci_net_sync_pipe[0] >= 0 {
                unsafe {
                    libc::close(oci_net_sync_pipe[0]);
                    libc::close(oci_net_sync_pipe[1]);
                }
            }
            if oci_notif_pair[0] >= 0 {
                unsafe {
                    libc::close(oci_notif_pair[0]);
                    libc::close(oci_notif_pair[1]);
                }
            }
            let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
            return Err("pipe2 failed".into());
        }

        // Optional socketpair for L3 aegis-anchor control channel
        let mut anchor_pair = [-1i32; 2];
        if use_l3_anchor {
            if unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    anchor_pair.as_mut_ptr(),
                )
            } != 0
            {
                unsafe {
                    libc::close(ready_pipe[0]);
                    libc::close(ready_pipe[1]);
                }
                let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                return Err("socketpair for aegis-anchor failed".into());
            }
        }

        // Optional socketpair to pass daemon-only `/mnt/ov_upper` dir FD back to aegisd for OverlayFS FITRIM
        let mut ov_fd_pair = [-1i32; 2];
        if overlay_active {
            let _ = unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    ov_fd_pair.as_mut_ptr(),
                )
            };
        }

        // Start aegis-sudo listener inside host_socket_dir/sudo.sock BEFORE spawning desktop container
        // (OCI containers never expose sudo.sock!)
        let sudo_sock_host = format!("{}/sudo.sock", params.host_socket_dir);
        let _ = fs::remove_file(&sudo_sock_host);
        let sudo_listener = if !is_oci {
            let l = match UnixListener::bind(&sudo_sock_host) {
                Ok(l) => l,
                Err(e) => {
                    unsafe {
                        libc::close(ready_pipe[0]);
                        libc::close(ready_pipe[1]);
                        if anchor_pair[0] >= 0 { libc::close(anchor_pair[0]); libc::close(anchor_pair[1]); }
                        if ov_fd_pair[0] >= 0 { libc::close(ov_fd_pair[0]); libc::close(ov_fd_pair[1]); }
                        if oci_net_sync_pipe[0] >= 0 { libc::close(oci_net_sync_pipe[0]); libc::close(oci_net_sync_pipe[1]); }
                        if oci_notif_pair[0] >= 0 { libc::close(oci_notif_pair[0]); libc::close(oci_notif_pair[1]); }
                    }
                    let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                    return Err(format!("bind sudo.sock failed: {e}"));
                }
            };
            let sudo_c = CString::new(sudo_sock_host.as_str()).unwrap();
            unsafe {
                let _ = libc::chmod(sudo_c.as_ptr(), 0o666);
            }
            let _ = l.set_nonblocking(true);
            Some(l)
        } else {
            None
        };

        // Start strictly opt-in oci-ctl.sock listener ONLY for desktop instances with enable_oci_ctl == true!
        let oci_ctl_sock_host = format!("{}/oci-ctl.sock", params.host_socket_dir);
        let _ = fs::remove_file(&oci_ctl_sock_host);
        let oci_ctl_listener = if enable_oci_ctl {
            let l = match UnixListener::bind(&oci_ctl_sock_host) {
                Ok(l) => l,
                Err(e) => {
                    unsafe {
                        libc::close(ready_pipe[0]);
                        libc::close(ready_pipe[1]);
                        if anchor_pair[0] >= 0 { libc::close(anchor_pair[0]); libc::close(anchor_pair[1]); }
                        if ov_fd_pair[0] >= 0 { libc::close(ov_fd_pair[0]); libc::close(ov_fd_pair[1]); }
                        if oci_net_sync_pipe[0] >= 0 { libc::close(oci_net_sync_pipe[0]); libc::close(oci_net_sync_pipe[1]); }
                        if oci_notif_pair[0] >= 0 { libc::close(oci_notif_pair[0]); libc::close(oci_notif_pair[1]); }
                    }
                    let _ = fs::remove_file(&sudo_sock_host);
                    let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                    return Err(format!("bind oci-ctl.sock failed: {e}"));
                }
            };
            let oc_c = CString::new(oci_ctl_sock_host.as_str()).unwrap();
            unsafe {
                let _ = libc::chmod(oc_c.as_ptr(), 0o666);
            }
            let _ = l.set_nonblocking(true);
            Some(l)
        } else {
            None
        };

        // Tier 2 (PID_NS) sync + real leader PID pipes (only created when kernel supports CONFIG_PID_NS=y)
        let mut pid_sync_pipe = [-1i32; 2];
        let mut pid_out_pipe = [-1i32; 2];
        if use_pid_ns {
            if unsafe { libc::pipe2(pid_sync_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
                || unsafe { libc::pipe2(pid_out_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0
            {
                unsafe {
                    libc::close(ready_pipe[0]);
                    libc::close(ready_pipe[1]);
                    if anchor_pair[0] >= 0 { libc::close(anchor_pair[0]); libc::close(anchor_pair[1]); }
                    if ov_fd_pair[0] >= 0 { libc::close(ov_fd_pair[0]); libc::close(ov_fd_pair[1]); }
                    if oci_net_sync_pipe[0] >= 0 { libc::close(oci_net_sync_pipe[0]); libc::close(oci_net_sync_pipe[1]); }
                    if oci_notif_pair[0] >= 0 { libc::close(oci_notif_pair[0]); libc::close(oci_notif_pair[1]); }
                    if pid_sync_pipe[0] >= 0 { libc::close(pid_sync_pipe[0]); libc::close(pid_sync_pipe[1]); }
                    if pid_out_pipe[0] >= 0 { libc::close(pid_out_pipe[0]); libc::close(pid_out_pipe[1]); }
                }
                let _ = fs::remove_file(&sudo_sock_host);
                let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                return Err("pipe2 for Tier 2 PID_NS failed".into());
            }
        }

        let pid = unsafe { libc::fork() };
        if pid < 0 {
            unsafe {
                libc::close(ready_pipe[0]);
                libc::close(ready_pipe[1]);
                if anchor_pair[0] >= 0 {
                    libc::close(anchor_pair[0]);
                    libc::close(anchor_pair[1]);
                }
                if ov_fd_pair[0] >= 0 {
                    libc::close(ov_fd_pair[0]);
                    libc::close(ov_fd_pair[1]);
                }
                if pid_sync_pipe[0] >= 0 { libc::close(pid_sync_pipe[0]); libc::close(pid_sync_pipe[1]); }
                if pid_out_pipe[0] >= 0 { libc::close(pid_out_pipe[0]); libc::close(pid_out_pipe[1]); }
                if oci_net_sync_pipe[0] >= 0 { libc::close(oci_net_sync_pipe[0]); libc::close(oci_net_sync_pipe[1]); }
                if oci_notif_pair[0] >= 0 { libc::close(oci_notif_pair[0]); libc::close(oci_notif_pair[1]); }
            }
            let _ = fs::remove_file(&sudo_sock_host);
            let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
            return Err("fork container leader failed".into());
        }

        if pid == 0 {
            unsafe {
                libc::close(ready_pipe[0]);
                if anchor_pair[0] >= 0 {
                    libc::close(anchor_pair[0]);
                }
                if ov_fd_pair[0] >= 0 {
                    libc::close(ov_fd_pair[0]);
                }
                if oci_net_sync_pipe[1] >= 0 {
                    libc::close(oci_net_sync_pipe[1]);
                }
                if oci_notif_pair[0] >= 0 {
                    libc::close(oci_notif_pair[0]);
                }
            }
            drop(sudo_listener);
            drop(oci_ctl_listener);

            if use_pid_ns {
                unsafe {
                    libc::close(pid_sync_pipe[1]);
                    libc::close(pid_out_pipe[0]);
                    let mut b = [0u8; 1];
                    let _ = libc::read(pid_sync_pipe[0], b.as_mut_ptr() as *mut libc::c_void, 1);
                    libc::close(pid_sync_pipe[0]);
                }
                if unsafe { libc::unshare(libc::CLONE_NEWPID) } != 0 {
                    let msg = format!("ERR:unshare(CLONE_NEWPID) failed: {}", std::io::Error::last_os_error());
                    unsafe {
                        let _ = libc::write(ready_pipe[1], msg.as_ptr() as *const libc::c_void, msg.len());
                        libc::close(ready_pipe[1]);
                        libc::close(pid_out_pipe[1]);
                        libc::_exit(1);
                    }
                }
                let gp = unsafe { libc::fork() };
                if gp < 0 {
                    let msg = "ERR:fork PID 1 leader failed";
                    unsafe {
                        let _ = libc::write(ready_pipe[1], msg.as_ptr() as *const libc::c_void, msg.len());
                        libc::close(ready_pipe[1]);
                        libc::close(pid_out_pipe[1]);
                        libc::_exit(1);
                    }
                }
                if gp > 0 {
                    let gp_bytes = gp.to_ne_bytes();
                    unsafe {
                        let _ = libc::write(pid_out_pipe[1], gp_bytes.as_ptr() as *const libc::c_void, 4);
                        libc::close(pid_out_pipe[1]);
                        libc::close(ready_pipe[1]);
                        libc::_exit(0);
                    }
                }
                unsafe { libc::close(pid_out_pipe[1]); }
            }

            // Wait briefly for parent to attach us into cgroup v2/v1 before exec
            let res = run_container_leader_child(
                &self.probe,
                &params,
                effective_gpu_mode,
                lane_a_uid,
                use_pid_ns,
                ready_pipe[1],
                if use_l3_anchor { Some(anchor_pair[1]) } else { None },
                if ov_fd_pair[1] >= 0 { Some(ov_fd_pair[1]) } else { None },
                &oci_vol_specs,
                &oci_cmd_argv,
                &oci_host_root_pids,
                validated_proxy_url.as_deref(),
                oci_pod_net_file.as_ref().map(|f| f.as_raw_fd()),
                if oci_net_sync_pipe[0] >= 0 { Some(oci_net_sync_pipe[0]) } else { None },
                if oci_notif_pair[1] >= 0 { Some(oci_notif_pair[1]) } else { None },
            );
            if let Err(e) = res {
                let msg = format!("ERR:{e}");
                unsafe {
                    let _ = libc::write(
                        ready_pipe[1],
                        msg.as_ptr() as *const libc::c_void,
                        msg.len(),
                    );
                    libc::close(ready_pipe[1]);
                    libc::_exit(1);
                }
            }
            unsafe { libc::_exit(0); }
        }

        // Parent (aegisd)
        drop(oci_pod_net_file);
        unsafe {
            libc::close(ready_pipe[1]);
            if anchor_pair[1] >= 0 {
                libc::close(anchor_pair[1]);
            }
            if ov_fd_pair[1] >= 0 {
                libc::close(ov_fd_pair[1]);
            }
            if oci_net_sync_pipe[0] >= 0 {
                libc::close(oci_net_sync_pipe[0]);
            }
            if oci_notif_pair[1] >= 0 {
                libc::close(oci_notif_pair[1]);
            }
            if pid_sync_pipe[0] >= 0 { libc::close(pid_sync_pipe[0]); }
            if pid_out_pipe[1] >= 0 { libc::close(pid_out_pipe[1]); }
        }

        // Immediately place leader (or Tier 2 intermediate fork) into Hybrid Cgroup
        if let Err(e) = self.cgroups.attach_pid(params.id, pid, !mem_active) {
            unsafe {
                let _ = libc::kill(pid, libc::SIGKILL);
                libc::close(ready_pipe[0]);
                if anchor_pair[0] >= 0 {
                    libc::close(anchor_pair[0]);
                }
                if ov_fd_pair[0] >= 0 {
                    libc::close(ov_fd_pair[0]);
                }
                if oci_net_sync_pipe[1] >= 0 {
                    libc::close(oci_net_sync_pipe[1]);
                }
                if oci_notif_pair[0] >= 0 {
                    libc::close(oci_notif_pair[0]);
                }
                if pid_sync_pipe[1] >= 0 { libc::close(pid_sync_pipe[1]); }
                if pid_out_pipe[0] >= 0 { libc::close(pid_out_pipe[0]); }
            }
            if let Some(vpid) = virgl_pid {
                kill_process_group(vpid);
            }
            let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
            reap_pid_blocking(pid);
            vol_guard.armed = false;
            self.release_oci_volumes_for_gen(params.id, inst_gen);
            restore_parent_selinux_context(&params.image_path);
            if overlay_active {
                if let Some(ref dp) = params.overlay_delta_path {
                    restore_parent_selinux_context(dp);
                }
            }
            let _ = fs::remove_file(&sudo_sock_host);
            return Err(e);
        }

        let leader_pid = if use_pid_ns {
            unsafe {
                let _ = libc::write(pid_sync_pipe[1], b"G".as_ptr() as *const libc::c_void, 1);
                libc::close(pid_sync_pipe[1]);
            }
            let mut pb = [0u8; 4];
            let mut off = 0usize;
            while off < 4 {
                let n = unsafe { libc::read(pid_out_pipe[0], pb[off..].as_mut_ptr() as *mut libc::c_void, 4 - off) };
                if n <= 0 { break; }
                off += n as usize;
            }
            unsafe {
                libc::close(pid_out_pipe[0]);
            }
            reap_pid_blocking(pid);
            if off == 4 { i32::from_ne_bytes(pb) } else { pid }
        } else {
            pid
        };

        // Wait for container mount + pivot_root (+ OCI user resolution) readiness
        let mut msg_buf = Vec::new();
        let mut chunk = [0u8; 256];
        loop {
            let n = unsafe {
                libc::read(
                    ready_pipe[0],
                    chunk.as_mut_ptr() as *mut libc::c_void,
                    chunk.len(),
                )
            };
            if n <= 0 {
                break;
            }
            msg_buf.extend_from_slice(&chunk[..n as usize]);
        }
        unsafe { libc::close(ready_pipe[0]); }

        let ov_upper_fd = if ov_fd_pair[0] >= 0 {
            let f = recv_single_fd(ov_fd_pair[0]).ok();
            unsafe { libc::close(ov_fd_pair[0]); }
            f
        } else {
            None
        };

        let ready_str = String::from_utf8_lossy(&msg_buf).to_string();
        let (ready_ok, oci_target_uid, oci_target_gid) = if ready_str == "OK" {
            (true, lane_a_uid, lane_a_uid)
        } else if let Some(ug_str) = ready_str.strip_prefix("OK:") {
            let mut parts = ug_str.trim().split(':');
            let u = parts
                .next()
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(lane_a_uid);
            let g = parts
                .next()
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(u);
            (true, u, g)
        } else {
            (false, lane_a_uid, lane_a_uid)
        };
        if !ready_ok {
            if let Some(fd) = ov_upper_fd {
                unsafe { libc::close(fd); }
            }
            if let Some(vpid) = virgl_pid {
                kill_process_group(vpid);
            }
            if oci_net_sync_pipe[1] >= 0 {
                unsafe { libc::close(oci_net_sync_pipe[1]); }
            }
            if oci_notif_pair[0] >= 0 {
                unsafe { libc::close(oci_notif_pair[0]); }
            }
            if anchor_pair[0] >= 0 {
                unsafe { libc::close(anchor_pair[0]); }
            }
            // Strict rollback order: kill cgroup & Mount NS -> reap leader -> unlock volumes -> restore SELinux!
            let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
            if !use_pid_ns {
                reap_pid_blocking(pid);
            }
            vol_guard.armed = false;
            self.release_oci_volumes_for_gen(params.id, inst_gen);
            restore_parent_selinux_context(&params.image_path);
            if overlay_active {
                if let Some(ref dp) = params.overlay_delta_path {
                    restore_parent_selinux_context(dp);
                }
            }
            let _ = fs::remove_file(&sudo_sock_host);
            let _ = fs::remove_file(&oci_ctl_sock_host);
            return Err(format!(
                "container start failed: {}",
                ready_str.strip_prefix("ERR:").unwrap_or(&ready_str)
            ));
        }

        // M4 / M5a: Wire CLONE_NEWNET bridge (either shared Pod bridge OR standalone per-container bridge
        // with optional pure-Rust `smoltcp` `aegis0` TUN outbound!) BEFORE unblocking OCI workload exec!
        let mut oci_net_bridge: Option<Arc<OciNetBridge>> = None;
        let mut oci_tun_active = false;
        let mut oci_pod_id: Option<String> = None;
        if oci_isolated_net {
            let ports = params
                .oci
                .as_ref()
                .map(|o| o.ports.as_slice())
                .unwrap_or(&[]);
            if let Some(ref pod) = oci_pod_state {
                // Pod member: check stopping + publish member's ports + register under pod.members lock!
                let join_err: Option<String> = if pod.stopping.load(Ordering::SeqCst) {
                    Some("pod is stopping".into())
                } else if let Err(e) = pod.bridge.publish_member_ports(params.id, ports) {
                    Some(e)
                } else {
                    let mut mguard = pod.members.lock().unwrap();
                    if pod.stopping.load(Ordering::SeqCst) {
                        drop(mguard);
                        pod.bridge.unpublish_member_ports(params.id);
                        Some("pod is stopping".into())
                    } else {
                        mguard.insert(params.id, oci_service_name.clone());
                        drop(mguard);
                        if let Some(ref sname) = oci_service_name {
                            pod.bridge.register_service_host(sname);
                        }
                        None
                    }
                };
                if let Some(e) = join_err {
                    unsafe {
                        libc::close(oci_net_sync_pipe[1]);
                        if oci_notif_pair[0] >= 0 {
                            libc::close(oci_notif_pair[0]);
                        }
                    }
                    let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                    if !use_pid_ns {
                        reap_pid_blocking(pid);
                    }
                    vol_guard.armed = false;
                    self.release_oci_volumes_for_gen(params.id, inst_gen);
                    restore_parent_selinux_context(&params.image_path);
                    return Err(format!("Pod '{}' join/port publish failed: {e}", pod.pod_id));
                }
                if let Some(hp) = extract_proxy_port(validated_proxy_url.as_deref()) {
                    if hp > 0 {
                        pod.bridge.update_host_proxy_port(hp);
                    }
                }
                let uid_tun_safe = oci_uid_range
                    .map(|(b, _)| is_oci_uid_block_tun_safe(b))
                    .unwrap_or(false);
                oci_tun_active = pod.bridge.tun_active && uid_tun_safe;
                oci_pod_id = Some(pod.pod_id.clone());
                let eport_bytes = pod.bridge.egress_port.to_ne_bytes();
                let sync_msg = [eport_bytes[0], eport_bytes[1], if oci_tun_active { 1 } else { 0 }];
                unsafe {
                    let _ = libc::write(
                        oci_net_sync_pipe[1],
                        sync_msg.as_ptr() as *const libc::c_void,
                        3,
                    );
                    libc::close(oci_net_sync_pipe[1]);
                }
                oci_net_bridge = Some(Arc::clone(&pod.bridge));
            } else {
                let host_proxy_port = extract_proxy_port(validated_proxy_url.as_deref()).unwrap_or(0);
                let has_relay = self.net_relay_cfg.lock().unwrap().is_some();
                let uid_tun_safe = oci_uid_range
                    .map(|(b, _)| is_oci_uid_block_tun_safe(b))
                    .unwrap_or(false);
                let enable_tun = self.probe.has_netns_tun && has_relay && uid_tun_safe;
                match OciNetBridge::start(
                    params.id,
                    leader_pid,
                    ports,
                    Arc::clone(&self.dns_app_port),
                    host_proxy_port,
                    enable_tun,
                    Arc::clone(&self.net_relay_cfg),
                ) {
                    Ok(bridge) => {
                        oci_tun_active = bridge.tun_active;
                        let eport_bytes = bridge.egress_port.to_ne_bytes();
                        let sync_msg = [
                            eport_bytes[0],
                            eport_bytes[1],
                            if oci_tun_active { 1 } else { 0 },
                        ];
                        unsafe {
                            let _ = libc::write(
                                oci_net_sync_pipe[1],
                                sync_msg.as_ptr() as *const libc::c_void,
                                3,
                            );
                            libc::close(oci_net_sync_pipe[1]);
                        }
                        oci_net_bridge = Some(Arc::new(bridge));
                    }
                    Err(e) => {
                        unsafe {
                            libc::close(oci_net_sync_pipe[1]);
                            if oci_notif_pair[0] >= 0 {
                                libc::close(oci_notif_pair[0]);
                            }
                        }
                        // Strict rollback order: kill cgroup & Mount NS -> reap leader -> unlock volumes -> restore SELinux!
                        let _ = self.cgroups.atomic_kill_and_cleanup(params.id, 0);
                        if !use_pid_ns {
                            reap_pid_blocking(pid);
                        }
                        vol_guard.armed = false;
                        self.release_oci_volumes_for_gen(params.id, inst_gen);
                        restore_parent_selinux_context(&params.image_path);
                        return Err(format!("OCI CLONE_NEWNET bridge setup failed: {e}"));
                    }
                }
            }
        }

        // Receive LaneBOciService SECCOMP_RET_USER_NOTIF listener FD asynchronously (safe even if non-root OCI user!)
        if need_oci_notif && oci_notif_pair[0] >= 0 {
            let nfd_sock = oci_notif_pair[0];
            let cg = Arc::clone(&self.cgroups);
            let inst_id = params.id;
            let range = oci_uid_range;
            let _ = thread::Builder::new()
                .name(format!("seccomp-oci-{inst_id}"))
                .spawn(move || {
                    match recv_single_fd(nfd_sock) {
                        Ok(notif_fd) => {
                            unsafe { libc::close(nfd_sock); }
                            serve_seccomp_notif(notif_fd, inst_id, cg, range);
                        }
                        Err(_) => {
                            unsafe { libc::close(nfd_sock); }
                        }
                    }
                });
        }

        let oci_network_mode = params.oci.as_ref().map(|o| o.network_mode);
        let oci_ports = params
            .oci
            .as_ref()
            .map(|o| o.ports.clone())
            .unwrap_or_default();
        let oci_restart_policy = params
            .oci
            .as_ref()
            .map(|o| o.restart_policy)
            .unwrap_or(OciRestartPolicy::No);
        let oci_env_sanitized = params
            .oci
            .as_ref()
            .map(|o| o.env.clone())
            .unwrap_or_default();
        // Keep running OCI StartInstanceParams in RAM (strictly zeroized on stop/Drop!) so both
        // `--restart` policy AND opt-in `aegis-oci restart <running>` work cleanly without persisting secrets!
        // IMPORTANT: strip `net_relay_sock_path`/`net_relay_token` from saved params so restarts ALWAYS
        // use the daemon's current global `self.net_relay_cfg` instead of overwriting it with a stale token!
        let oci_restart_params = if is_oci {
            let mut saved = params.clone();
            if let Some(ref mut s) = saved.net_relay_sock_path {
                zeroize_string(s);
            }
            if let Some(ref mut s) = saved.net_relay_token {
                zeroize_string(s);
            }
            saved.net_relay_sock_path = None;
            saved.net_relay_token = None;
            Some(Box::new(saved))
        } else {
            None
        };
        let cancel_restart = Arc::new(AtomicBool::new(false));
        let oci_restart_count = restart_tracker.restart_count;

        let initial_health_status = if oci_healthcheck.is_some() {
            Some(OciHealthStatus::Starting)
        } else {
            None
        };
        let oci_health_status = Arc::new(Mutex::new(initial_health_status));
        let oci_health_failing_streak = Arc::new(AtomicU32::new(0));
        let cancel_health = Arc::new(AtomicBool::new(false));

        let sudo_stop = Arc::new(AtomicBool::new(false));
        let sudo_inflight = Arc::new(AtomicUsize::new(0));
        let oci_ctl_stop = Arc::new(AtomicBool::new(false));
        let oci_ctl_inflight = Arc::new(AtomicUsize::new(0));
        let (oci_ctl_wake_rd, oci_ctl_wake_wr) = if oci_ctl_listener.is_some() {
            let mut wp = [-1i32; 2];
            if unsafe { libc::pipe2(wp.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } == 0 {
                (
                    Some(unsafe { fs::File::from_raw_fd(wp[0]) }),
                    Some(unsafe { fs::File::from_raw_fd(wp[1]) }),
                )
            } else {
                (None, None)
            }
        } else {
            (None, None)
        };
        let inst = RunningInstance {
            id: params.id,
            gen: inst_gen,
            name: params.name.clone(),
            state: InstanceState::Running,
            leader_pid,
            lane_a_uid,
            mem_controller_active: mem_active,
            image_path: params.image_path.clone(),
            overlay_delta_path: if overlay_active { params.overlay_delta_path.clone() } else { None },
            host_socket_dir: params.host_socket_dir.clone(),
            audio_token: params.audio_token.clone(),
            presenter_pid: None,
            xlorie_pid: None,
            gpu_mode_active: effective_gpu_mode,
            virgl_pid,
            driver_icd_in_container,
            driver_has_dri_so,
            sudo_policy: params.sudo_policy,
            sudo_token: params.sudo_token.clone(),
            proxy_url: validated_proxy_url,
            power_profile: params.power_profile,
            pid_ns_active: use_pid_ns,
            sudo_inflight: Arc::clone(&sudo_inflight),
            sudo_stop: Arc::clone(&sudo_stop),
            ov_upper_fd,
            anchor_ctrl_fd: if use_l3_anchor {
                Some(Arc::new(Mutex::new(anchor_pair[0])))
            } else {
                None
            },
            is_oci,
            oci_uid_range,
            oci_target_uid,
            oci_target_gid,
            oci_network_mode,
            oci_ports: oci_ports.clone(),
            oci_net_bridge,
            oci_pod_id: oci_pod_id.clone(),
            oci_service_name: oci_service_name.clone(),
            oci_tun_active,
            oci_health_status: Arc::clone(&oci_health_status),
            oci_health_failing_streak: Arc::clone(&oci_health_failing_streak),
            cancel_health: Arc::clone(&cancel_health),
            oci_restart_policy,
            oci_restart_count,
            started_at: Instant::now(),
            cancel_restart: Arc::clone(&cancel_restart),
            oci_env: oci_env_sanitized,
            oci_restart_params,
            oci_ctl_enabled: enable_oci_ctl,
            oci_ctl_token: if enable_oci_ctl { params.oci_ctl_token.clone() } else { None },
            oci_ctl_stop: Arc::clone(&oci_ctl_stop),
            oci_ctl_wake_wr: Mutex::new(oci_ctl_wake_wr),
            oci_ctl_inflight: Arc::clone(&oci_ctl_inflight),
        };

        // Local params copy is guaranteed volatile-zeroized by start_instance_with_restart() on all exit paths!
        let summary_id = params.id;
        let summary_name = params.name.clone();
        let summary_power = params.power_profile;

        {
            self.exited_oci_codes.lock().unwrap().remove(&summary_id);
            let mut guard = self.instances.lock().unwrap();
            guard.insert(summary_id, inst);
        }
        vol_guard.armed = false;

        // Spawn sudo proxy listener thread ONLY for desktop instances (never OCI containers!)
        if let Some(listener) = sudo_listener {
            let rt_clone = Arc::clone(self);
            let inst_id = summary_id;
            let _ = thread::Builder::new()
                .name(format!("sudo-ct-{inst_id}"))
                .spawn(move || {
                    serve_sudo_socket(rt_clone, inst_id, lane_a_uid, listener, sudo_stop);
                });
        }

        // Spawn strictly opt-in oci-ctl.sock listener ONLY for desktop instances with enable_oci_ctl == true!
        if let Some(ctl_listener) = oci_ctl_listener {
            let rt_clone = Arc::clone(self);
            let inst_id = summary_id;
            let _ = thread::Builder::new()
                .name(format!("ocictl-ct-{inst_id}"))
                .spawn(move || {
                    serve_oci_ctl_socket(
                        rt_clone,
                        inst_id,
                        lane_a_uid,
                        ctl_listener,
                        oci_ctl_stop,
                        oci_ctl_wake_rd,
                    );
                });
        }

        // M5a: Spawn unified OCI HEALTHCHECK monitor thread (NEVER auto-kills unhealthy containers!)
        if let Some(hc_spec) = oci_healthcheck {
            spawn_oci_health_monitor(
                Arc::clone(self),
                summary_id,
                inst_gen,
                oci_target_uid == 0,
                hc_spec,
                Arc::clone(&oci_health_status),
                Arc::clone(&oci_health_failing_streak),
                Arc::clone(&cancel_health),
            );
        }

        // For OCI containers, spawn a background reaper/watcher so if the workload exits cleanly or crashes,
        // its exit code is recorded, its stale leader_pid is REMOVED from self.instances, published ports are
        // synchronously released, Named Volume flocks are released, rootfs SELinux MCS label is restored,
        // and `--restart` policy (with exponential backoff 1s..60s + 5-crash/60s CrashLoopBackOff breaker) runs!
        if is_oci {
            let rt_reap = Arc::clone(self);
            let inst_id = summary_id;
            let mut tracker = restart_tracker;
            let _ = thread::Builder::new()
                .name(format!("reap-oci-{inst_id}"))
                .spawn(move || {
                    let code = if !use_pid_ns {
                        let mut st: libc::c_int = 0;
                        loop {
                            let w = unsafe { libc::waitpid(leader_pid, &mut st, 0) };
                            if w < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                                continue;
                            }
                            break;
                        }
                        if libc::WIFEXITED(st) {
                            libc::WEXITSTATUS(st)
                        } else if libc::WIFSIGNALED(st) {
                            128 + libc::WTERMSIG(st)
                        } else {
                            1
                        }
                    } else {
                        while Path::new(&format!("/proc/{leader_pid}")).exists() {
                            thread::sleep(Duration::from_millis(400));
                        }
                        0
                    };

                    // Serialize cleanup strictly against stop_instance() and start_instance() for this inst_id!
                    let pending_restart: Option<(u64, Box<StartInstanceParams>, Arc<AtomicBool>)> = {
                        let lc = rt_reap.lifecycle_mutex(inst_id);
                        let _lc_guard = lc.lock().unwrap();

                        let removed = {
                            let mut guard = rt_reap.instances.lock().unwrap();
                            if guard
                                .get(&inst_id)
                                .map(|i| i.gen == inst_gen && i.leader_pid == leader_pid)
                                .unwrap_or(false)
                            {
                                guard.remove(&inst_id)
                            } else {
                                None
                            }
                        };

                        if let Some(mut inst) = removed {
                            inst.cancel_health.store(true, Ordering::SeqCst);
                            if let Some(br) = inst.oci_net_bridge.take() {
                                if let Some(ref pid_id) = inst.oci_pod_id {
                                    // Shared Pod bridge: unpublish ONLY this member's ports & DNS name!
                                    br.unpublish_member_ports(inst_id);
                                    rt_reap.detach_pod_member(pid_id, inst_id, inst.oci_service_name.as_deref());
                                } else {
                                    br.stop();
                                }
                            }
                            let _ = rt_reap.cgroups.atomic_kill_and_cleanup(inst_id, 200);
                            rt_reap.release_oci_volumes_for_gen(inst_id, inst_gen);
                            restore_parent_selinux_context(&inst.image_path);

                            let cancelled = inst.cancel_restart.load(Ordering::SeqCst);
                            let policy_wants_restart = match inst.oci_restart_policy {
                                OciRestartPolicy::No => false,
                                OciRestartPolicy::OnFailure => code != 0,
                                OciRestartPolicy::UnlessStopped => true,
                            };

                            if !cancelled && policy_wants_restart {
                                if let Some(mut saved_params) = inst.oci_restart_params.take() {
                                    let now = Instant::now();
                                    let uptime = inst.started_at.elapsed();
                                    while let Some(&front) = tracker.recent_crashes.front() {
                                        if now.duration_since(front)
                                            > Duration::from_secs(OCI_CRASH_LOOP_WINDOW_SECS)
                                        {
                                            tracker.recent_crashes.pop_front();
                                        } else {
                                            break;
                                        }
                                    }
                                    if uptime >= Duration::from_secs(OCI_CRASH_LOOP_WINDOW_SECS)
                                        && code == 0
                                    {
                                        tracker.backoff_step = 0;
                                    }
                                    if code != 0 || uptime < Duration::from_secs(OCI_SHORT_RUN_SECS) {
                                        tracker.recent_crashes.push_back(now);
                                    }
                                    if tracker.recent_crashes.len() >= OCI_CRASH_LOOP_MAX_CRASHES {
                                        tracker.crash_loop = true;
                                        zeroize_start_params(&mut saved_params);
                                        rt_reap.exited_oci_codes.lock().unwrap().insert(
                                            inst_id,
                                            ExitedOciRecord {
                                                name: inst.name.clone(),
                                                lane_a_uid: inst.lane_a_uid,
                                                oci_uid_base: inst.oci_uid_range.map(|(b, _)| b),
                                                oci_network_mode: inst.oci_network_mode,
                                                oci_ports: inst.oci_ports.clone(),
                                                oci_pod_id: inst.oci_pod_id.clone(),
                                                oci_service_name: inst.oci_service_name.clone(),
                                                exit_code: code,
                                                restart_count: tracker.restart_count,
                                                crash_loop: true,
                                            },
                                        );
                                        None
                                    } else {
                                        let delay_secs =
                                            (1u64 << tracker.backoff_step.min(6)).min(60);
                                        tracker.restart_count =
                                            tracker.restart_count.saturating_add(1);
                                        tracker.backoff_step =
                                            tracker.backoff_step.saturating_add(1);
                                        rt_reap.exited_oci_codes.lock().unwrap().insert(
                                            inst_id,
                                            ExitedOciRecord {
                                                name: inst.name.clone(),
                                                lane_a_uid: inst.lane_a_uid,
                                                oci_uid_base: inst.oci_uid_range.map(|(b, _)| b),
                                                oci_network_mode: inst.oci_network_mode,
                                                oci_ports: inst.oci_ports.clone(),
                                                oci_pod_id: inst.oci_pod_id.clone(),
                                                oci_service_name: inst.oci_service_name.clone(),
                                                exit_code: code,
                                                restart_count: tracker.restart_count,
                                                crash_loop: false,
                                            },
                                        );
                                        let cflag = Arc::clone(&inst.cancel_restart);
                                        rt_reap
                                            .pending_restarts
                                            .lock()
                                            .unwrap()
                                            .insert(inst_id, Arc::clone(&cflag));
                                        Some((delay_secs, saved_params, cflag))
                                    }
                                } else {
                                    rt_reap.exited_oci_codes.lock().unwrap().insert(
                                        inst_id,
                                        ExitedOciRecord {
                                            name: inst.name.clone(),
                                            lane_a_uid: inst.lane_a_uid,
                                            oci_uid_base: inst.oci_uid_range.map(|(b, _)| b),
                                            oci_network_mode: inst.oci_network_mode,
                                            oci_ports: inst.oci_ports.clone(),
                                            oci_pod_id: inst.oci_pod_id.clone(),
                                            oci_service_name: inst.oci_service_name.clone(),
                                            exit_code: code,
                                            restart_count: tracker.restart_count,
                                            crash_loop: false,
                                        },
                                    );
                                    None
                                }
                            } else {
                                rt_reap.exited_oci_codes.lock().unwrap().insert(
                                    inst_id,
                                    ExitedOciRecord {
                                        name: inst.name.clone(),
                                        lane_a_uid: inst.lane_a_uid,
                                        oci_uid_base: inst.oci_uid_range.map(|(b, _)| b),
                                        oci_network_mode: inst.oci_network_mode,
                                        oci_ports: inst.oci_ports.clone(),
                                        oci_pod_id: inst.oci_pod_id.clone(),
                                        oci_service_name: inst.oci_service_name.clone(),
                                        exit_code: code,
                                        restart_count: tracker.restart_count,
                                        crash_loop: false,
                                    },
                                );
                                None
                            }
                        } else {
                            None
                        }
                    };

                    if let Some((delay_secs, mut saved_params, cflag)) = pending_restart {
                        let ticks = delay_secs * 10;
                        for _ in 0..ticks {
                            if cflag.load(Ordering::SeqCst)
                                || rt_reap.shutting_down.load(Ordering::SeqCst)
                            {
                                break;
                            }
                            thread::sleep(Duration::from_millis(100));
                        }
                        if cflag.load(Ordering::SeqCst)
                            || rt_reap.shutting_down.load(Ordering::SeqCst)
                        {
                            let mut pr = rt_reap.pending_restarts.lock().unwrap();
                            if pr.get(&inst_id).map(|f| Arc::ptr_eq(f, &cflag)).unwrap_or(false) {
                                pr.remove(&inst_id);
                            }
                            zeroize_start_params(&mut saved_params);
                            return;
                        }
                        // Keep `cflag` inside `pending_restarts` until `start_instance_inner` acquires
                        // `_lc_guard` and re-checks `cflag` + `shutting_down` (zero TOCTOU race!).
                        let restart_res = rt_reap.start_instance_with_restart(
                            *saved_params,
                            tracker,
                            Some(Arc::clone(&cflag)),
                        );
                        if restart_res.is_err()
                            && !cflag.load(Ordering::SeqCst)
                            && !rt_reap.shutting_down.load(Ordering::SeqCst)
                        {
                            if let Some(rec) =
                                rt_reap.exited_oci_codes.lock().unwrap().get_mut(&inst_id)
                            {
                                rec.crash_loop = true;
                            }
                        }
                    }
                });
        }

        Ok(InstanceSummary {
            id: summary_id,
            name: summary_name,
            state: InstanceState::Running,
            lane_a_uid,
            security_tier: self.probe.security_tier,
            leader_pid: Some(leader_pid),
            task_count: self.cgroups.list_pids(summary_id).len(),
            memory_bytes: self.cgroups.memory_usage_bytes(summary_id),
            overlay_active,
            presenter_pid: None,
            xlorie_pid: None,
            gpu_mode_active: effective_gpu_mode,
            virgl_pid,
            power_profile: summary_power,
            pid_ns_active: use_pid_ns,
            is_oci,
            oci_network_mode,
            oci_ports,
            oci_uid_base: oci_uid_range.map(|(b, _)| b),
            oci_exit_code: None,
            oci_restart_count,
            oci_crash_loop: false,
            oci_pod_id,
            oci_service_name,
            oci_tun_active,
            oci_health_status: initial_health_status,
            oci_health_failing_streak: 0,
            oci_ctl_enabled: enable_oci_ctl,
        })
    }

    fn detach_pod_member(&self, pod_id: &str, member_id: u32, service_name: Option<&str>) {
        if let Some(pod) = self.pods.lock().unwrap().get(pod_id).cloned() {
            let still_has_service = {
                let mut m = pod.members.lock().unwrap();
                m.remove(&member_id);
                if let Some(sname) = service_name {
                    m.values().any(|v| v.as_deref() == Some(sname))
                } else {
                    false
                }
            };
            if let Some(sname) = service_name {
                if !still_has_service {
                    pod.bridge.unregister_service_host(sname);
                }
            }
        }
    }

    pub fn stop_instance(&self, id: u32, graceful_ms: u64) -> Result<(), String> {
        // Cancel any pending `--restart` sleeper or armed restart flag BEFORE acquiring lifecycle lock!
        if let Some(flag) = self.pending_restarts.lock().unwrap().remove(&id) {
            flag.store(true, Ordering::SeqCst);
        }
        if let Some(inst) = self.instances.lock().unwrap().get(&id) {
            inst.cancel_restart.store(true, Ordering::SeqCst);
            inst.cancel_health.store(true, Ordering::SeqCst);
        }

        let lc_mu = self.lifecycle_mutex(id);
        let _lc_guard = lc_mu.lock().unwrap();

        // Re-cancel under lifecycle lock so no racing reap-oci sleeper can slip through!
        if let Some(flag) = self.pending_restarts.lock().unwrap().remove(&id) {
            flag.store(true, Ordering::SeqCst);
        }
        self.exited_oci_codes.lock().unwrap().remove(&id);
        let removed = {
            let mut guard = self.instances.lock().unwrap();
            guard.remove(&id)
        };
        if let Some(mut inst) = removed {
            inst.cancel_restart.store(true, Ordering::SeqCst);
            inst.cancel_health.store(true, Ordering::SeqCst);
            if let Some(ref mut p) = inst.oci_restart_params {
                zeroize_start_params(p);
            }
            if let Some(br) = inst.oci_net_bridge.take() {
                if let Some(ref pid_id) = inst.oci_pod_id {
                    br.unpublish_member_ports(id);
                    self.detach_pod_member(pid_id, id, inst.oci_service_name.as_deref());
                } else {
                    br.stop();
                }
            }
            if let Some(ppid) = inst.presenter_pid {
                terminate_pid_bounded(ppid, 500);
            }
            if let Some(xpid) = inst.xlorie_pid {
                terminate_pid_bounded(xpid, 500);
            }
            if let Some(vpid) = inst.virgl_pid {
                kill_process_group(vpid);
            }
            if let Some(ov_fd) = inst.ov_upper_fd {
                unsafe { libc::close(ov_fd); }
            }
            inst.sudo_stop.store(true, Ordering::SeqCst);
            inst.oci_ctl_stop.store(true, Ordering::SeqCst);
            if let Ok(mut wg) = inst.oci_ctl_wake_wr.lock() {
                if let Some(mut wr) = wg.take() {
                    let _ = wr.write_all(b"S");
                    drop(wr);
                }
            }
            if let Some(ref fd_lock) = inst.anchor_ctrl_fd {
                if let Ok(fd) = fd_lock.lock() {
                    unsafe { libc::close(*fd); }
                }
            }
            let _ = fs::remove_file(format!("{}/sudo.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/oci-ctl.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/virgl.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/dmabuf.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/.X0-lock", inst.host_socket_dir));
            // Clean root-owned Xlorie helper dirs (`.xaux` 0700 and `X11-unix` 01777) so
            // unprivileged App `deleteInstanceFiles` / `wipeAllVaultData` never hits EACCES!
            remove_non_symlink_subdir(&inst.host_socket_dir, ".xaux");
            remove_non_symlink_subdir(&inst.host_socket_dir, "X11-unix");

            self.cgroups.atomic_kill_and_cleanup(id, graceful_ms)?;
            // Reap ONLY this non-OCI instance's direct leader_pid (NEVER global waitpid(-1) which steals
            // exit statuses from concurrent OCI reapers, execs, or layer appliers!).
            if !inst.is_oci && !inst.pid_ns_active {
                let mut st: libc::c_int = 0;
                let _ = unsafe { libc::waitpid(inst.leader_pid, &mut st, libc::WNOHANG) };
            }
            // Release Named Volume OS flocks & restore parent SELinux MCS labels for THIS generation only!
            self.release_oci_volumes_for_gen(id, inst.gen);
            restore_parent_selinux_context(&inst.image_path);
            if let Some(ref delta) = inst.overlay_delta_path {
                restore_parent_selinux_context(delta);
            }
        } else {
            self.cgroups.atomic_kill_and_cleanup(id, graceful_ms)?;
        }
        Ok(())
    }

    pub fn is_running(&self, id: u32) -> bool {
        self.instances.lock().unwrap().contains_key(&id)
    }

    /// Safely copy a single SAF-staged host file into running container's `/home/aegis/Exchange/<safe_name>`.
    /// Hardened against both host path traversal AND container symlink privilege escalation:
    /// 1) Verifies `host_src_path` is a non-symlink regular file strictly inside `/data/user/0/<pkg>/` via O_NOFOLLOW + fstat.
    /// 2) Drops container child permanently to `lane_a_uid` (0 caps) + opens dirs/file with O_NOFOLLOW before writing.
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

        // 1. Validate host_src_path is strictly inside App's private data directory and is not a symlink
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

        let safe_name_c = CString::new(safe_name.as_str()).map_err(|_| "invalid filename".to_string())?;
        let mut p = [0i32; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return Err("pipe2 failed".into());
        }
        let cpid = unsafe { libc::fork() };
        if cpid == 0 {
            unsafe { libc::close(p[0]); }
            let res = (|| -> Result<String, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                // Permanently drop to unprivileged Lane A UID/GID (0 caps!) BEFORE touching /home/aegis!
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
                unsafe { libc::close(home_fd); }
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
                        libc::O_WRONLY | libc::O_CREAT | libc::O_TRUNC | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                        0o644,
                    )
                };
                unsafe { libc::close(ex_fd); }
                if dst_fd < 0 {
                    return Err(format!(
                        "create /home/aegis/Exchange/{safe_name} (O_NOFOLLOW) rejected: {}",
                        std::io::Error::last_os_error()
                    ));
                }
                let mut dst = unsafe { fs::File::from_raw_fd(dst_fd) };
                let mut buf = [0u8; 65536];
                loop {
                    let n = unsafe { libc::read(src_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
                    if n < 0 {
                        return Err(format!("read src failed: {}", std::io::Error::last_os_error()));
                    }
                    if n == 0 {
                        break;
                    }
                    dst.write_all(&buf[..n as usize]).map_err(|e| format!("write dst failed: {e}"))?;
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
        unsafe { libc::close(p[1]); }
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

    /// Launch crash-isolated `aegis-presenter` (`u:r:su:s0` / `u:r:ksu:s0`, `PR_SET_DUMPABLE=0`)
    /// connected inward to App's `display_sock_path` and reading container's `host_socket_dir` Xvfb/X11!
    /// Attached to `helpers_<id>` cgroup v2 and continuously reaped in a waiter thread (zero zombies!).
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
        // Re-validate and canonicalize presenter_bin right before spawn (eliminates symlink RCE / TOCTOU)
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

        // Wait boundedly for old presenter to exit BEFORE spawning new presenter so old presenter
        // can NEVER unlink new presenter's freshly bound dmabuf.sock!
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

        // Reap presenter immediately when it exits or crashes (eliminates Z [libaegis_presen] zombies!)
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
        // Kept alive across SurfaceView detach/rotation/presenter reconnects; atomically reaped on stop_instance!
        let xlorie_alive = existing_xlorie
            .map(|p| p > 1 && Path::new(&format!("/proc/{p}")).exists())
            .unwrap_or(false);
        if !xlorie_alive && !test_pattern {
            // Derive libaegis_xlorie.so STRICTLY from validated canonical presenter_bin's parent
            // (with full S_IFREG + root/system uid + non-writable verification; falls back to startup dir).
            let xlorie_bin_opt = canon_presenter
                .parent()
                .and_then(|d| {
                    self.validate_trusted_helper_exe(&d.join("libaegis_xlorie.so"), "libaegis_xlorie.so")
                        .ok()
                })
                .or_else(|| {
                    self.native_lib_dir.as_ref().and_then(|d| {
                        self.validate_trusted_helper_exe(&d.join("libaegis_xlorie.so"), "libaegis_xlorie.so")
                            .ok()
                    })
                });
            if let Some(xlorie_bin) = xlorie_bin_opt {
                {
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
        }
        Ok(ppid)
    }

    pub fn update_proxy_url(&self, id: u32, proxy_url: Option<String>) -> Result<(), String> {
        let validated = sanitize_proxy_url(proxy_url)?;
        let mut guard = self.instances.lock().unwrap();
        let inst = guard
            .get_mut(&id)
            .ok_or_else(|| format!("instance {id} is not running"))?;
        if let Some(ref br) = inst.oci_net_bridge {
            let host_port = extract_proxy_port(validated.as_deref()).unwrap_or(0);
            br.update_host_proxy_port(host_port);
        }
        if let Some(ref mut rp) = inst.oci_restart_params {
            rp.proxy_url = validated.clone();
        }
        inst.proxy_url = validated;
        Ok(())
    }

    pub fn set_power_profile(&self, id: u32, profile: PowerProfile) -> Result<(), String> {
        {
            let mut guard = self.instances.lock().unwrap();
            let inst = guard
                .get_mut(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            inst.power_profile = profile;
            if let Some(ref mut rp) = inst.oci_restart_params {
                rp.power_profile = profile;
            }
        }
        self.cgroups.apply_power_profile(id, profile)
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

    pub fn stop_all(&self, graceful_ms: u64) {
        // Flip global shutdown flag FIRST and cancel ALL live & pending restarts so none can revive!
        self.shutting_down.store(true, Ordering::SeqCst);
        {
            let mut pr = self.pending_restarts.lock().unwrap();
            for (_, flag) in pr.drain() {
                flag.store(true, Ordering::SeqCst);
            }
        }
        let ids: Vec<u32> = {
            let guard = self.instances.lock().unwrap();
            for inst in guard.values() {
                inst.cancel_restart.store(true, Ordering::SeqCst);
            }
            guard.keys().copied().collect()
        };
        for id in ids {
            let _ = self.stop_instance(id, graceful_ms);
        }
        self.stop_all_pods();
    }

    pub fn freeze_instance(&self, id: u32) -> Result<(), String> {
        self.cgroups.freeze(id)?;
        if let Some(inst) = self.instances.lock().unwrap().get_mut(&id) {
            inst.state = InstanceState::Frozen;
        }
        Ok(())
    }

    pub fn thaw_instance(&self, id: u32) -> Result<(), String> {
        self.cgroups.thaw(id)?;
        if let Some(inst) = self.instances.lock().unwrap().get_mut(&id) {
            inst.state = InstanceState::Running;
        }
        Ok(())
    }

    pub fn trim_instance(&self, id: u32) -> Result<u64, String> {
        let (leader_pid, ov_upper_fd) = {
            let guard = self.instances.lock().unwrap();
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} not running"))?;
            (inst.leader_pid, inst.ov_upper_fd)
        };
        // When single-layer OverlayFS is active, FITRIM on overlayfs "/" returns ENOTTY;
        // trim the daemon-held backing ext4 delta mount FD directly (zero exposure to container!).
        if let Some(fd) = ov_upper_fd {
            return fstrim_fd(fd);
        }
        // Pure ext4 rootfs: fork a tiny child that setns's into container Mount NS and runs FITRIM on "/"
        let mut p = [0i32; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return Err("pipe2 failed".into());
        }
        let cpid = unsafe { libc::fork() };
        if cpid == 0 {
            unsafe { libc::close(p[0]); }
            let r = (|| -> Result<u64, String> {
                enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                fstrim_path("/")
            })();
            let out = match r {
                Ok(n) => format!("OK:{n}"),
                Err(e) => format!("ERR:{e}"),
            };
            unsafe {
                let _ = libc::write(p[1], out.as_ptr() as *const libc::c_void, out.len());
                libc::close(p[1]);
                libc::_exit(0);
            }
        }
        unsafe { libc::close(p[1]); }
        let mut buf = [0u8; 256];
        let n = unsafe { libc::read(p[0], buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
        unsafe {
            libc::close(p[0]);
            let mut st: libc::c_int = 0;
            let _ = libc::waitpid(cpid, &mut st, 0);
        }
        let s = String::from_utf8_lossy(&buf[..n.max(0) as usize]);
        if let Some(v) = s.strip_prefix("OK:") {
            Ok(v.parse::<u64>().unwrap_or(0))
        } else {
            Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
        }
    }

    /// Execute a command inside Lane A (UID 60000+id) or Lane B (UID 0) capturing stdout & stderr.
    pub fn exec_command(
        self: &Arc<Self>,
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
                unsafe { libc::close(devnull_fd); }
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

    /// Spawn a process inside Lane A or Lane B wired to the provided [stdin, stdout, stderr] FDs.
    pub fn spawn_in_container(
        self: &Arc<Self>,
        id: u32,
        lane_b: bool,
        argv: &[String],
        cwd: &str,
        extra_env: &[String],
        stdio_fds: [RawFd; 3],
        set_ctty: bool,
    ) -> Result<SpawnHandle, String> {
        let (
            leader_pid,
            lane_a_uid,
            mem_active,
            anchor_fd,
            audio_token,
            gpu_mode,
            driver_icd,
            driver_has_dri_so,
            proxy_url,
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
            (
                inst.leader_pid,
                inst.lane_a_uid,
                inst.mem_controller_active,
                inst.anchor_ctrl_fd.clone(),
                inst.audio_token.clone(),
                inst.gpu_mode_active,
                inst.driver_icd_in_container.clone(),
                inst.driver_has_dri_so,
                inst.proxy_url.clone(),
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

        let mut merged_env: Vec<String> = Vec::new();
        // When transparent `smoltcp` `aegis0` TUN is active on an isolated OCI container, do NOT
        // forcibly inject HTTP_PROXY (raw TCP/UDP works transparently without proxy env!).
        let effective_proxy = match (
            proxy_url.as_deref(),
            oci_net_isolated,
            oci_egress_port,
            oci_tun_active,
        ) {
            (_, true, _, true) => None,
            (Some(u), true, Some(eport), false) => rewrite_proxy_url_for_netns(u, eport),
            (Some(u), false, _, _) => Some(u.to_string()),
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
        merged_env.extend(extra_env.iter().cloned());
        if !is_oci {
            merged_env.push("DISPLAY=:0".into());
            merged_env.push("AEGIS_AUDIO_SOCK=/run/aegis/host/pulse.sock".into());
            merged_env.push("AEGIS_DMABUF_SOCK=/run/aegis/host/dmabuf.sock".into());
            merged_env.push("MOZ_DISABLE_VAAPI=1".into());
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
        if let Some(ref atok) = audio_token {
            merged_env.push(format!("AEGIS_AUDIO_TOKEN={atok}"));
        }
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
                // Export BOTH Mesa loader & Gallium Zink variables (never LIBGL_ALWAYS_SOFTWARE on Track 1!)
                merged_env.push("MESA_LOADER_DRIVER_OVERRIDE=zink".into());
                merged_env.push("GALLIUM_DRIVER=zink".into());
                merged_env.push("TU_DEBUG=noconform".into());
                // Only pin VK_DRIVER_FILES / VK_ICD_FILENAMES when an explicit KGSL external driver
                // overlay is provided (stock distro freedreno_icd is built with msm-only and would
                // mask lvp_icd -> 0 Vulkan devices!).
                if let Some(ref icd) = driver_icd {
                    merged_env.push(format!("VK_DRIVER_FILES={icd}"));
                    merged_env.push(format!("VK_ICD_FILENAMES={icd}"));
                }
                // ONLY override LIBGL_DRIVERS_PATH when /run/aegis/drivers actually contains *_dri.so;
                // otherwise leave system zink_dri.so discoverable!
                if driver_has_dri_so {
                    merged_env.push("LIBGL_DRIVERS_PATH=/run/aegis/drivers".into());
                }
            }
            GpuMode::Track2VirglVenus => {
                merged_env.push("AEGIS_GPU_TRACK=track2_virgl".into());
                // Without host /dev/dri/renderD128, Mesa GLX/EGL uses drisw loader to instantiate GALLIUM_DRIVER=virpipe!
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

        // For non-root OCI containers, run non-Lane-B exec children (e.g. HEALTHCHECK / interactive shell)
        // under the container's real mapped `(oci_target_uid, oci_target_gid)` rather than `oci_uid_base`!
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

        // Validate & pre-allocate exec CStrings BEFORE fork() to minimize post-fork heap usage!
        let prepared = prepare_exec(argv, cwd, &merged_env, lane_b, exec_uid)?;

        // On L3 (Landlock ABI >= 6), delegate spawn to container's shared-domain aegis-anchor!
        if let Some(ctrl_lock) = anchor_fd {
            let ctrl_fd = *ctrl_lock.lock().unwrap();
            let res = spawn_via_l3_anchor(ctrl_fd, lane_b, argv, cwd, &merged_env, stdio_fds, set_ctty);
            for kv in &mut merged_env {
                zeroize_string(kv);
            }
            return res;
        }
        for kv in &mut merged_env {
            zeroize_string(kv);
        }

        // Snapshot existing host UID 0 PIDs BEFORE setns (for L1 static procfs PID bind-mask; skipped under Tier 2 PID_NS!)
        let host_root_pids = if !pid_ns_active
            && lane_b
            && self.probe.security_tier == SecurityTier::L1Stock515
        {
            collect_host_uid0_pids(&self.cgroups.list_pids(id))
        } else {
            Vec::new()
        };

        // Socketpair to pass SECCOMP_RET_USER_NOTIF listener FD back to aegisd supervisor thread
        // (On L3 without PID_NS, OCI Lane B exec children also use USER_NOTIF because they enter
        // via setns() outside the OCI leader's Landlock signal domain!)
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

        // Sync pipe so child waits for parent cgroup attach BEFORE running guest code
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
            // Wait for parent cgroup attachment
            let mut b = [0u8; 1];
            let _ = unsafe { libc::read(go_pipe[0], b.as_mut_ptr() as *mut libc::c_void, 1) };
            unsafe { libc::close(go_pipe[0]); }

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

        // Parent (aegisd)
        unsafe {
            libc::close(go_pipe[0]);
            if notif_pair[1] >= 0 {
                libc::close(notif_pair[1]);
            }
        }

        // Attach child to instance cgroup BEFORE unblocking child — fail-closed if attach fails!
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
            return Err(format!("fail-closed: attach child pid {pid} to cgroup failed: {e}"));
        }
        unsafe {
            let _ = libc::write(go_pipe[1], b"G".as_ptr() as *const libc::c_void, 1);
            libc::close(go_pipe[1]);
        }

        // Receive SECCOMP_RET_USER_NOTIF listener FD if Lane B L1/L2 and spawn dedicated supervisor thread
        if need_notif {
            match recv_single_fd(notif_pair[0]) {
                Ok(notif_fd) => {
                    unsafe { libc::close(notif_pair[0]); }
                    let cg = Arc::clone(&self.cgroups);
                    let _ = thread::Builder::new()
                        .name(format!("seccomp-ct-{id}"))
                        .spawn(move || serve_seccomp_notif(notif_fd, id, cg, oci_uid_range));
                }
                Err(_) => {
                    unsafe { libc::close(notif_pair[0]); }
                }
            }
        }

        Ok(SpawnHandle { pid, wait_fd: None })
    }

    /// Open an interactive PTY inside container `id` and reverse-connect to App's `pty_socket_path`.
    pub fn open_pty(
        self: &Arc<Self>,
        id: u32,
        pty_socket_path: String,
        cols: u16,
        rows: u16,
        shell: Option<String>,
    ) -> Result<(), String> {
        let (leader_pid, lane_a_uid, is_oci, oci_target_uid) = {
            let guard = self.instances.lock().unwrap();
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            (inst.leader_pid, inst.lane_a_uid, inst.is_oci, inst.oci_target_uid)
        };

        // Connect INWARD to App's listening PTY socket and verify SO_PEERCRED == expected_app_uid
        let mut sock = UnixStream::connect(&pty_socket_path)
            .map_err(|e| format!("reverse-connect pty socket {pty_socket_path} failed: {e}"))?;
        verify_peer_uid(sock.as_raw_fd(), self.expected_app_uid)?;

        // Allocate PTY master/slave inside container's private devpts via helper fork
        let pty_uid = if is_oci && oci_target_uid != 0 {
            oci_target_uid
        } else {
            lane_a_uid
        };
        let (master_fd, slave_fd) = allocate_container_pty(leader_pid, pty_uid, cols, rows)?;

        let sh = shell.unwrap_or_else(|| "/bin/sh".into());
        let argv = if is_oci { vec![sh] } else { vec![sh, "-l".into()] };
        let env = vec![
            "TERM=xterm-256color".into(),
            "COLORTERM=truecolor".into(),
        ];

        let child_handle = match self.spawn_in_container(
            id,
            false, // Always start interactive terminal in safe unprivileged UID
            &argv,
            if is_oci { "/" } else { "/home/aegis" },
            &env,
            [slave_fd, slave_fd, slave_fd],
            true,
        ) {
            Ok(h) => h,
            Err(e) => {
                unsafe {
                    libc::close(master_fd);
                    libc::close(slave_fd);
                }
                return Err(e);
            }
        };
        unsafe { libc::close(slave_fd); }

        // Spawn bidirectional PTY pump thread
        let _ = thread::Builder::new()
            .name(format!("pty-ct-{id}"))
            .spawn(move || {
                pump_pty_session(master_fd, &mut sock, child_handle);
            });

        Ok(())
    }
}

/// Set up isolated Mount NS (+ optional CLONE_NEWNET for OCI), synthetic /dev, RO /sys,
/// hidepid=2,gid=65533 /proc, Named Volumes, pivot_root, and launch either L3 shared-domain
/// aegis-anchor, OCI `LaneBOciService`/mapped-user `aegis-init`, or Lane A desktop `aegis-init`.
#[allow(clippy::too_many_arguments)]
fn run_container_leader_child(
    probe: &ProbeReport,
    params: &StartInstanceParams,
    effective_gpu_mode: GpuMode,
    lane_a_uid: u32,
    use_pid_ns: bool,
    ready_fd: RawFd,
    l3_anchor_ctrl: Option<RawFd>,
    ov_fd_send: Option<RawFd>,
    oci_vol_specs: &[(String, String, bool)],
    oci_cmd_argv: &[String],
    oci_host_root_pids: &[i32],
    host_proxy_url: Option<&str>,
    pod_net_fd: Option<RawFd>,
    oci_net_sync_rd: Option<RawFd>,
    oci_notif_send_fd: Option<RawFd>,
) -> Result<(), String> {
    let oci_spec = params.oci.as_ref();
    let oci_isolated_net = oci_spec
        .map(|o| o.network_mode == OciNetworkMode::IsolatedNetNs)
        .unwrap_or(false);

    // 1. New session & isolated Mount NS (+ UTS NS + Pod setns(CLONE_NEWNET) OR fresh unshare(CLONE_NEWNET)!)
    unsafe {
        let _ = libc::setsid();
    }
    let mut ns_flags = libc::CLONE_NEWNS;
    if probe.has_uts_ns {
        ns_flags |= libc::CLONE_NEWUTS;
    }
    if oci_isolated_net && pod_net_fd.is_none() {
        ns_flags |= libc::CLONE_NEWNET;
    }
    if unsafe { libc::unshare(ns_flags) } != 0 {
        return Err(format!("unshare failed: {}", std::io::Error::last_os_error()));
    }
    if let Some(pfd) = pod_net_fd {
        let rc = unsafe { libc::setns(pfd, libc::CLONE_NEWNET) };
        let err = std::io::Error::last_os_error();
        unsafe { libc::close(pfd); }
        if rc != 0 {
            return Err(format!("setns(pod_net_fd, CLONE_NEWNET) failed: {err}"));
        }
    } else if oci_isolated_net {
        bring_up_loopback()?;
    }
    if probe.has_uts_ns {
        let host = if oci_spec.is_some() {
            format!("oci-{}", params.id)
        } else {
            format!("aegis-{}", params.id)
        };
        unsafe {
            let _ = libc::sethostname(host.as_ptr() as *const libc::c_char, host.len());
        }
    }

    // Disconnect mount propagation completely from Android host
    let slash_c = CString::new("/").unwrap();
    if unsafe {
        libc::mount(
            std::ptr::null(),
            slash_c.as_ptr(),
            std::ptr::null(),
            libc::MS_REC | libc::MS_PRIVATE,
            std::ptr::null(),
        )
    } != 0
    {
        return Err("MS_PRIVATE failed".into());
    }

    // 2. Stage rootfs in private RAM tmpfs (/mnt inside our private NS only -> zero host EBUSY!)
    let tmpfs_c = CString::new("tmpfs").unwrap();
    let stage_c = CString::new("/mnt").unwrap();
    if unsafe {
        libc::mount(
            tmpfs_c.as_ptr(),
            stage_c.as_ptr(),
            tmpfs_c.as_ptr(),
            0,
            std::ptr::null(),
        )
    } != 0
    {
        return Err(format!("mount RAM stage tmpfs failed: {}", std::io::Error::last_os_error()));
    }

    let newroot = "/mnt/newroot";
    fs::create_dir_all(newroot).map_err(|e| format!("mkdir newroot: {e}"))?;

    // 3. Attach sparse ext4 -b 4096 image (or single-layer OverlayFS: base.img RO + delta.img RW!)
    //    Both layers live on pure ext4 loop devices -> 100% immune to host F2FS OverlayFS quirks!
    if let Some(ref delta_path) = params.overlay_delta_path.as_deref().filter(|p| !p.is_empty() && Path::new(p).exists()) {
        let lower_dir = "/mnt/ov_lower";
        let upper_mnt = "/mnt/ov_upper";
        fs::create_dir_all(lower_dir).map_err(|e| format!("mkdir ov_lower: {e}"))?;
        fs::create_dir_all(upper_mnt).map_err(|e| format!("mkdir ov_upper: {e}"))?;

        let (base_lfd, base_dev) = attach_loop_autoclear(&params.image_path)?;
        mount_ext4_loop_ro(&base_dev, lower_dir)?;
        unsafe { libc::close(base_lfd); }

        let (delta_lfd, delta_dev) = attach_loop_autoclear(delta_path)?;
        mount_ext4_loop(&delta_dev, upper_mnt)?;
        unsafe { libc::close(delta_lfd); }

        let upper_dir = format!("{upper_mnt}/upper");
        let work_dir = format!("{upper_mnt}/work");
        fs::create_dir_all(&upper_dir).map_err(|e| format!("mkdir ov upper: {e}"))?;
        fs::create_dir_all(&work_dir).map_err(|e| format!("mkdir ov work: {e}"))?;

        let ov_src = CString::new("overlay").unwrap();
        let ov_dst = CString::new(newroot).unwrap();
        // Android GKI ACK kernels default to override_creds=off, which breaks copy-up/whiteout/opaque dirs
        // with EPERM for non-CAP_SYS_ADMIN processes (Lane A & Lane B). Explicitly pass override_creds=on
        // (preserves ovl_permission() caller DAC checks!) and fall back ONLY on EINVAL (non-ACK kernels).
        let ov_opts_on = CString::new(format!(
            "lowerdir={lower_dir},upperdir={upper_dir},workdir={work_dir},override_creds=on"
        ))
        .unwrap();
        let mut ov_rc = unsafe {
            libc::mount(
                ov_src.as_ptr(),
                ov_dst.as_ptr(),
                ov_src.as_ptr(),
                0,
                ov_opts_on.as_ptr() as *const libc::c_void,
            )
        };
        if ov_rc != 0 {
            let err = std::io::Error::last_os_error();
            if err.raw_os_error() == Some(libc::EINVAL) {
                let ov_opts_plain = CString::new(format!(
                    "lowerdir={lower_dir},upperdir={upper_dir},workdir={work_dir}"
                ))
                .unwrap();
                ov_rc = unsafe {
                    libc::mount(
                        ov_src.as_ptr(),
                        ov_dst.as_ptr(),
                        ov_src.as_ptr(),
                        0,
                        ov_opts_plain.as_ptr() as *const libc::c_void,
                    )
                };
            }
        }
        if ov_rc != 0 {
            return Err(format!(
                "mount single-layer overlayfs failed: {}",
                std::io::Error::last_os_error()
            ));
        }

        // Send daemon-only O_RDONLY dir FD of `/mnt/ov_upper` back to aegisd before pivot_root detaches it,
        // so TrimInstance can punch holes on delta.img without exposing ov_upper to the container!
        if let Some(sfd) = ov_fd_send {
            let up_c = CString::new(upper_mnt).unwrap();
            let dir_fd = unsafe {
                libc::open(up_c.as_ptr(), libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC)
            };
            if dir_fd >= 0 {
                let _ = send_single_fd(sfd, dir_fd);
                unsafe { libc::close(dir_fd); }
            }
            unsafe { libc::close(sfd); }
        }
    } else {
        let (loop_fd, dev_path) = attach_loop_autoclear(&params.image_path)?;
        mount_ext4_loop(&dev_path, newroot)?;
        unsafe { libc::close(loop_fd); } // Kernel holds mount ref; AUTOCLEAR auto-detaches on NS exit!
    }

    // 3b. Mount single-writer Named Volumes inside container's private Mount NS BEFORE pivot_root
    for (vol_img, target_rel, read_only) in oci_vol_specs {
        let rel_trim = target_rel.trim_start_matches('/');
        let dst_path = crate::storage::resolve_confined_dest(Path::new(newroot), Path::new(rel_trim))?;
        // Re-validate the symlink-resolved guest path so an untrusted OCI image cannot redirect
        // e.g. `/data -> /etc` or `/data -> /proc` to replace protected system directories!
        let resolved_rel = dst_path
            .strip_prefix(Path::new(newroot))
            .map_err(|_| format!("volume target escaped newroot: {}", dst_path.display()))?;
        let resolved_guest = format!("/{}", resolved_rel.to_string_lossy().trim_start_matches('/'));
        validate_volume_target_path(&resolved_guest)?;
        if let Ok(m) = fs::symlink_metadata(&dst_path) {
            if m.file_type().is_symlink() {
                return Err(format!(
                    "volume target '{target_rel}' must not be a symlink (symlink redirection blocked)"
                ));
            }
            if !m.is_dir() {
                return Err(format!(
                    "volume target '{target_rel}' exists and is not a directory"
                ));
            }
        }
        fs::create_dir_all(&dst_path)
            .map_err(|e| format!("mkdir volume target {}: {e}", dst_path.display()))?;
        let (vfd, vdev) = attach_loop_autoclear(vol_img)?;
        if *read_only {
            mount_ext4_loop_ro(&vdev, &dst_path.to_string_lossy())?;
        } else {
            mount_ext4_loop(&vdev, &dst_path.to_string_lossy())?;
        }
        unsafe { libc::close(vfd); }
    }

    // 4. Populate synthetic minimal /dev (NO /dev/block/*, /dev/mem, /dev/binder!)
    //    Expose Adreno KGSL + dma_heap ONLY when Track 1 is active!
    setup_minimal_dev(newroot, effective_gpu_mode == GpuMode::Track1AdrenoTurnip)?;

    // 5. Mount independent per-superblock /proc with hidepid=2,gid=65533,nosuid,nodev,noexec
    //    On L1 (GKI 5.15) OCI services, mount RO procfs directly so /proc/*/mem write hits EROFS!
    let proc_dir = format!("{newroot}/proc");
    let _ = fs::create_dir_all(&proc_dir);
    let oci_l1_ro_proc = oci_spec.is_some()
        && !use_pid_ns
        && probe.security_tier == SecurityTier::L1Stock515;
    mount_hardened_proc(&proc_dir, oci_l1_ro_proc)?;

    // 6. Mount read-only masked /sys
    let sys_dir = format!("{newroot}/sys");
    let _ = fs::create_dir_all(&sys_dir);
    mount_hardened_sys(&sys_dir)?;

    // 7. Mount RAM /run + bind-mount RO helper binaries & single empty instance socket dir
    let run_dir = format!("{newroot}/run");
    let _ = fs::create_dir_all(&run_dir);
    mount_tmpfs(&run_dir, "mode=755,size=64M", false, false)?;
    let bin_dst = format!("{run_dir}/aegis/bin");
    let host_dst = format!("{run_dir}/aegis/host");
    fs::create_dir_all(&bin_dst).map_err(|e| format!("mkdir /run/aegis/bin: {e}"))?;
    fs::create_dir_all(&host_dst).map_err(|e| format!("mkdir /run/aegis/host: {e}"))?;

    // Pre-create /run/aegis/init.ready owned by lane_a_uid so Lane A aegis-init can write its PID cleanly
    let ready_file = format!("{run_dir}/aegis/init.ready");
    if fs::write(&ready_file, b"").is_ok() {
        if let Ok(rc) = CString::new(ready_file.as_str()) {
            unsafe {
                let _ = libc::chown(rc.as_ptr(), lane_a_uid, lane_a_uid);
                let _ = libc::chmod(rc.as_ptr(), 0o644);
            }
        }
    }

    // Bind-mount ONLY the single instance socket directory (never vault/ or parent!)
    bind_mount(&params.host_socket_dir, &host_dst, false, true)?;
    if oci_spec.is_none() {
        // Symlink /run/aegis/sudo.sock -> /run/aegis/host/sudo.sock (desktop instances only)
        let _ = std::os::unix::fs::symlink("/run/aegis/host/sudo.sock", format!("{run_dir}/aegis/sudo.sock"));
        // Bind-mount host_socket_dir/X11-unix directly onto real /tmp/.X11-unix directory
        // (X.Org xtrans rejects symlinks on /tmp/.X11-unix as a symlink-attack check; bind-mount is a real 1777 dir!)
        let tmp_dir = format!("{newroot}/tmp");
        let _ = fs::create_dir_all(&tmp_dir);
        if let Ok(tc) = CString::new(tmp_dir.as_str()) {
            unsafe { let _ = libc::chmod(tc.as_ptr(), 0o1777); }
        }
        let x11_host_src = format!("{}/X11-unix", params.host_socket_dir);
        let x11_dst = format!("{newroot}/tmp/.X11-unix");
        let _ = fs::remove_file(&x11_dst); // remove any legacy symlink
        let _ = fs::create_dir_all(&x11_dst);
        bind_mount(&x11_host_src, &x11_dst, false, true)?;
    } else {
        let tmp_dir = format!("{newroot}/tmp");
        let _ = fs::create_dir_all(&tmp_dir);
        if let Ok(tc) = CString::new(tmp_dir.as_str()) {
            unsafe { let _ = libc::chmod(tc.as_ptr(), 0o1777); }
        }
    }

    // Bind-mount read-only (but executable!) aegis-init, aegis-sudo, libaegis-sysvshm.so,
    // and strictly opt-in aegis-oci (ONLY when desktop instance has enable_oci_ctl == true!)
    for (src_name, dst_name) in [
        ("libaegis_init.so", "aegis-init"),
        ("libaegis_sudo.so", "aegis-sudo"),
        ("libaegis_oci.so", "aegis-oci"),
        ("libaegis_sysvshm.so", "libaegis-sysvshm.so"),
        ("aegis-init", "aegis-init"),
        ("aegis-sudo", "aegis-sudo"),
        ("aegis-oci", "aegis-oci"),
    ] {
        if oci_spec.is_some() && (dst_name == "aegis-sudo" || dst_name == "aegis-oci") {
            continue;
        }
        if dst_name == "aegis-oci" && !params.enable_oci_ctl {
            continue;
        }
        let src_p = format!("{}/{src_name}", params.helper_bin_dir);
        let dst_p = format!("{bin_dst}/{dst_name}");
        if Path::new(&src_p).exists() && !Path::new(&dst_p).exists() {
            let _ = fs::write(&dst_p, b"");
            let _ = bind_mount(&src_p, &dst_p, true, false);
        }
    }

    // Bind-mount optional read-only external GPU driver overlay (/run/aegis/drivers, never touches distro packages!)
    if let Some(ref drv_dir) = params.driver_overlay_dir.as_deref().filter(|d| !d.is_empty() && Path::new(d).is_dir()) {
        let drv_dst = format!("{run_dir}/aegis/drivers");
        let _ = fs::create_dir_all(&drv_dst);
        let _ = bind_mount(drv_dir, &drv_dst, true, false);
        if let Some(icd_json) = synthesize_driver_icd_json(drv_dir) {
            let _ = fs::write(format!("{run_dir}/aegis/drivers_icd.json"), icd_json);
        }
    }

    // Ensure /etc/resolv.conf points to 127.0.53.1
    let _ = fs::create_dir_all(format!("{newroot}/etc"));
    let _ = fs::remove_file(format!("{newroot}/etc/resolv.conf"));
    let _ = fs::write(format!("{newroot}/etc/resolv.conf"), "nameserver 127.0.53.1\n");

    // 8. pivot_root + detach old host root completely!
    let put_old = format!("{newroot}/.put_old");
    fs::create_dir_all(&put_old).map_err(|e| format!("mkdir .put_old: {e}"))?;
    let nr_c = CString::new(newroot).unwrap();
    let po_c = CString::new(put_old.as_str()).unwrap();
    if unsafe { libc::syscall(libc::SYS_pivot_root, nr_c.as_ptr(), po_c.as_ptr()) } != 0 {
        return Err(format!("pivot_root failed: {}", std::io::Error::last_os_error()));
    }
    if unsafe { libc::chdir(slash_c.as_ptr()) } != 0 {
        return Err("chdir(/) after pivot_root failed".into());
    }
    let old_in_new_c = CString::new("/.put_old").unwrap();
    if unsafe { libc::umount2(old_in_new_c.as_ptr(), libc::MNT_DETACH) } != 0 {
        return Err(format!("umount2(/.put_old) failed: {}", std::io::Error::last_os_error()));
    }
    let _ = fs::remove_dir("/.put_old");

    // Apply RLIMIT_NPROC anti-fork-bomb guardrail
    let lim = libc::rlimit {
        rlim_cur: RLIMIT_NPROC_DEFAULT,
        rlim_max: RLIMIT_NPROC_DEFAULT,
    };
    unsafe {
        let _ = libc::setrlimit(libc::RLIMIT_NPROC, &lim);
    }

    // Resolve & validate OCI Config.User BEFORE signalling "OK" to parent so poisoned idmaps or
    // unknown non-root usernames fail start_instance() synchronously & fail-closed!
    let oci_resolved_user = if let Some(oci) = oci_spec {
        let uid_base = oci.oci_uid_base;
        let uid_max = uid_base.saturating_add(OCI_UID_BLOCK_SIZE - 1);
        let (u, g) = resolve_oci_user_in_root(&oci.user, uid_base, uid_max)?;
        if !is_allowed_oci_uid(u, uid_base, uid_max) || !is_allowed_oci_gid(g, uid_base, uid_max) {
            return Err(format!(
                "fail-closed: resolved OCI user {u}:{g} outside safe block {uid_base}..={uid_max}"
            ));
        }
        Some((u, g, uid_base, uid_max))
    } else {
        None
    };

    // Notify parent aegisd that mount + pivot_root (+ CLONE_NEWNET loopback + OCI user validation) succeeded
    let ready_msg = if let Some((u, g, _, _)) = oci_resolved_user {
        format!("OK:{u}:{g}")
    } else {
        "OK".to_string()
    };
    unsafe {
        let _ = libc::write(
            ready_fd,
            ready_msg.as_ptr() as *const libc::c_void,
            ready_msg.len(),
        );
        libc::close(ready_fd);
    }

    // 9-OCI (M4 v1.1 / M5a v1.2a): Hardened Native OCI Runner (`LaneBOciService` or mapped non-root Lane A)
    if let (Some(oci), Some((target_uid, target_gid, uid_base, uid_max))) = (oci_spec, oci_resolved_user) {
        // Wait for parent to bind CLONE_NEWNET DNS + Egress + optional `aegis0` TUN before launching OCI workload!
        let mut egress_port: u16 = 0;
        let mut tun_active = false;
        if let Some(sync_rd) = oci_net_sync_rd {
            let mut pb = [0u8; 3];
            let mut off = 0usize;
            while off < 3 {
                let n = unsafe {
                    libc::read(
                        sync_rd,
                        pb[off..].as_mut_ptr() as *mut libc::c_void,
                        3 - off,
                    )
                };
                if n <= 0 {
                    unsafe { libc::close(sync_rd); }
                    return Err("parent aborted OCI netns bridge setup".into());
                }
                off += n as usize;
            }
            unsafe { libc::close(sync_rd); }
            egress_port = u16::from_ne_bytes([pb[0], pb[1]]);
            tun_active = pb[2] != 0;
        }

        // On L1 (GKI 5.15) root OCI workload, static bind-mask all host UID 0 PID dirs in /proc!
        if target_uid == 0 && !use_pid_ns && probe.security_tier == SecurityTier::L1Stock515 {
            mask_host_uid0_proc_dirs(oci_host_root_pids);
        }

        // Preserve oci_notif_send_fd cleanly at fd 3 BEFORE close_range!
        let keep_notif = if target_uid == 0 {
            if let Some(nfd) = oci_notif_send_fd {
                if nfd != 3 {
                    let duped = unsafe { libc::fcntl(nfd, libc::F_DUPFD_CLOEXEC, 10) };
                    unsafe { libc::close(nfd); }
                    if duped >= 0 {
                        unsafe {
                            let _ = libc::dup2(duped, 3);
                            libc::close(duped);
                        }
                        3
                    } else {
                        -1
                    }
                } else {
                    3
                }
            } else {
                -1
            }
        } else {
            if let Some(nfd) = oci_notif_send_fd {
                unsafe { libc::close(nfd); }
            }
            -1
        };

        // Redirect leader stdio to /dev/null (aegis-init captures workload stdout/stderr into /run/aegis/host/oci.log)
        let devnull_c = CString::new("/dev/null").unwrap();
        let dn = unsafe { libc::open(devnull_c.as_ptr(), libc::O_RDWR) };
        if dn >= 0 {
            unsafe {
                let _ = libc::dup2(dn, 0);
                let _ = libc::dup2(dn, 1);
                let _ = libc::dup2(dn, 2);
                if dn > 2 {
                    libc::close(dn);
                }
            }
        }
        if keep_notif >= 0 {
            close_fds_from(4);
        } else {
            close_fds_from(3);
        }

        // When transparent `smoltcp` `aegis0` TUN is active, do NOT forcibly inject HTTP_PROXY
        // so raw TCP/UDP workloads work natively without proxy env interference!
        let effective_proxy = if oci_isolated_net && tun_active {
            None
        } else if oci_isolated_net && egress_port > 0 {
            host_proxy_url.and_then(|u| rewrite_proxy_url_for_netns(u, egress_port))
        } else {
            host_proxy_url.map(|u| u.to_string())
        };

        // Build clean OCI environment (strip any pre-existing proxy vars before injecting AegisBox proxy
        // so glibc/musl getenv() never returns an earlier empty/stale HTTP_PROXY entry!)
        let mut env_list: Vec<String> = Vec::new();
        let mut has_path = false;
        let mut has_ld_preload = false;
        for kv in &oci.env {
            if let Some((k, _)) = kv.split_once('=') {
                if effective_proxy.is_some()
                    && matches!(
                        k.to_ascii_uppercase().as_str(),
                        "HTTP_PROXY" | "HTTPS_PROXY" | "ALL_PROXY" | "NO_PROXY"
                    )
                {
                    continue;
                }
                if k == "PATH" {
                    has_path = true;
                }
                if k == "LD_PRELOAD" {
                    has_ld_preload = true;
                }
                env_list.push(kv.clone());
            }
        }
        if !has_path {
            env_list.push("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".into());
        }
        env_list.push(format!("AEGIS_PAGE_SIZE={}", probe.page_size));
        env_list.push("AEGIS_OCI=1".into());
        if !probe.has_sysvipc && !has_ld_preload && Path::new("/run/aegis/bin/libaegis-sysvshm.so").exists() {
            env_list.push("LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so".into());
        }
        if let Some(ref purl) = effective_proxy {
            env_list.push(format!("HTTP_PROXY={purl}"));
            env_list.push(format!("HTTPS_PROXY={purl}"));
            env_list.push(format!("ALL_PROXY={purl}"));
            env_list.push(format!("http_proxy={purl}"));
            env_list.push(format!("https_proxy={purl}"));
            env_list.push(format!("all_proxy={purl}"));
            env_list.push("NO_PROXY=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1".into());
            env_list.push("no_proxy=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1".into());
        }

        // Assemble aegis-init OCI supervisor argv:
        // /run/aegis/bin/aegis-init --oci-log /run/aegis/host/oci.log [--workdir <dir>] -- <entrypoint...> <cmd...>
        let mut init_argv: Vec<String> = vec![
            "/run/aegis/bin/aegis-init".into(),
            "--oci-log".into(),
            "/run/aegis/host/oci.log".into(),
        ];
        if !oci.working_dir.trim().is_empty() {
            init_argv.push("--workdir".into());
            init_argv.push(oci.working_dir.trim().to_string());
        }
        init_argv.push("--".into());
        init_argv.extend(oci_cmd_argv.iter().cloned());

        let c_args: Vec<CString> = init_argv
            .iter()
            .map(|s| CString::new(s.as_str()).unwrap_or_else(|_| CString::new("").unwrap()))
            .collect();
        let c_envs: Vec<CString> = env_list
            .iter()
            .map(|s| CString::new(s.as_str()).unwrap_or_else(|_| CString::new("").unwrap()))
            .collect();

        // Apply permanent capability drops, Landlock (L2/L3, with SCOPE_SIGNAL on L3 when !use_pid_ns!),
        // and Seccomp (LaneBOciService or LaneA)!
        let oci_scope_signal = !use_pid_ns && probe.landlock_abi >= 6;
        if target_uid == 0 {
            drop_to_lane_b_oci()?;
            if probe.landlock_abi >= 1 {
                apply_container_landlock(probe.landlock_abi, oci_scope_signal, probe.landlock_abi >= 6)?;
            }
            let use_unotify = keep_notif >= 0;
            let profile = SeccompProfile::LaneBOciService {
                uid_base,
                uid_max,
                use_user_notif: use_unotify,
            };
            if let Some(listener_fd) = install_seccomp(profile)? {
                let _ = send_single_fd(keep_notif, listener_fd);
                unsafe {
                    libc::close(listener_fd);
                    libc::close(keep_notif);
                }
            } else if keep_notif >= 0 {
                unsafe { libc::close(keep_notif); }
            }
        } else {
            if !is_allowed_oci_uid(target_uid, uid_base, uid_max)
                || !is_allowed_oci_gid(target_gid, uid_base, uid_max)
            {
                return Err(format!(
                    "fail-closed: target OCI user {target_uid}:{target_gid} outside {uid_base}..={uid_max}"
                ));
            }
            let gids = if target_gid == AID_INET_GID {
                vec![AID_INET_GID]
            } else {
                vec![target_gid, AID_INET_GID]
            };
            drop_to_lane_a(target_uid, &gids)?;
            if probe.landlock_abi >= 1 {
                apply_container_landlock(probe.landlock_abi, oci_scope_signal, probe.landlock_abi >= 6)?;
            }
            install_seccomp(SeccompProfile::LaneA)?;
        }

        let mut ptr_args: Vec<*const libc::c_char> = c_args.iter().map(|s| s.as_ptr()).collect();
        ptr_args.push(std::ptr::null());
        let mut ptr_envs: Vec<*const libc::c_char> = c_envs.iter().map(|s| s.as_ptr()).collect();
        ptr_envs.push(std::ptr::null());
        unsafe {
            libc::execve(c_args[0].as_ptr(), ptr_args.as_ptr(), ptr_envs.as_ptr());
        }
        return Err(format!(
            "exec OCI aegis-init failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // 9A. L3 (Landlock ABI >= 6): become shared-domain aegis-anchor!
    if let Some(ctrl_fd) = l3_anchor_ctrl {
        set_non_dumpable();
        // Keep ctrl_fd at fd 3, close everything else >= 4
        if ctrl_fd != 3 {
            unsafe {
                let _ = libc::dup2(ctrl_fd, 3);
            }
        }
        close_fds_from(4);
        // Apply container-shared Landlock ABI v6 domain (FS + SCOPE_SIGNAL + SCOPE_ABSTRACT_UNIX_SOCKET)
        set_no_new_privs()?;
        apply_container_landlock(probe.landlock_abi, true, true)?;
        // Permanently drop host-dangerous caps on the anchor while keeping ONLY CAP_SETPCAP so
        // forked Lane A & Lane B children can PR_CAPBSET_DROP their own bounding sets cleanly!
        drop_to_l3_anchor()?;

        // Spawn Lane A aegis-init child inside this shared Landlock domain and reap it if it exits
        let init_pid = unsafe { libc::fork() };
        if init_pid == 0 {
            unsafe { libc::close(3); }
            let _ = exec_lane_a_init(lane_a_uid);
            unsafe { libc::_exit(1); }
        }
        if init_pid > 0 {
            let _ = thread::spawn(move || {
                let mut st: libc::c_int = 0;
                let _ = unsafe { libc::waitpid(init_pid, &mut st, 0) };
            });
        }
        // Serve L3 anchor spawn requests on fd 3
        run_l3_anchor_loop(3, lane_a_uid);
        return Ok(());
    }

    // 9B. Tier 2 (PID_NS active + opt-in systemd): boot native /sbin/init (systemd) as PID 1 Fail-Closed!
    if use_pid_ns && params.enable_systemd {
        let systemd_bin = if Path::new("/lib/systemd/systemd").exists() {
            Some("/lib/systemd/systemd")
        } else if Path::new("/sbin/init").exists() {
            Some("/sbin/init")
        } else {
            None
        };
        if let Some(sb) = systemd_bin {
            close_fds_from(3);
            drop_to_lane_b()?;
            if probe.landlock_abi >= 1 {
                apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
            }
            install_seccomp(SeccompProfile::LaneBL3Static)?;
            let prog = CString::new(sb).unwrap();
            let argv = [prog.as_ptr(), std::ptr::null()];
            unsafe { libc::execv(prog.as_ptr(), argv.as_ptr()); }
            return Err(format!(
                "exec Tier 2 PID 1 {sb} failed: {}",
                std::io::Error::last_os_error()
            ));
        }
    }

    // 9C. L1/L2 (GKI 5.15-6.6): drop directly into unprivileged Lane A aegis-init (zero elevated anchor in container!)
    close_fds_from(3);
    exec_lane_a_init(lane_a_uid)
}

fn exec_lane_a_init(lane_a_uid: u32) -> Result<(), String> {
    drop_to_lane_a(lane_a_uid, &[lane_a_uid, 3003])?;
    install_seccomp(SeccompProfile::LaneA)?;

    let init_bin = if Path::new("/run/aegis/bin/aegis-init").exists() {
        "/run/aegis/bin/aegis-init"
    } else {
        "/bin/sh"
    };
    let prog = CString::new(init_bin).unwrap();
    let arg0 = CString::new(init_bin).unwrap();
    let arg1 = CString::new("-c").unwrap();
    let arg2 = CString::new("while true; do sleep 3600; done").unwrap();

    if init_bin == "/bin/sh" {
        let argv = [arg0.as_ptr(), arg1.as_ptr(), arg2.as_ptr(), std::ptr::null()];
        unsafe { libc::execv(prog.as_ptr(), argv.as_ptr()); }
    } else {
        let argv = [arg0.as_ptr(), std::ptr::null()];
        unsafe { libc::execv(prog.as_ptr(), argv.as_ptr()); }
    }
    Err(format!("exec {init_bin} failed: {}", std::io::Error::last_os_error()))
}

#[derive(serde::Serialize, serde::Deserialize)]
struct AnchorSpawnReq {
    lane_b: bool,
    argv: Vec<String>,
    cwd: String,
    env: Vec<String>,
    set_ctty: bool,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct AnchorSpawnResp {
    pid: i32,
    error: Option<String>,
}

fn spawn_via_l3_anchor(
    ctrl_fd: RawFd,
    lane_b: bool,
    argv: &[String],
    cwd: &str,
    extra_env: &[String],
    stdio_fds: [RawFd; 3],
    set_ctty: bool,
) -> Result<SpawnHandle, String> {
    let req = AnchorSpawnReq {
        lane_b,
        argv: argv.to_vec(),
        cwd: cwd.to_string(),
        env: extra_env.to_vec(),
        set_ctty,
    };
    let mut line = serde_json::to_string(&req).map_err(|e| e.to_string())?;
    line.push('\n');
    send_fds_raw(ctrl_fd, &stdio_fds, b"A")?;
    write_all_fd(ctrl_fd, line.as_bytes())?;

    let wait_fd = recv_single_fd(ctrl_fd)?;
    let resp_line = read_line_fd(ctrl_fd)?;
    let resp: AnchorSpawnResp =
        serde_json::from_str(resp_line.trim()).map_err(|e| format!("anchor resp decode: {e}"))?;
    if let Some(e) = resp.error {
        unsafe { libc::close(wait_fd); }
        Err(e)
    } else {
        Ok(SpawnHandle {
            pid: resp.pid,
            wait_fd: Some(wait_fd),
        })
    }
}

fn run_l3_anchor_loop(ctrl_fd: RawFd, lane_a_uid: u32) {
    loop {
        let fds = match recv_3_fds(ctrl_fd) {
            Ok(f) => f,
            Err(_) => break,
        };
        let line = match read_line_fd(ctrl_fd) {
            Ok(l) => l,
            Err(_) => {
                for fd in fds {
                    unsafe { libc::close(fd); }
                }
                break;
            }
        };
        let req: AnchorSpawnReq = match serde_json::from_str(line.trim()) {
            Ok(r) => r,
            Err(e) => {
                for fd in fds {
                    unsafe { libc::close(fd); }
                }
                let mut dummy = [0i32; 2];
                if unsafe { libc::pipe2(dummy.as_mut_ptr(), libc::O_CLOEXEC) } == 0 {
                    let _ = send_single_fd(ctrl_fd, dummy[0]);
                    unsafe {
                        libc::close(dummy[0]);
                        libc::close(dummy[1]);
                    }
                }
                let resp = AnchorSpawnResp {
                    pid: -1,
                    error: Some(e.to_string()),
                };
                if let Ok(mut s) = serde_json::to_string(&resp) {
                    s.push('\n');
                    let _ = write_all_fd(ctrl_fd, s.as_bytes());
                }
                continue;
            }
        };

        let mut wait_pipe = [0i32; 2];
        if unsafe { libc::pipe2(wait_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            for fd in fds {
                unsafe { libc::close(fd); }
            }
            continue;
        }

        let child = unsafe { libc::fork() };
        if child == 0 {
            unsafe {
                let _ = libc::setsid();
                libc::dup2(fds[0], 0);
                libc::dup2(fds[1], 1);
                libc::dup2(fds[2], 2);
                if req.set_ctty {
                    let _ = libc::ioctl(0, libc::TIOCSCTTY as _, 0);
                }
            }
            close_fds_from(3);

            let res = (|| -> Result<(), String> {
                if req.lane_b {
                    // Drop CAP_SETPCAP retained by aegis-anchor before running Lane B guest code!
                    drop_to_lane_b()?;
                    install_seccomp(SeccompProfile::LaneBL3Static)?;
                } else {
                    drop_to_lane_a(lane_a_uid, &[lane_a_uid, 3003])?;
                    install_seccomp(SeccompProfile::LaneA)?;
                }
                let prep = prepare_exec(&req.argv, &req.cwd, &req.env, req.lane_b, lane_a_uid)?;
                do_execve_prepared(&prep)
            })();
            if let Err(e) = res {
                let m = format!("aegis-anchor exec err: {e}\n");
                unsafe { let _ = libc::write(2, m.as_ptr() as *const libc::c_void, m.len()); }
            }
            unsafe { libc::_exit(126); }
        }

        for fd in fds {
            unsafe { libc::close(fd); }
        }

        if child > 0 {
            let wr = wait_pipe[1];
            let _ = thread::spawn(move || {
                let mut status: libc::c_int = 0;
                let _ = unsafe { libc::waitpid(child, &mut status, 0) };
                let code: i32 = if libc::WIFEXITED(status) {
                    libc::WEXITSTATUS(status)
                } else if libc::WIFSIGNALED(status) {
                    128 + libc::WTERMSIG(status)
                } else {
                    1
                };
                let bytes = code.to_ne_bytes();
                unsafe {
                    let _ = libc::write(wr, bytes.as_ptr() as *const libc::c_void, 4);
                    libc::close(wr);
                }
            });
        } else {
            unsafe { libc::close(wait_pipe[1]); }
        }

        let _ = send_single_fd(ctrl_fd, wait_pipe[0]);
        unsafe { libc::close(wait_pipe[0]); }

        let resp = AnchorSpawnResp {
            pid: child,
            error: if child < 0 { Some("fork failed".into()) } else { None },
        };
        if let Ok(mut s) = serde_json::to_string(&resp) {
            s.push('\n');
            let _ = write_all_fd(ctrl_fd, s.as_bytes());
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn exec_child_in_container(
    probe: &ProbeReport,
    leader_pid: i32,
    exec_uid: u32,
    exec_gid: u32,
    lane_b: bool,
    pid_ns_active: bool,
    oci_uid_range: Option<(u32, u32)>,
    oci_net_isolated: bool,
    prepared: &PreparedExec,
    stdio_fds: [RawFd; 3],
    set_ctty: bool,
    host_root_pids: &[i32],
    notif_send_fd: Option<RawFd>,
) -> String {
    if let Err(e) = (|| -> Result<(), String> {
        // 1. Enter container Mount NS (+ UTS NS / CLONE_NEWNET / Tier 2 PID NS if active)
        enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
        if probe.has_uts_ns {
            let _ = enter_ns(leader_pid, "uts", libc::CLONE_NEWUTS);
        }
        if oci_net_isolated {
            enter_ns(leader_pid, "net", libc::CLONE_NEWNET)?;
        }
        if pid_ns_active {
            enter_ns(leader_pid, "pid", libc::CLONE_NEWPID)?;
            // Per pid_namespaces(7), setns(CLONE_NEWPID) applies to children -> fork once, close stdio
            // & drop caps in the outer wrapper, set PR_SET_PDEATHSIG in the grandchild, and wait with EINTR retry!
            // Note: because wrapper lives in the ancestor PID NS, getppid() inside `gp` returns 0 while wrapper
            // is alive, and 1 if wrapper died before PR_SET_PDEATHSIG and `gp` was reparented to container PID 1.
            let gp = unsafe { libc::fork() };
            if gp < 0 {
                return Err("Tier 2 PID_NS inner fork failed".into());
            }
            if gp == 0 {
                unsafe {
                    let _ = libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0);
                    if libc::getppid() != 0 {
                        libc::_exit(137);
                    }
                }
            } else {
                // Close all stdio/notif FDs immediately so pipes & PTY slave EOF cleanly when grandchild exits!
                for fd in stdio_fds {
                    if fd >= 0 {
                        unsafe { libc::close(fd); }
                    }
                }
                if let Some(nfd) = notif_send_fd {
                    unsafe { libc::close(nfd); }
                }
                close_fds_from(0);
                set_non_dumpable();
                // Drop elevated caps & install SIGTERM/SIGHUP forwarder to grandchild
                static PIDNS_GP: std::sync::atomic::AtomicI32 = std::sync::atomic::AtomicI32::new(0);
                PIDNS_GP.store(gp, Ordering::SeqCst);
                extern "C" fn forward_sig(sig: libc::c_int) {
                    let target = PIDNS_GP.load(Ordering::SeqCst);
                    if target > 0 {
                        unsafe { let _ = libc::kill(target, sig); }
                    }
                }
                unsafe {
                    libc::signal(libc::SIGTERM, forward_sig as *const () as usize);
                    libc::signal(libc::SIGHUP, forward_sig as *const () as usize);
                    libc::signal(libc::SIGINT, forward_sig as *const () as usize);
                }
                let _ = drop_to_lane_b();
                let mut st: libc::c_int = 0;
                loop {
                    let wr = unsafe { libc::waitpid(gp, &mut st, 0) };
                    if wr < 0 {
                        if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                            continue;
                        }
                        unsafe { libc::_exit(1); }
                    }
                    break;
                }
                let code = if libc::WIFEXITED(st) {
                    libc::WEXITSTATUS(st)
                } else if libc::WIFSIGNALED(st) {
                    128 + libc::WTERMSIG(st)
                } else {
                    1
                };
                unsafe { libc::_exit(code); }
            }
        }

        // 2. L1 (GKI 5.15) Lane B: fail-closed sub-Mount-NS RO procfs + static host UID 0 PID bind-masks!
        if !pid_ns_active && lane_b && probe.security_tier == SecurityTier::L1Stock515 {
            if unsafe { libc::unshare(libc::CLONE_NEWNS) } != 0 {
                return Err(format!(
                    "fail-closed: L1 Lane B unshare(CLONE_NEWNS) failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            let slash_c = CString::new("/").unwrap();
            if unsafe {
                libc::mount(
                    std::ptr::null(),
                    slash_c.as_ptr(),
                    std::ptr::null(),
                    libc::MS_REC | libc::MS_PRIVATE,
                    std::ptr::null(),
                )
            } != 0
            {
                return Err(format!(
                    "fail-closed: L1 Lane B MS_PRIVATE failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            // Mount native READ-ONLY procfs (EROFS on /proc/*/mem write!)
            mount_hardened_proc("/proc", true)?;
            // Static bind-mask all host UID 0 PID directories (init, vold, netd, lmkd, zygote, ksud, aegisd...)
            mask_host_uid0_proc_dirs(host_root_pids);
        }

        // 3. Session separation & stdio wiring
        unsafe {
            let _ = libc::setsid();
            let slash_c = CString::new("/").unwrap();
            let _ = libc::chdir(slash_c.as_ptr());

            // Move notif_send_fd safely to fd 3 BEFORE dup2/close_range
            let keep_notif_fd = if let Some(nfd) = notif_send_fd {
                let target = 3;
                if nfd != target {
                    // Make sure stdio_fds don't collide with target
                    let duped = libc::fcntl(nfd, libc::F_DUPFD_CLOEXEC, 10);
                    let _ = libc::close(nfd);
                    duped
                } else {
                    nfd
                }
            } else {
                -1
            };

            // Duplicate stdio_fds cleanly onto 0, 1, 2
            let s0 = libc::fcntl(stdio_fds[0], libc::F_DUPFD_CLOEXEC, 20);
            let s1 = libc::fcntl(stdio_fds[1], libc::F_DUPFD_CLOEXEC, 20);
            let s2 = libc::fcntl(stdio_fds[2], libc::F_DUPFD_CLOEXEC, 20);
            if s0 >= 0 { libc::dup2(s0, 0); }
            if s1 >= 0 { libc::dup2(s1, 1); }
            if s2 >= 0 { libc::dup2(s2, 2); }
            if set_ctty {
                let _ = libc::ioctl(0, libc::TIOCSCTTY as _, 0);
            }

            if keep_notif_fd >= 0 {
                if keep_notif_fd != 3 {
                    let _ = libc::dup2(keep_notif_fd, 3);
                }
                close_fds_from(4);
            } else {
                close_fds_from(3);
            }
        }

        // 4. Apply RLIMIT_NPROC
        let lim = libc::rlimit {
            rlim_cur: RLIMIT_NPROC_DEFAULT,
            rlim_max: RLIMIT_NPROC_DEFAULT,
        };
        unsafe { let _ = libc::setrlimit(libc::RLIMIT_NPROC, &lim); }

        // 5. Drop capabilities, apply Landlock (ALL L2 & L3 ABI >= 1, incl. Tier 2 PID_NS!), install Seccomp
        if lane_b {
            if let Some((uid_base, uid_max)) = oci_uid_range {
                drop_to_lane_b_oci()?;
                if probe.landlock_abi >= 1 {
                    apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
                }
                let use_unotify = notif_send_fd.is_some();
                let prof = SeccompProfile::LaneBOciService {
                    uid_base,
                    uid_max,
                    use_user_notif: use_unotify,
                };
                if let Some(listener_fd) = install_seccomp(prof)? {
                    let _ = send_single_fd(3, listener_fd);
                    unsafe {
                        libc::close(listener_fd);
                        libc::close(3);
                    }
                } else if use_unotify {
                    unsafe { libc::close(3); }
                }
            } else {
                drop_to_lane_b()?;
                if probe.landlock_abi >= 1 {
                    // Independent exec children keep scope_signal=false (PID_NS or USER_NOTIF isolates signals)
                    // and enable scope_abstract_unix=true on ABI >= 6 to isolate host @jdwp/@adbd sockets!
                    apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
                }
                if notif_send_fd.is_some() {
                    if let Some(listener_fd) = install_seccomp(SeccompProfile::LaneBUserNotif)? {
                        let _ = send_single_fd(3, listener_fd);
                        unsafe {
                            libc::close(listener_fd);
                            libc::close(3);
                        }
                    } else {
                        unsafe { libc::close(3); }
                    }
                } else {
                    install_seccomp(SeccompProfile::LaneBL3Static)?;
                }
            }
        } else {
            let gids = if exec_gid == 3003 {
                vec![3003]
            } else {
                vec![exec_gid, 3003]
            };
            drop_to_lane_a(exec_uid, &gids)?;
            if probe.landlock_abi >= 1 {
                apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
            }
            install_seccomp(SeccompProfile::LaneA)?;
        }

        do_execve_prepared(prepared)
    })() {
        e
    } else {
        "unexpected return from execve".into()
    }
}

fn do_execve_prepared(prep: &PreparedExec) -> Result<(), String> {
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
    // Second pass in case a script or interpreter lacks X_OK check quirk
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

fn setup_minimal_dev(newroot: &str, enable_gpu: bool) -> Result<(), String> {
    let dev = format!("{newroot}/dev");
    fs::create_dir_all(&dev).map_err(|e| format!("mkdir /dev: {e}"))?;
    // /dev MUST allow opening whitelisted pseudo-devices (NO MS_NODEV!), while keeping MS_NOSUID | MS_NOEXEC
    mount_tmpfs(&dev, "mode=755,size=16M", false, true)?;

    // Minimal safe pseudo-devices ONLY (NO /dev/block/*, /dev/mem, /dev/kmsg, /dev/binder!)
    for (name, major, minor, mode) in [
        ("null", 1u32, 3u32, 0o666u32),
        ("zero", 1, 5, 0o666),
        ("full", 1, 7, 0o666),
        ("random", 1, 8, 0o666),
        ("urandom", 1, 9, 0o666),
        ("tty", 5, 0, 0o666),
    ] {
        let p = CString::new(format!("{dev}/{name}")).unwrap();
        let rdev = libc::makedev(major, minor);
        unsafe {
            let _ = libc::mknod(p.as_ptr(), (libc::S_IFCHR | mode) as _, rdev);
            let _ = libc::chmod(p.as_ptr(), mode as _);
        }
    }

    // Isolated devpts (newinstance) + /dev/ptmx -> pts/ptmx
    let pts = format!("{dev}/pts");
    fs::create_dir_all(&pts).map_err(|e| format!("mkdir /dev/pts: {e}"))?;
    let pts_c = CString::new(pts.as_str()).unwrap();
    let fstype = CString::new("devpts").unwrap();
    let opts = CString::new("newinstance,ptmxmode=0666,mode=0620").unwrap();
    let _ = unsafe {
        libc::mount(
            fstype.as_ptr(),
            pts_c.as_ptr(),
            fstype.as_ptr(),
            libc::MS_NOSUID | libc::MS_NOEXEC,
            opts.as_ptr() as *const libc::c_void,
        )
    };
    let _ = std::os::unix::fs::symlink("pts/ptmx", format!("{dev}/ptmx"));

    // Standard fd symlinks
    let _ = std::os::unix::fs::symlink("/proc/self/fd", format!("{dev}/fd"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/0", format!("{dev}/stdin"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/1", format!("{dev}/stdout"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/2", format!("{dev}/stderr"));

    // /dev/shm tmpfs (512MB)
    let shm = format!("{dev}/shm");
    let _ = fs::create_dir_all(&shm);
    mount_tmpfs(&shm, "mode=1777,size=512M", false, false)?;

    // Optional Adreno GPU whitelist (/dev/kgsl-3d0 + /dev/dma_heap/system + /dev/dma_heap/qcom,system)
    if enable_gpu && Path::new("/dev/kgsl-3d0").exists() {
        let dst = format!("{dev}/kgsl-3d0");
        let _ = fs::write(&dst, b"");
        let _ = bind_mount("/dev/kgsl-3d0", &dst, false, true);

        let heap_dir = format!("{dev}/dma_heap");
        let _ = fs::create_dir_all(&heap_dir);
        for h in ["system", "qcom,system"] {
            let src = format!("/dev/dma_heap/{h}");
            if Path::new(&src).exists() {
                let d = format!("{heap_dir}/{h}");
                let _ = fs::write(&d, b"");
                let _ = bind_mount(&src, &d, false, true);
            }
        }
    }
    Ok(())
}

/// Mount independent per-superblock procfs with `hidepid=2,gid=65533,nosuid,nodev,noexec`
/// (explicit non-zero unused gid prevents UID 0 / GID 0 from silently bypassing hidepid=2!).
fn mount_hardened_proc(target: &str, read_only: bool) -> Result<(), String> {
    let src = CString::new("proc").unwrap();
    let dst = CString::new(target).unwrap();
    let opts = CString::new(format!("hidepid=2,gid={PROCFS_HIDEPID_GID}")).unwrap();
    let mut flags = libc::MS_NOSUID | libc::MS_NODEV | libc::MS_NOEXEC;
    if read_only {
        flags |= libc::MS_RDONLY;
    }

    if unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            src.as_ptr(),
            flags,
            opts.as_ptr() as *const libc::c_void,
        )
    } != 0
    {
        return Err(format!(
            "mount hardened procfs({target}, ro={read_only}) failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    // Mask sensitive kernel files under /proc
    for rel in [
        "sysrq-trigger",
        "kcore",
        "kmsg",
        "keys",
        "acpi",
        "scsi",
        "timer_list",
    ] {
        let p = format!("{target}/{rel}");
        if Path::new(&p).exists() {
            if Path::new(&p).is_dir() {
                let _ = mount_tmpfs(&p, "mode=000,size=4k", true, false);
            } else {
                let _ = bind_mount("/dev/null", &p, true, true);
            }
        }
    }
    // Remount /proc/sys read-only
    let proc_sys = format!("{target}/sys");
    if Path::new(&proc_sys).exists() {
        let _ = bind_mount(&proc_sys, &proc_sys, true, true);
    }
    Ok(())
}

fn mount_hardened_sys(target: &str) -> Result<(), String> {
    let src = CString::new("sysfs").unwrap();
    let dst = CString::new(target).unwrap();
    let _ = unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            src.as_ptr(),
            libc::MS_RDONLY | libc::MS_NOSUID | libc::MS_NODEV | libc::MS_NOEXEC,
            std::ptr::null(),
        )
    };
    for rel in ["power", "firmware", "fs/selinux", "kernel/debug", "block"] {
        let p = format!("{target}/{rel}");
        if Path::new(&p).is_dir() {
            let _ = mount_tmpfs(&p, "mode=000,size=4k", true, false);
        }
    }
    Ok(())
}

fn collect_host_uid0_pids(container_pids: &HashSet<i32>) -> Vec<i32> {
    let mut out = Vec::new();
    if let Ok(entries) = fs::read_dir("/proc") {
        for ent in entries.flatten() {
            if let Ok(pid) = ent.file_name().to_string_lossy().parse::<i32>() {
                if container_pids.contains(&pid) {
                    continue;
                }
                if let Ok(st) = fs::read_to_string(format!("/proc/{pid}/status")) {
                    for line in st.lines() {
                        if let Some(rest) = line.strip_prefix("Uid:") {
                            if rest.split_whitespace().next() == Some("0") {
                                out.push(pid);
                            }
                            break;
                        }
                    }
                }
            }
        }
    }
    out
}

/// On L1 (GKI 5.15), statically bind-mask every host UID 0 PID directory (/proc/1, vold, netd, aegisd...)
/// inside Lane B's private sub-Mount-NS using a shared empty read-only tmpfs directory.
fn mask_host_uid0_proc_dirs(host_root_pids: &[i32]) {
    let mask_dir = "/run/aegis/.proc_mask";
    let _ = fs::create_dir_all(mask_dir);
    if mount_tmpfs(mask_dir, "mode=000,size=4k", true, false).is_err() {
        return;
    }
    for &pid in host_root_pids {
        let target = format!("/proc/{pid}");
        if Path::new(&target).is_dir() {
            let _ = bind_mount(mask_dir, &target, true, true);
        }
    }
}

fn mount_tmpfs(target: &str, opts: &str, read_only: bool, allow_dev: bool) -> Result<(), String> {
    let src = CString::new("tmpfs").unwrap();
    let dst = CString::new(target).unwrap();
    let data = CString::new(opts).unwrap();
    let mut flags = libc::MS_NOSUID;
    if allow_dev {
        flags |= libc::MS_NOEXEC;
    } else {
        flags |= libc::MS_NODEV;
    }
    if read_only {
        flags |= libc::MS_RDONLY;
    }
    if unsafe {
        libc::mount(
            src.as_ptr(),
            dst.as_ptr(),
            src.as_ptr(),
            flags,
            data.as_ptr() as *const libc::c_void,
        )
    } != 0
    {
        return Err(format!("mount tmpfs {target} failed: {}", std::io::Error::last_os_error()));
    }
    Ok(())
}

fn bind_mount(src: &str, dst: &str, read_only: bool, noexec: bool) -> Result<(), String> {
    let src_c = CString::new(src).unwrap();
    let dst_c = CString::new(dst).unwrap();
    if unsafe {
        libc::mount(
            src_c.as_ptr(),
            dst_c.as_ptr(),
            std::ptr::null(),
            libc::MS_BIND | libc::MS_REC,
            std::ptr::null(),
        )
    } != 0
    {
        return Err(format!("bind mount {src} -> {dst} failed: {}", std::io::Error::last_os_error()));
    }
    if read_only {
        let mut rflags = libc::MS_BIND | libc::MS_REMOUNT | libc::MS_RDONLY | libc::MS_NOSUID | libc::MS_NODEV;
        if noexec {
            rflags |= libc::MS_NOEXEC;
        }
        let _ = unsafe {
            libc::mount(
                std::ptr::null(),
                dst_c.as_ptr(),
                std::ptr::null(),
                rflags,
                std::ptr::null(),
            )
        };
    }
    Ok(())
}

fn enter_ns(pid: i32, ns_name: &str, nstype: libc::c_int) -> Result<(), String> {
    let p = CString::new(format!("/proc/{pid}/ns/{ns_name}")).unwrap();
    let fd = unsafe { libc::open(p.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
    if fd < 0 {
        return Err(format!(
            "open /proc/{pid}/ns/{ns_name} failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let rc = unsafe { libc::setns(fd, nstype) };
    let err = std::io::Error::last_os_error();
    unsafe { libc::close(fd); }
    if rc != 0 {
        return Err(format!("setns({ns_name}) failed: {err}"));
    }
    Ok(())
}

/// Serve container-internal `/run/aegis/sudo.sock` (authenticates SO_PEERCRED == 60000+inst_id).
/// Enforces bounded concurrency BEFORE `thread::spawn` so connection storms cannot spawn unbounded OS threads!
fn serve_sudo_socket(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    expected_uid: u32,
    listener: UnixListener,
    stop: Arc<AtomicBool>,
) {
    let inflight_counter = {
        let guard = rt.instances.lock().unwrap();
        guard
            .get(&inst_id)
            .map(|i| Arc::clone(&i.sudo_inflight))
            .unwrap_or_else(|| Arc::new(AtomicUsize::new(0)))
    };

    while !stop.load(Ordering::Relaxed) {
        match listener.accept() {
            Ok((mut stream, _)) => {
                let _ = stream.set_nonblocking(false);
                let Some(slot) = try_acquire_sudo_slot(&inflight_counter) else {
                    let _ = stream.set_write_timeout(Some(Duration::from_millis(200)));
                    send_sudo_resp(
                        &mut stream,
                        &SudoProxyResponse {
                            ok: false,
                            exit_code: 1,
                            error: Some("too many concurrent sudo requests".into()),
                        },
                    );
                    continue;
                };
                let rt_c = Arc::clone(&rt);
                if thread::Builder::new()
                    .name(format!("sudo-w-{inst_id}"))
                    .spawn(move || handle_sudo_client(rt_c, inst_id, expected_uid, stream, slot))
                    .is_err()
                {
                    // slot drops automatically on spawn failure
                }
            }
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(50));
            }
            Err(_) => {
                thread::sleep(Duration::from_millis(100));
            }
        }
    }
}

struct SudoSlotGuard(Arc<AtomicUsize>);
impl Drop for SudoSlotGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn try_acquire_sudo_slot(counter: &Arc<AtomicUsize>) -> Option<SudoSlotGuard> {
    let mut cur = counter.load(Ordering::Acquire);
    loop {
        if cur >= MAX_CONCURRENT_SUDO {
            return None;
        }
        match counter.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(SudoSlotGuard(Arc::clone(counter))),
            Err(v) => cur = v,
        }
    }
}

fn sudo_constant_time_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    if ab.len() != bb.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in ab.iter().zip(bb.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn validate_pod_id(id: &str) -> Result<(), String> {
    if id.is_empty() || id.len() > 64 {
        return Err("pod_id must be 1..64 characters".into());
    }
    let b = id.as_bytes();
    if !b[0].is_ascii_alphanumeric() {
        return Err("pod_id must start with an ASCII letter or digit".into());
    }
    if !b
        .iter()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-' | b'.'))
    {
        return Err("pod_id contains illegal characters".into());
    }
    Ok(())
}

fn validate_service_name(name: &str) -> Result<String, String> {
    let clean = name.trim().to_ascii_lowercase();
    if clean.is_empty() || clean.len() > 63 {
        return Err("service_name must be 1..63 characters".into());
    }
    let b = clean.as_bytes();
    if !b[0].is_ascii_alphanumeric() {
        return Err("service_name must start with an ASCII letter or digit".into());
    }
    if !b
        .iter()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
    {
        return Err("service_name contains illegal characters".into());
    }
    Ok(clean)
}

/// Spawn a tiny sleeping Pod NetNS holder process (`unshare(CLONE_NEWNET)` + `lo` UP,
/// `PR_SET_DUMPABLE=0`, `PR_SET_PDEATHSIG=SIGKILL`, zero capabilities).
fn spawn_pod_netns_holder() -> Result<i32, String> {
    let mut p = [-1i32; 2];
    if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err("pipe2 for pod holder failed".into());
    }
    let orig_ppid = unsafe { libc::getpid() };
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(p[0]);
            libc::close(p[1]);
        }
        return Err("fork pod netns holder failed".into());
    }
    if pid == 0 {
        unsafe {
            libc::close(p[0]);
            let _ = libc::setsid();
            let _ = libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0);
            if libc::getppid() != orig_ppid {
                libc::_exit(1);
            }
            set_non_dumpable();
        }
        let setup_res = (|| -> Result<(), String> {
            if unsafe { libc::unshare(libc::CLONE_NEWNET) } != 0 {
                return Err(format!(
                    "pod unshare(CLONE_NEWNET) failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            bring_up_loopback()?;
            Ok(())
        })();
        match setup_res {
            Ok(()) => {
                unsafe {
                    let _ = libc::write(p[1], b"OK".as_ptr() as *const libc::c_void, 2);
                    libc::close(p[1]);
                    let dn = libc::open(b"/dev/null\0".as_ptr() as *const libc::c_char, libc::O_RDWR);
                    if dn >= 0 {
                        let _ = libc::dup2(dn, 0);
                        let _ = libc::dup2(dn, 1);
                        let _ = libc::dup2(dn, 2);
                        if dn > 2 {
                            libc::close(dn);
                        }
                    }
                    close_fds_from(3);
                }
                let _ = drop_to_lane_a(aegis_proto::NOBODY_UID_GID, &[aegis_proto::NOBODY_UID_GID]);
                loop {
                    unsafe { libc::pause(); }
                }
            }
            Err(e) => {
                let msg = format!("ERR:{e}");
                unsafe {
                    let _ = libc::write(p[1], msg.as_ptr() as *const libc::c_void, msg.len());
                    libc::close(p[1]);
                    libc::_exit(1);
                }
            }
        }
    }
    unsafe { libc::close(p[1]); }
    let mut buf = [0u8; 256];
    let n = unsafe { libc::read(p[0], buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
    unsafe { libc::close(p[0]); }
    let s = String::from_utf8_lossy(&buf[..n.max(0) as usize]);
    if s == "OK" {
        Ok(pid)
    } else {
        terminate_pid_bounded(pid, 200);
        Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
    }
}

/// M5a: Unified OCI/Compose HEALTHCHECK monitor thread.
/// Supports BOTH bounded in-container command probes AND in-NetNS TCP port dials.
/// NEVER auto-kills unhealthy containers — only reports status & gates `depends_on: service_healthy`.
#[allow(clippy::too_many_arguments)]
fn spawn_oci_health_monitor(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    inst_gen: u64,
    run_as_root_oci: bool,
    spec: OciHealthCheckSpec,
    status_arc: Arc<Mutex<Option<OciHealthStatus>>>,
    streak_arc: Arc<AtomicU32>,
    cancel: Arc<AtomicBool>,
) {
    let interval_secs = spec.interval_secs.clamp(5, 300) as u64;
    let timeout = Duration::from_secs(spec.timeout_secs.clamp(1, 60) as u64);
    let start_period = Duration::from_secs(spec.start_period_secs.min(600) as u64);
    let retries = spec.retries.clamp(1, 20);
    let started_at = Instant::now();

    let _ = thread::Builder::new()
        .name(format!("health-oci-{inst_id}"))
        .spawn(move || {
            let sleep_cancelable = |dur: Duration| -> bool {
                let deadline = Instant::now() + dur;
                while Instant::now() < deadline {
                    if cancel.load(Ordering::SeqCst) || rt.shutting_down.load(Ordering::SeqCst) {
                        return false;
                    }
                    thread::sleep(Duration::from_millis(200));
                }
                !cancel.load(Ordering::SeqCst) && !rt.shutting_down.load(Ordering::SeqCst)
            };

            // Quick initial check (min(interval, 2s)) so healthy services transition rapidly
            if !sleep_cancelable(Duration::from_secs(interval_secs.min(2))) {
                return;
            }

            loop {
                if cancel.load(Ordering::SeqCst) || rt.shutting_down.load(Ordering::SeqCst) {
                    break;
                }
                // Confirm this exact generation is still running
                let bridge_and_state = {
                    let guard = rt.instances.lock().unwrap();
                    guard.get(&inst_id).and_then(|i| {
                        if i.gen == inst_gen {
                            Some((i.state, i.oci_net_bridge.clone()))
                        } else {
                            None
                        }
                    })
                };
                let Some((st, bridge_opt)) = bridge_and_state else {
                    break;
                };
                if st == InstanceState::Frozen {
                    if !sleep_cancelable(Duration::from_secs(interval_secs)) {
                        break;
                    }
                    continue;
                }

                let probe_ok = if !spec.test_cmd.is_empty() {
                    run_bounded_health_cmd(&rt, inst_id, run_as_root_oci, &spec.test_cmd, timeout)
                } else if let Some(port) = spec.tcp_port {
                    if let Some(ref br) = bridge_opt {
                        br.dial_container_tcp(port, timeout).is_ok()
                    } else {
                        let addr: std::net::SocketAddr =
                            format!("127.0.0.1:{port}").parse().unwrap();
                        std::net::TcpStream::connect_timeout(&addr, timeout).is_ok()
                    }
                } else {
                    true
                };

                if cancel.load(Ordering::SeqCst) {
                    break;
                }

                if probe_ok {
                    streak_arc.store(0, Ordering::SeqCst);
                    *status_arc.lock().unwrap() = Some(OciHealthStatus::Healthy);
                } else {
                    let cur_status = *status_arc.lock().unwrap();
                    if cur_status == Some(OciHealthStatus::Starting)
                        && started_at.elapsed() < start_period
                    {
                        // Inside start_period grace window: failures remain Starting
                    } else {
                        let streak = streak_arc.fetch_add(1, Ordering::SeqCst).saturating_add(1);
                        if streak >= retries {
                            *status_arc.lock().unwrap() = Some(OciHealthStatus::Unhealthy);
                        }
                    }
                }

                if !sleep_cancelable(Duration::from_secs(interval_secs)) {
                    break;
                }
            }
        });
}

fn run_bounded_health_cmd(
    rt: &Arc<ContainerRuntime>,
    inst_id: u32,
    lane_b: bool,
    argv: &[String],
    timeout: Duration,
) -> bool {
    let devnull_c = CString::new("/dev/null").unwrap();
    let dn = unsafe { libc::open(devnull_c.as_ptr(), libc::O_RDWR | libc::O_CLOEXEC) };
    if dn < 0 {
        return false;
    }
    let spawn_res = rt.spawn_in_container(inst_id, lane_b, argv, "/", &[], [dn, dn, dn], false);
    unsafe { libc::close(dn); }
    let Ok(handle) = spawn_res else {
        return false;
    };
    let deadline = Instant::now() + timeout;
    if let Some(wfd) = handle.wait_fd {
        // L3 anchor wait_fd path (unused for OCI, handled cleanly regardless)
        let mut pfd = libc::pollfd {
            fd: wfd,
            events: libc::POLLIN,
            revents: 0,
        };
        let rem_ms = timeout.as_millis().min(60_000) as libc::c_int;
        let rc = unsafe { libc::poll(&mut pfd, 1, rem_ms) };
        if rc > 0 {
            return handle.wait_exit_code() == 0;
        }
        if handle.pid > 1 {
            unsafe {
                let _ = libc::kill(-handle.pid, libc::SIGKILL);
                let _ = libc::kill(handle.pid, libc::SIGKILL);
            }
        }
        unsafe { libc::close(wfd); }
        return false;
    }
    loop {
        let mut st: libc::c_int = 0;
        let w = unsafe { libc::waitpid(handle.pid, &mut st, libc::WNOHANG) };
        if w == handle.pid {
            return libc::WIFEXITED(st) && libc::WEXITSTATUS(st) == 0;
        }
        if w < 0 {
            return false;
        }
        if Instant::now() >= deadline {
            unsafe {
                // `setsid()` made handle.pid its own PGID leader: kill the entire process group
                // so timed-out `/bin/sh -c "curl/wget ..."` children NEVER leak as orphans!
                let _ = libc::kill(-handle.pid, libc::SIGKILL);
                let _ = libc::kill(handle.pid, libc::SIGKILL);
                let _ = libc::waitpid(handle.pid, &mut st, 0);
            }
            return false;
        }
        thread::sleep(Duration::from_millis(50));
    }
}

/// M5a: Serve strictly opt-in desktop `/run/aegis/host/oci-ctl.sock` using blocking `poll(-1)` +
/// wake pipe (ZERO idle CPU wakeups!).
/// Authenticates BOTH `SO_PEERCRED` (caller PID in this desktop instance's cgroup + expected UID)
/// AND constant-time per-instance `AEGIS_OCI_CTL_TOKEN`.
fn serve_oci_ctl_socket(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    expected_uid: u32,
    listener: UnixListener,
    stop: Arc<AtomicBool>,
    wake_rd: Option<fs::File>,
) {
    let inflight_counter = {
        let guard = rt.instances.lock().unwrap();
        guard
            .get(&inst_id)
            .map(|i| Arc::clone(&i.oci_ctl_inflight))
            .unwrap_or_else(|| Arc::new(AtomicUsize::new(0)))
    };

    let lfd = listener.as_raw_fd();
    let wfd = wake_rd.as_ref().map(|f| f.as_raw_fd()).unwrap_or(-1);

    while !stop.load(Ordering::Relaxed) {
        if wfd >= 0 {
            let mut pfds = [
                libc::pollfd {
                    fd: lfd,
                    events: libc::POLLIN,
                    revents: 0,
                },
                libc::pollfd {
                    fd: wfd,
                    events: libc::POLLIN,
                    revents: 0,
                },
            ];
            let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, -1) };
            if stop.load(Ordering::Relaxed) || rc < 0 {
                if rc < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                break;
            }
            if (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                break;
            }
            if (pfds[0].revents & libc::POLLIN) == 0 {
                continue;
            }
        }
        match listener.accept() {
            Ok((mut stream, _)) => {
                let _ = stream.set_nonblocking(false);
                let Some(slot) = try_acquire_limited_slot(&inflight_counter, MAX_CONCURRENT_OCI_CTL)
                else {
                    send_oci_ctl_resp(
                        &mut stream,
                        &OciCtlResponse {
                            ok: false,
                            output: String::new(),
                            error: Some("too many concurrent oci-ctl requests".into()),
                        },
                    );
                    continue;
                };
                let rt_c = Arc::clone(&rt);
                let _ = thread::Builder::new()
                    .name(format!("ocictl-w-{inst_id}"))
                    .spawn(move || handle_oci_ctl_client(rt_c, inst_id, expected_uid, stream, slot));
            }
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                if wfd < 0 {
                    thread::sleep(Duration::from_millis(50));
                }
            }
            Err(_) => {
                if stop.load(Ordering::Relaxed) {
                    break;
                }
                thread::sleep(Duration::from_millis(50));
            }
        }
    }
    drop(wake_rd);
}

fn try_acquire_limited_slot(counter: &Arc<AtomicUsize>, max: usize) -> Option<SudoSlotGuard> {
    let mut cur = counter.load(Ordering::Acquire);
    loop {
        if cur >= max {
            return None;
        }
        match counter.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(SudoSlotGuard(Arc::clone(counter))),
            Err(v) => cur = v,
        }
    }
}

fn send_oci_ctl_resp(stream: &mut UnixStream, resp: &OciCtlResponse) {
    if let Ok(mut s) = serde_json::to_string(resp) {
        s.push('\n');
        let _ = stream.write_all(s.as_bytes());
    }
}

fn resolve_oci_target_id(rt: &ContainerRuntime, target: &str) -> Result<u32, String> {
    let t = target.trim();
    if t.is_empty() {
        return Err("empty target".into());
    }
    let list = rt.list_instances();
    if let Ok(id) = t.parse::<u32>() {
        if let Some(found) = list.iter().find(|i| i.id == id && i.is_oci) {
            return Ok(found.id);
        }
    }
    if let Some(found) = list
        .iter()
        .find(|i| i.is_oci && i.name.eq_ignore_ascii_case(t))
    {
        return Ok(found.id);
    }
    Err(format!("OCI container '{t}' not found"))
}

fn read_oci_log_tail_nofollow(host_socket_dir: &str, tail_lines: usize) -> Result<String, String> {
    let log_path = format!("{host_socket_dir}/oci.log");
    let cpath = CString::new(log_path.as_str()).map_err(|_| "invalid log path".to_string())?;
    let fd = unsafe {
        libc::open(
            cpath.as_ptr(),
            libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(format!(
            "cannot open oci.log: {}",
            std::io::Error::last_os_error()
        ));
    }
    let mut file = unsafe { fs::File::from_raw_fd(fd) };
    let meta = file
        .metadata()
        .map_err(|e| format!("fstat oci.log failed: {e}"))?;
    if !meta.is_file() {
        return Err("oci.log is not a regular file".into());
    }
    let file_len = meta.len() as usize;
    let start = file_len.saturating_sub(MAX_OCI_CTL_LOG_BYTES);
    use std::io::Seek;
    if start > 0 {
        let _ = file.seek(std::io::SeekFrom::Start(start as u64));
    }
    let mut buf = Vec::with_capacity(file_len.min(MAX_OCI_CTL_LOG_BYTES));
    let _ = file.take(MAX_OCI_CTL_LOG_BYTES as u64).read_to_end(&mut buf);
    let text = String::from_utf8_lossy(&buf);
    let lines: Vec<&str> = text.lines().collect();
    let keep = tail_lines.clamp(1, 500);
    let slice = if lines.len() > keep {
        &lines[lines.len() - keep..]
    } else {
        &lines[..]
    };
    Ok(slice.join("\n"))
}

fn handle_oci_ctl_client(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    expected_uid: u32,
    mut stream: UnixStream,
    _slot: SudoSlotGuard,
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    struct ZeroizeOptString(Option<String>);
    impl Drop for ZeroizeOptString {
        fn drop(&mut self) {
            if let Some(ref mut s) = self.0 {
                zeroize_string(s);
            }
        }
    }

    let expected_token = ZeroizeOptString({
        let guard = rt.instances.lock().unwrap();
        let Some(inst) = guard.get(&inst_id) else {
            return;
        };
        if !inst.oci_ctl_enabled {
            send_oci_ctl_resp(
                &mut stream,
                &OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some("oci-ctl is disabled on this instance".into()),
                },
            );
            return;
        }
        inst.oci_ctl_token.clone()
    });

    let peer = match get_peer_cred(stream.as_raw_fd()) {
        Ok(c) => c,
        Err(e) => {
            send_oci_ctl_resp(
                &mut stream,
                &OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some(format!("SO_PEERCRED failed: {e}")),
                },
            );
            return;
        }
    };
    let in_container = rt.cgroups.list_pids(inst_id).contains(&peer.pid);
    if !in_container || (peer.uid != expected_uid && peer.uid != 0) {
        send_oci_ctl_resp(
            &mut stream,
            &OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some("SO_PEERCRED rejected".into()),
            },
        );
        return;
    }

    let reader_sock = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = BufReader::new(reader_sock).take(MAX_OCI_CTL_REQ_BYTES);
    let mut line = String::new();
    if reader.read_line(&mut line).unwrap_or(0) == 0 {
        return;
    }
    let req_res = serde_json::from_str::<OciCtlRequest>(line.trim());
    zeroize_string(&mut line);
    let mut req = match req_res {
        Ok(r) => r,
        Err(e) => {
            send_oci_ctl_resp(
                &mut stream,
                &OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some(format!("invalid request: {e}")),
                },
            );
            return;
        }
    };

    let auth_ok = match expected_token.0.as_deref() {
        Some(exp) if !exp.is_empty() => sudo_constant_time_eq(exp, &req.token),
        _ => false,
    };
    drop(expected_token);
    zeroize_string(&mut req.token);
    if !auth_ok {
        send_oci_ctl_resp(
            &mut stream,
            &OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some("unauthorized: invalid AEGIS_OCI_CTL_TOKEN".into()),
            },
        );
        return;
    }

    // Strictly allowlisted actions ONLY (ZERO build, ZERO arbitrary run/mount, ZERO secret env disclosure!)
    let resp = match req.action.as_str() {
        "ps" => {
            let mut rows = vec![format!(
                "{:<6} {:<18} {:<9} {:<12} {:<6} {:<10} {}",
                "ID", "NAME", "STATE", "POD", "TUN0", "HEALTH", "PORTS"
            )];
            let mut ocis: Vec<InstanceSummary> = rt
                .list_instances()
                .into_iter()
                .filter(|i| i.is_oci)
                .collect();
            ocis.sort_by_key(|i| i.id);
            for i in ocis {
                let st = if i.oci_crash_loop {
                    "CRASHLOOP"
                } else {
                    match i.state {
                        InstanceState::Running => "RUNNING",
                        InstanceState::Frozen => "FROZEN",
                        InstanceState::Stopped => "EXITED",
                    }
                };
                let pod = i.oci_pod_id.as_deref().unwrap_or("-");
                let tun = if i.oci_tun_active { "ON" } else { "OFF" };
                let hc = match i.oci_health_status {
                    Some(OciHealthStatus::Starting) => "starting",
                    Some(OciHealthStatus::Healthy) => "healthy",
                    Some(OciHealthStatus::Unhealthy) => "unhealthy",
                    None => "-",
                };
                let ports = i
                    .oci_ports
                    .iter()
                    .map(|p| {
                        let proto = match p.protocol {
                            aegis_proto::OciPortProtocol::Tcp => "tcp",
                            aegis_proto::OciPortProtocol::Udp => "udp",
                        };
                        format!("{}:{}/{}", p.host_port, p.container_port, proto)
                    })
                    .collect::<Vec<_>>()
                    .join(",");
                rows.push(format!(
                    "{:<6} {:<18} {:<9} {:<12} {:<6} {:<10} {}",
                    i.id,
                    i.name.chars().take(18).collect::<String>(),
                    st,
                    pod.chars().take(12).collect::<String>(),
                    tun,
                    hc,
                    if ports.is_empty() { "-".to_string() } else { ports }
                ));
            }
            OciCtlResponse {
                ok: true,
                output: rows.join("\n"),
                error: None,
            }
        }
        "inspect" => match req.target.as_deref().ok_or_else(|| "missing target".to_string()).and_then(|t| resolve_oci_target_id(&rt, t)) {
            Ok(tid) => {
                if let Some(summary) = rt.list_instances().into_iter().find(|i| i.id == tid && i.is_oci) {
                    // Strictly non-secret metadata only (ZERO env vars, ZERO tokens, ZERO host paths!)
                    let json = serde_json::json!({
                        "id": summary.id,
                        "name": summary.name,
                        "state": summary.state,
                        "pod_id": summary.oci_pod_id,
                        "service_name": summary.oci_service_name,
                        "network_mode": summary.oci_network_mode,
                        "tun0_active": summary.oci_tun_active,
                        "ports": summary.oci_ports,
                        "health_status": summary.oci_health_status,
                        "health_failing_streak": summary.oci_health_failing_streak,
                        "restart_count": summary.oci_restart_count,
                        "crash_loop": summary.oci_crash_loop,
                        "exit_code": summary.oci_exit_code,
                        "memory_bytes": summary.memory_bytes,
                        "task_count": summary.task_count,
                    });
                    OciCtlResponse {
                        ok: true,
                        output: serde_json::to_string_pretty(&json).unwrap_or_default(),
                        error: None,
                    }
                } else {
                    OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some(format!("OCI container {tid} not found")),
                    }
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e.to_string()),
            },
        },
        "health" => match req.target.as_deref().ok_or_else(|| "missing target".to_string()).and_then(|t| resolve_oci_target_id(&rt, t)) {
            Ok(tid) => {
                if let Some(s) = rt.list_instances().into_iter().find(|i| i.id == tid && i.is_oci) {
                    let st = match s.oci_health_status {
                        Some(OciHealthStatus::Starting) => "starting",
                        Some(OciHealthStatus::Healthy) => "healthy",
                        Some(OciHealthStatus::Unhealthy) => "unhealthy",
                        None => "none",
                    };
                    OciCtlResponse {
                        ok: true,
                        output: format!(
                            "id={} name={} health={} failing_streak={}",
                            s.id, s.name, st, s.oci_health_failing_streak
                        ),
                        error: None,
                    }
                } else {
                    OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some(format!("OCI container {tid} not found")),
                    }
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e.to_string()),
            },
        },
        "logs" => match req.target.as_deref().ok_or_else(|| "missing target".to_string()).and_then(|t| resolve_oci_target_id(&rt, t)) {
            Ok(tid) => {
                let host_dir = {
                    let guard = rt.instances.lock().unwrap();
                    guard
                        .get(&tid)
                        .filter(|i| i.is_oci)
                        .map(|i| i.host_socket_dir.clone())
                }
                .unwrap_or_else(|| format!("{}/cache/run/ct_{tid}", rt.app_data_dir));
                let tail = req.tail_lines.unwrap_or(100) as usize;
                match read_oci_log_tail_nofollow(&host_dir, tail) {
                    Ok(txt) => OciCtlResponse {
                        ok: true,
                        output: txt,
                        error: None,
                    },
                    Err(e) => OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some(e),
                    },
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e.to_string()),
            },
        },
        "stop" => match req.target.as_deref().ok_or_else(|| "missing target".to_string()).and_then(|t| resolve_oci_target_id(&rt, t)) {
            Ok(tid) => match rt.stop_instance(tid, 2500) {
                Ok(()) => OciCtlResponse {
                    ok: true,
                    output: format!("stopped OCI container {tid}"),
                    error: None,
                },
                Err(e) => OciCtlResponse {
                    ok: false,
                    output: String::new(),
                    error: Some(e),
                },
            },
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e.to_string()),
            },
        },
        "restart" => match req.target.as_deref().ok_or_else(|| "missing target".to_string()).and_then(|t| resolve_oci_target_id(&rt, t)) {
            Ok(tid) => {
                let saved_params = {
                    let guard = rt.instances.lock().unwrap();
                    guard
                        .get(&tid)
                        .filter(|i| i.is_oci)
                        .and_then(|i| i.oci_restart_params.as_deref().cloned())
                };
                match saved_params {
                    Some(p) => {
                        let _ = rt.stop_instance(tid, 2500);
                        match rt.start_instance(p) {
                            Ok(s) => OciCtlResponse {
                                ok: true,
                                output: format!("restarted OCI container {} ({})", s.id, s.name),
                                error: None,
                            },
                            Err(e) => OciCtlResponse {
                                ok: false,
                                output: String::new(),
                                error: Some(e),
                            },
                        }
                    }
                    None => OciCtlResponse {
                        ok: false,
                        output: String::new(),
                        error: Some("container is stopped; start it from the AegisBox app".into()),
                    },
                }
            }
            Err(e) => OciCtlResponse {
                ok: false,
                output: String::new(),
                error: Some(e.to_string()),
            },
        },
        other => OciCtlResponse {
            ok: false,
            output: String::new(),
            error: Some(format!("action '{other}' is not allowed")),
        },
    };
    send_oci_ctl_resp(&mut stream, &resp);
}

/// Strictly allowlist environment variables passed over `/run/aegis/sudo.sock` on the SERVER side.
/// Explicitly excludes `PATH` (enforces hardcoded Lane B `secure_path`!), `LD_*`, `BASH_ENV`, `ENV`, `IFS`, `PYTHON*`, `AEGIS_*`.
fn sanitize_sudo_env(raw_env: &[String]) -> Vec<String> {
    raw_env
        .iter()
        .filter_map(|entry| {
            let (k, v) = entry.split_once('=')?;
            if entry.len() > 4096 || k.contains('\0') || v.contains('\0') {
                return None;
            }
            if matches!(
                k,
                "TERM"
                    | "COLORTERM"
                    | "LANG"
                    | "LC_ALL"
                    | "TZ"
                    | "HTTP_PROXY"
                    | "HTTPS_PROXY"
                    | "http_proxy"
                    | "https_proxy"
                    | "NO_PROXY"
                    | "no_proxy"
                    | "DEBIAN_FRONTEND"
            ) {
                Some(entry.clone())
            } else {
                None
            }
        })
        .take(32)
        .collect()
}

fn send_sudo_resp(stream: &mut UnixStream, resp: &SudoProxyResponse) {
    if let Ok(mut s) = serde_json::to_string(resp) {
        s.push('\n');
        let _ = stream.write_all(s.as_bytes());
    }
}

fn handle_sudo_client(
    rt: Arc<ContainerRuntime>,
    inst_id: u32,
    expected_uid: u32,
    mut stream: UnixStream,
    _slot: SudoSlotGuard,
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    let (sudo_policy, sudo_token) = {
        let guard = rt.instances.lock().unwrap();
        let Some(inst) = guard.get(&inst_id) else {
            return;
        };
        (inst.sudo_policy, inst.sudo_token.clone())
    };

    let peer = match get_peer_cred(stream.as_raw_fd()) {
        Ok(c) => c,
        Err(e) => {
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(format!("SO_PEERCRED failed: {e}")),
                },
            );
            return;
        }
    };
    let in_container = rt.cgroups.list_pids(inst_id).contains(&peer.pid);
    if !in_container || (peer.uid != expected_uid && peer.uid != 0) {
        send_sudo_resp(
            &mut stream,
            &SudoProxyResponse {
                ok: false,
                exit_code: 1,
                error: Some(format!(
                    "SO_PEERCRED rejected: pid={} uid={} in_container={}",
                    peer.pid, peer.uid, in_container
                )),
            },
        );
        return;
    }

    if sudo_policy == SudoPolicy::Disabled {
        send_sudo_resp(
            &mut stream,
            &SudoProxyResponse {
                ok: false,
                exit_code: 1,
                error: Some("sudo elevation disabled by instance policy".into()),
            },
        );
        return;
    }

    let fds = match recv_3_fds(stream.as_raw_fd()) {
        Ok(f) => f,
        Err(e) => {
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(format!("recv_3_fds failed: {e}")),
                },
            );
            return;
        }
    };

    let reader_sock = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => {
            for fd in fds {
                unsafe { libc::close(fd); }
            }
            return;
        }
    };
    let mut reader = BufReader::new(reader_sock).take(MAX_SUDO_REQ_BYTES);
    let mut line = String::new();
    match reader.read_line(&mut line) {
        Ok(0) | Err(_) => {
            for fd in fds {
                unsafe { libc::close(fd); }
            }
            return;
        }
        Ok(n) if (n as u64) >= MAX_SUDO_REQ_BYTES && !line.ends_with('\n') => {
            for fd in fds {
                unsafe { libc::close(fd); }
            }
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some("sudo request exceeds 64 KiB limit".into()),
                },
            );
            return;
        }
        Ok(_) => {}
    }

    let req: SudoProxyRequest = match serde_json::from_str(line.trim()) {
        Ok(r) => r,
        Err(e) => {
            for fd in fds {
                unsafe { libc::close(fd); }
            }
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some(format!("invalid sudo request: {e}")),
                },
            );
            return;
        }
    };

    if req.argv.is_empty() || req.argv.len() > 256 || req.argv[0].is_empty() {
        for fd in fds {
            unsafe { libc::close(fd); }
        }
        send_sudo_resp(
            &mut stream,
            &SudoProxyResponse {
                ok: false,
                exit_code: 2,
                error: Some("invalid or empty argv".into()),
            },
        );
        return;
    }

    if sudo_policy == SudoPolicy::RequireToken {
        let authorized = match (sudo_token.as_deref(), req.token.as_deref()) {
            (Some(exp), Some(got)) if !exp.is_empty() => sudo_constant_time_eq(exp, got),
            _ => false,
        };
        if !authorized {
            for fd in fds {
                unsafe { libc::close(fd); }
            }
            send_sudo_resp(
                &mut stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 1,
                    error: Some("sudo elevation denied: invalid or missing authorization token".into()),
                },
            );
            return;
        }
    }

    let safe_env = sanitize_sudo_env(&req.env);
    let spawn_res = rt.spawn_in_container(
        inst_id,
        true, // Lane B (UID 0)!
        &req.argv,
        &req.cwd,
        &safe_env,
        fds,
        false,
    );
    for fd in fds {
        unsafe { libc::close(fd); }
    }

    let resp = match spawn_res {
        Ok(handle) => {
            let code = handle.wait_exit_code();
            SudoProxyResponse {
                ok: true,
                exit_code: code,
                error: None,
            }
        }
        Err(e) => SudoProxyResponse {
            ok: false,
            exit_code: 126,
            error: Some(e),
        },
    };

    send_sudo_resp(&mut stream, &resp);
}

/// Allocate a PTY pair inside container's private devpts via short-lived helper fork.
fn allocate_container_pty(
    leader_pid: i32,
    lane_a_uid: u32,
    cols: u16,
    rows: u16,
) -> Result<(RawFd, RawFd), String> {
    let mut sp = [0i32; 2];
    if unsafe {
        libc::socketpair(
            libc::AF_UNIX,
            libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
            0,
            sp.as_mut_ptr(),
        )
    } != 0
    {
        return Err("socketpair pty failed".into());
    }

    let pid = unsafe { libc::fork() };
    if pid == 0 {
        unsafe { libc::close(sp[0]); }
        let res = (|| -> Result<(), String> {
            enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
            let ptmx_c = CString::new("/dev/ptmx").unwrap();
            let master = unsafe { libc::open(ptmx_c.as_ptr(), libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC) };
            if master < 0 {
                return Err(format!("open /dev/ptmx failed: {}", std::io::Error::last_os_error()));
            }
            let mut unlock: libc::c_int = 0;
            let mut pty_num: libc::c_int = 0;
            const TIOCSPTLCK: libc::c_ulong = 0x4004_5431;
            const TIOCGPTN: libc::c_ulong = 0x8004_5430;
            unsafe {
                if libc::ioctl(master, TIOCSPTLCK as _, &mut unlock) != 0 {
                    libc::close(master);
                    return Err("TIOCSPTLCK failed".into());
                }
                if libc::ioctl(master, TIOCGPTN as _, &mut pty_num) != 0 {
                    libc::close(master);
                    return Err("TIOCGPTN failed".into());
                }
            }
            let slave_path = CString::new(format!("/dev/pts/{pty_num}")).unwrap();
            let slave = unsafe { libc::open(slave_path.as_ptr(), libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC) };
            if slave < 0 {
                unsafe { libc::close(master); }
                return Err(format!("open /dev/pts/{pty_num} failed: {}", std::io::Error::last_os_error()));
            }
            unsafe {
                let _ = libc::fchown(slave, lane_a_uid, lane_a_uid);
                let _ = libc::fchmod(slave, 0o620);
            }
            let ws = libc::winsize {
                ws_row: rows.max(10),
                ws_col: cols.max(20),
                ws_xpixel: 0,
                ws_ypixel: 0,
            };
            unsafe { let _ = libc::ioctl(master, libc::TIOCSWINSZ as _, &ws); }
            send_2_fds(sp[1], [master, slave])?;
            unsafe {
                libc::close(master);
                libc::close(slave);
            }
            Ok(())
        })();
        unsafe {
            libc::close(sp[1]);
            libc::_exit(if res.is_ok() { 0 } else { 1 });
        }
    }

    unsafe { libc::close(sp[1]); }
    let pair = recv_2_fds(sp[0]);
    unsafe {
        libc::close(sp[0]);
        let mut st: libc::c_int = 0;
        let _ = libc::waitpid(pid, &mut st, 0);
    }
    pair
}

fn pump_pty_session(master_fd: RawFd, sock: &mut UnixStream, child_handle: SpawnHandle) {
    let sock_reader = match sock.try_clone() {
        Ok(s) => s,
        Err(_) => {
            unsafe { libc::close(master_fd); }
            return;
        }
    };
    let done = Arc::new(AtomicBool::new(false));
    let done_r = Arc::clone(&done);

    // Thread: App socket -> PTY master (input + resize)
    let t_in = thread::spawn(move || {
        let mut sr = sock_reader;
        let mut hdr = [0u8; 1];
        while !done_r.load(Ordering::Relaxed) {
            if sr.read_exact(&mut hdr).is_err() {
                break;
            }
            match hdr[0] {
                PTY_MSG_DATA => {
                    let mut lb = [0u8; 4];
                    if sr.read_exact(&mut lb).is_err() {
                        break;
                    }
                    let len = u32::from_be_bytes(lb) as usize;
                    if len > 1024 * 1024 {
                        break;
                    }
                    let mut buf = vec![0u8; len];
                    if sr.read_exact(&mut buf).is_err() {
                        break;
                    }
                    let _ = write_all_fd(master_fd, &buf);
                }
                PTY_MSG_RESIZE => {
                    let mut rb = [0u8; 4];
                    if sr.read_exact(&mut rb).is_err() {
                        break;
                    }
                    let cols = u16::from_be_bytes([rb[0], rb[1]]);
                    let rows = u16::from_be_bytes([rb[2], rb[3]]);
                    let ws = libc::winsize {
                        ws_row: rows.max(4),
                        ws_col: cols.max(10),
                        ws_xpixel: 0,
                        ws_ypixel: 0,
                    };
                    unsafe { let _ = libc::ioctl(master_fd, libc::TIOCSWINSZ as _, &ws); }
                }
                _ => break,
            }
        }
        done_r.store(true, Ordering::SeqCst);
    });

    // Current thread: PTY master -> App socket
    let mut buf = [0u8; 4096];
    while !done.load(Ordering::Relaxed) {
        let n = unsafe { libc::read(master_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
        if n <= 0 {
            break;
        }
        let mut frame = Vec::with_capacity(5 + n as usize);
        frame.push(PTY_MSG_DATA);
        frame.extend_from_slice(&(n as u32).to_be_bytes());
        frame.extend_from_slice(&buf[..n as usize]);
        if sock.write_all(&frame).is_err() {
            break;
        }
    }

    done.store(true, Ordering::SeqCst);
    let code = child_handle.wait_exit_code();
    let mut exit_frame = [0u8; 5];
    exit_frame[0] = PTY_MSG_EXIT;
    exit_frame[1..5].copy_from_slice(&code.to_be_bytes());
    let _ = sock.write_all(&exit_frame);
    let _ = sock.shutdown(std::net::Shutdown::Both);
    unsafe { libc::close(master_fd); }
    let _ = t_in.join();
}

fn get_peer_cred(sock_fd: RawFd) -> Result<libc::ucred, String> {
    let mut cred: libc::ucred = unsafe { std::mem::zeroed() };
    let mut len: libc::socklen_t = std::mem::size_of::<libc::ucred>() as _;
    let rc = unsafe {
        libc::getsockopt(
            sock_fd,
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            &mut cred as *mut libc::ucred as *mut libc::c_void,
            &mut len,
        )
    };
    if rc != 0 {
        return Err(format!("getsockopt(SO_PEERCRED) failed: {}", std::io::Error::last_os_error()));
    }
    Ok(cred)
}

pub fn verify_peer_uid(sock_fd: RawFd, expected_uid: u32) -> Result<(), String> {
    let cred = get_peer_cred(sock_fd)?;
    if cred.uid != expected_uid {
        return Err(format!(
            "peer uid {} != expected uid {}",
            cred.uid, expected_uid
        ));
    }
    Ok(())
}

fn send_fds_raw(sock_fd: RawFd, fds: &[RawFd], payload: &[u8]) -> Result<(), String> {
    let mut iov = libc::iovec {
        iov_base: payload.as_ptr() as *mut libc::c_void,
        iov_len: payload.len(),
    };
    let fds_bytes = std::mem::size_of_val(fds);
    let cmsg_space = unsafe { libc::CMSG_SPACE(fds_bytes as u32) } as usize;
    let mut cmsg_buf = vec![0u8; cmsg_space];

    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf.as_mut_ptr() as *mut libc::c_void;
    msg.msg_controllen = cmsg_space as _;

    unsafe {
        let cmsg = libc::CMSG_FIRSTHDR(&msg);
        if cmsg.is_null() {
            return Err("CMSG_FIRSTHDR null".into());
        }
        (*cmsg).cmsg_level = libc::SOL_SOCKET;
        (*cmsg).cmsg_type = libc::SCM_RIGHTS;
        (*cmsg).cmsg_len = libc::CMSG_LEN(fds_bytes as u32) as _;
        std::ptr::copy_nonoverlapping(fds.as_ptr() as *const u8, libc::CMSG_DATA(cmsg), fds_bytes);
        if libc::sendmsg(sock_fd, &msg, 0) < 0 {
            return Err(format!("sendmsg failed: {}", std::io::Error::last_os_error()));
        }
    }
    Ok(())
}

fn send_single_fd(sock_fd: RawFd, fd: RawFd) -> Result<(), String> {
    send_fds_raw(sock_fd, &[fd], b"F")
}

fn send_2_fds(sock_fd: RawFd, fds: [RawFd; 2]) -> Result<(), String> {
    send_fds_raw(sock_fd, &fds, b"P")
}

fn recv_fds_raw(sock_fd: RawFd, expected: usize) -> Result<Vec<RawFd>, String> {
    let mut byte = [0u8; 1];
    let mut iov = libc::iovec {
        iov_base: byte.as_mut_ptr() as *mut libc::c_void,
        iov_len: 1,
    };
    let fds_bytes = expected * std::mem::size_of::<RawFd>();
    let cmsg_space = unsafe { libc::CMSG_SPACE(fds_bytes as u32) } as usize;
    let mut cmsg_buf = vec![0u8; cmsg_space];

    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf.as_mut_ptr() as *mut libc::c_void;
    msg.msg_controllen = cmsg_space as _;

    let n = unsafe { libc::recvmsg(sock_fd, &mut msg, libc::MSG_CMSG_CLOEXEC) };
    if n <= 0 {
        return Err("recvmsg EOF or error".into());
    }

    // Collect EVERY FD delivered across all SCM_RIGHTS control messages so we never leak on error
    let mut collected: Vec<RawFd> = Vec::new();
    let base_hdr_len = unsafe { libc::CMSG_LEN(0) } as usize;
    unsafe {
        let mut cmsg = libc::CMSG_FIRSTHDR(&msg);
        while !cmsg.is_null() {
            if (*cmsg).cmsg_level == libc::SOL_SOCKET && (*cmsg).cmsg_type == libc::SCM_RIGHTS {
                let clen = (*cmsg).cmsg_len as usize;
                if clen >= base_hdr_len {
                    let data_bytes = clen - base_hdr_len;
                    let count = data_bytes / std::mem::size_of::<RawFd>();
                    let data_ptr = libc::CMSG_DATA(cmsg);
                    for i in 0..count {
                        let mut fd: RawFd = -1;
                        std::ptr::copy_nonoverlapping(
                            data_ptr.add(i * std::mem::size_of::<RawFd>()),
                            &mut fd as *mut RawFd as *mut u8,
                            std::mem::size_of::<RawFd>(),
                        );
                        collected.push(fd);
                    }
                }
            }
            cmsg = libc::CMSG_NXTHDR(&msg, cmsg);
        }
    }

    if (msg.msg_flags & libc::MSG_CTRUNC) != 0 {
        for fd in collected {
            if fd >= 0 {
                unsafe { libc::close(fd); }
            }
        }
        return Err("SCM_RIGHTS control message truncated (MSG_CTRUNC)".into());
    }

    if collected.len() != expected || collected.iter().any(|&fd| fd < 0) {
        let got = collected.len();
        for fd in collected {
            if fd >= 0 {
                unsafe { libc::close(fd); }
            }
        }
        return Err(format!(
            "SCM_RIGHTS fd count mismatch: expected {expected}, received {got}"
        ));
    }

    Ok(collected)
}

fn recv_single_fd(sock_fd: RawFd) -> Result<RawFd, String> {
    Ok(recv_fds_raw(sock_fd, 1)?[0])
}

fn recv_2_fds(sock_fd: RawFd) -> Result<(RawFd, RawFd), String> {
    let v = recv_fds_raw(sock_fd, 2)?;
    Ok((v[0], v[1]))
}

fn recv_3_fds(sock_fd: RawFd) -> Result<[RawFd; 3], String> {
    let v = recv_fds_raw(sock_fd, 3)?;
    Ok([v[0], v[1], v[2]])
}

fn write_all_fd(fd: RawFd, data: &[u8]) -> Result<(), String> {
    let mut off = 0;
    while off < data.len() {
        let n = unsafe {
            libc::write(
                fd,
                data[off..].as_ptr() as *const libc::c_void,
                data.len() - off,
            )
        };
        if n <= 0 {
            return Err("write_all_fd failed".into());
        }
        off += n as usize;
    }
    Ok(())
}

fn read_line_fd(fd: RawFd) -> Result<String, String> {
    let mut out = Vec::new();
    let mut b = [0u8; 1];
    loop {
        let n = unsafe { libc::read(fd, b.as_mut_ptr() as *mut libc::c_void, 1) };
        if n <= 0 {
            return Err("read_line_fd EOF".into());
        }
        out.push(b[0]);
        if b[0] == b'\n' || out.len() > 65536 {
            break;
        }
    }
    Ok(String::from_utf8_lossy(&out).into_owned())
}

/// Spawn upstream `virgl_test_server` (`libaegis_virgl.so`) in its own session/process group so
/// stopping the instance or uninstalling atomically cleans up both parent and forked per-client workers.
fn spawn_virgl_server(virgl_bin: &str, virgl_sock: &str) -> Result<i32, String> {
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
            // Auto-terminate if parent aegisd dies unexpectedly + close fork-before-prctl race!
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

    // Wait up to 1.5s for virgl_test_server to bind & chmod(0666) virgl.sock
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

fn terminate_pid_bounded(pid: i32, wait_ms: u64) {
    if pid <= 1 {
        return;
    }
    unsafe {
        let _ = libc::kill(pid, libc::SIGTERM);
    }
    let steps = (wait_ms / 20).max(1);
    for _ in 0..steps {
        let mut st: libc::c_int = 0;
        let wr = unsafe { libc::waitpid(pid, &mut st, libc::WNOHANG) };
        if wr == pid {
            return;
        }
        if unsafe { libc::kill(pid, 0) } != 0
            && std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
        {
            return;
        }
        thread::sleep(Duration::from_millis(20));
    }
    unsafe {
        let _ = libc::kill(pid, libc::SIGKILL);
    }
    for _ in 0..10 {
        let mut st: libc::c_int = 0;
        let wr = unsafe { libc::waitpid(pid, &mut st, libc::WNOHANG) };
        if wr == pid {
            return;
        }
        if unsafe { libc::kill(pid, 0) } != 0
            && std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
        {
            return;
        }
        thread::sleep(Duration::from_millis(20));
    }
}

fn remove_non_symlink_subdir(parent_dir: &str, name: &str) {
    if parent_dir.is_empty() || name.is_empty() || name.contains('/') || name == "." || name == ".." {
        return;
    }
    let path = Path::new(parent_dir).join(name);
    if let Ok(meta) = fs::symlink_metadata(&path) {
        if meta.file_type().is_symlink() {
            let _ = fs::remove_file(&path);
        } else if meta.is_dir() {
            let _ = fs::remove_dir_all(&path);
        } else {
            let _ = fs::remove_file(&path);
        }
    }
}

/// Strictly validate proxy URLs injected into containers: must be `http://` or `socks5h://`
/// pointing strictly to `127.0.0.1:<port>` with zero control characters / whitespace.
fn sanitize_proxy_url(raw: Option<String>) -> Result<Option<String>, String> {
    let Some(s) = raw else {
        return Ok(None);
    };
    let trimmed = s.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.len() > 256 || trimmed.bytes().any(|b| b <= 0x20 || b == 0x7F) {
        return Err("invalid proxy_url: control characters or excessive length".into());
    }
    let rest = if let Some(r) = trimmed.strip_prefix("http://") {
        r
    } else if let Some(r) = trimmed.strip_prefix("socks5h://") {
        r
    } else {
        return Err("invalid proxy_url: scheme must be http:// or socks5h://".into());
    };
    // Split optional user:pass@ prefix (rejecting '/', '?', '#', '@' in userinfo to prevent authority confusion)
    let host_port = if let Some((userinfo, hp)) = rest.rsplit_once('@') {
        if userinfo.bytes().any(|b| matches!(b, b'/' | b'?' | b'#' | b'@')) {
            return Err("invalid proxy_url: illegal authority delimiter in userinfo".into());
        }
        hp.trim_end_matches('/')
    } else {
        rest.trim_end_matches('/')
    };
    let Some((host, port_str)) = host_port.split_once(':') else {
        return Err("invalid proxy_url: missing 127.0.0.1:<port>".into());
    };
    let port: u16 = port_str
        .parse()
        .map_err(|_| "invalid proxy_url: invalid port".to_string())?;
    if host != "127.0.0.1" || port == 0 {
        return Err("invalid proxy_url: host must strictly be 127.0.0.1:<nonzero_port>".into());
    }
    Ok(Some(trimmed.to_string()))
}

fn reap_pid_blocking(pid: i32) {
    if pid <= 1 {
        return;
    }
    let mut st: libc::c_int = 0;
    loop {
        let w = unsafe { libc::waitpid(pid, &mut st, 0) };
        if w < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
            continue;
        }
        break;
    }
}

fn kill_process_group(pgid: i32) {
    if pgid <= 1 {
        return;
    }
    unsafe {
        let _ = libc::kill(-pgid, libc::SIGTERM);
    }
    thread::sleep(Duration::from_millis(80));
    unsafe {
        let _ = libc::kill(-pgid, libc::SIGKILL);
        let mut st: libc::c_int = 0;
        let _ = libc::waitpid(pgid, &mut st, libc::WNOHANG);
    }
}

/// Return true ONLY if `path` is a real Khronos Vulkan ICD JSON manifest (skips AdrenoTools `meta.json`).
fn is_valid_vulkan_icd_json(path: &Path) -> bool {
    let Ok(text) = fs::read_to_string(path) else {
        return false;
    };
    text.contains("\"ICD\"") && text.contains("\"library_path\"")
}

/// Inspect a host driver overlay directory and return `(VK_ICD_FILENAMES path, has_dri_so)`.
fn discover_driver_overlay(host_driver_dir: &str) -> (Option<String>, bool) {
    let Ok(entries) = fs::read_dir(host_driver_dir) else {
        return (None, false);
    };
    let mut explicit_icd: Option<String> = None;
    let mut found_vk_so = false;
    let mut has_dri_so = false;
    for ent in entries.flatten() {
        let path = ent.path();
        let name = ent.file_name().to_string_lossy().to_string();
        if name.ends_with(".json") && explicit_icd.is_none() && is_valid_vulkan_icd_json(&path) {
            explicit_icd = Some(format!("/run/aegis/drivers/{name}"));
        } else if name.ends_with("_dri.so") {
            has_dri_so = true;
        } else if name.ends_with(".so")
            && (name.contains("vulkan") || name.contains("turnip") || name.contains("freedreno"))
        {
            found_vk_so = true;
        }
    }
    let icd = explicit_icd.or_else(|| {
        if found_vk_so {
            Some("/run/aegis/drivers_icd.json".into())
        } else {
            None
        }
    });
    (icd, has_dri_so)
}

/// Generate a standard Khronos Vulkan ICD JSON manifest pointing to the first Linux Vulkan/Turnip .so
/// in /run/aegis/drivers (when no explicit Khronos ICD JSON is already provided — ignores `meta.json`).
fn synthesize_driver_icd_json(host_driver_dir: &str) -> Option<String> {
    let entries = fs::read_dir(host_driver_dir).ok()?;
    for ent in entries.flatten() {
        let path = ent.path();
        let name = ent.file_name().to_string_lossy().to_string();
        if name.ends_with(".json") && is_valid_vulkan_icd_json(&path) {
            return None; // Valid Khronos Vulkan ICD JSON already provided
        }
    }
    for ent in fs::read_dir(host_driver_dir).ok()?.flatten() {
        let name = ent.file_name().to_string_lossy().to_string();
        if name.ends_with(".so")
            && !name.ends_with("_dri.so")
            && (name.contains("vulkan") || name.contains("turnip") || name.contains("freedreno"))
        {
            return Some(format!(
                "{{\n  \"file_format_version\": \"1.0.0\",\n  \"ICD\": {{\n    \"library_path\": \"/run/aegis/drivers/{name}\",\n    \"api_version\": \"1.3.290\"\n  }}\n}}\n"
            ));
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn oci_env_sanitizer_validates_dedups_and_protects_reserved_keys() {
        let raw = vec![
            "FOO=old".into(),
            "FOO=new".into(),
            "POSTGRES_PASSWORD=s3cr3t=with=eq".into(),
            "AEGIS_OCI=0".into(),
            "AEGIS_PAGE_SIZE=123".into(),
            "http_proxy=http://evil:1234".into(),
            "_VALID_9=ok".into(),
        ];
        let clean = sanitize_oci_env(&raw, true).unwrap();
        assert_eq!(
            clean,
            vec![
                "FOO=new".to_string(),
                "POSTGRES_PASSWORD=s3cr3t=with=eq".to_string(),
                "_VALID_9=ok".to_string(),
            ]
        );
        // Without active proxy, user HTTP_PROXY is preserved
        let clean_no_proxy = sanitize_oci_env(&raw, false).unwrap();
        assert!(clean_no_proxy.iter().any(|s| s == "http_proxy=http://evil:1234"));
        assert!(!clean_no_proxy.iter().any(|s| s.starts_with("AEGIS_OCI=")));

        // Invalid key names, missing '=', NUL byte, and excessive count MUST fail closed
        assert!(sanitize_oci_env(&["BAD-KEY=1".into()], false).is_err());
        assert!(sanitize_oci_env(&["1STARTS_DIGIT=1".into()], false).is_err());
        assert!(sanitize_oci_env(&["NO_EQUALS".into()], false).is_err());
        assert!(sanitize_oci_env(&["OK=bad\0val".into()], false).is_err());
        let too_many: Vec<String> = (0..129).map(|i| format!("K_{i}=v")).collect();
        assert!(sanitize_oci_env(&too_many, false).is_err());
    }
}
