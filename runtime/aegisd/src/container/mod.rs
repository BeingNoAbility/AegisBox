//! Hardened AegisBox Container Runtime.
//! Modularized across:
//! - `lifecycle` & `start_oci`: RAII rollback-guarded container startup, stop, OCI reaper & backoff
//! - `bootstrap` & `mounts`: private Mount/UTS/Net NS, `pivot_root`, minimal `/dev`, hardened `/proc` & `/sys`
//! - `exec` & `exec_child`: Lane A / Lane B / L3 `aegis-anchor` / Tier 2 `PID_NS` execution & SAF Exchange
//! - `pty`, `pod`, `volume_lock`, `health`, `sudo_srv`, `oci_ctl_srv`, `display_gpu`

mod bootstrap;
mod display_gpu;
mod exec;
mod exec_child;
mod health;
mod lifecycle;
mod mounts;
mod oci_ctl_srv;
mod pod;
mod pty;
mod start_oci;
mod sudo_srv;
mod teardown;
mod volume_lock;
#[cfg(test)]
mod tests;

use aegis_proto::{
    GpuMode, InstanceState, InstanceSummary, OciHealthStatus, OciNetworkMode, OciPortMapping,
    OciRestartPolicy, PowerProfile, ProbeReport, StartInstanceParams, SudoPolicy,
};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::os::unix::io::RawFd;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Instant;

use crate::cgroup::HybridCgroupManager;
use crate::oci_net::{extract_proxy_port, OciNetBridge};
use crate::oci_tun::NetRelayConfig;
use crate::storage::{fstrim_fd, fstrim_path};
use crate::trust::{
    sanitize_proxy_url, validate_helper_bin_dir, validate_presenter_bin,
    validate_trusted_helper_exe,
};
use crate::unix_util::zeroize_string;

pub(super) const RLIMIT_NPROC_DEFAULT: u64 = 4096;
pub(super) const MAX_CONCURRENT_SUDO: usize = 16;
pub(super) const MAX_SUDO_REQ_BYTES: u64 = 65536;
pub(super) const MAX_CONCURRENT_OCI_CTL: usize = 8;
pub(super) const MAX_OCI_CTL_REQ_BYTES: u64 = 16384;
pub(super) const MAX_OCI_CTL_LOG_BYTES: usize = 32 * 1024;
pub(super) const MAX_ACTIVE_PODS: usize = 16;
const MAX_OCI_ENV_VARS: usize = 128;
const MAX_OCI_ENV_TOTAL_BYTES: usize = 64 * 1024;
pub(super) const OCI_CRASH_LOOP_WINDOW_SECS: u64 = 60;
pub(super) const OCI_CRASH_LOOP_MAX_CRASHES: usize = 5;
pub(super) const OCI_SHORT_RUN_SECS: u64 = 15;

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
        let rest_ok = kb[1..]
            .iter()
            .all(|b| b.is_ascii_alphanumeric() || *b == b'_');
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
pub(super) struct OciRestartTracker {
    pub(super) restart_count: u32,
    pub(super) backoff_step: u32,
    pub(super) recent_crashes: VecDeque<Instant>,
    pub(super) crash_loop: bool,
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
    pub sudo_wake_wr: Mutex<Option<fs::File>>,
    pub ov_upper_fd: Option<RawFd>,
    pub anchor_ctrl_fd: Option<Arc<Mutex<RawFd>>>,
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
    pub(super) oci_env: Vec<String>,
    pub(super) oci_restart_params: Option<Box<StartInstanceParams>>,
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

pub(super) struct ExitedOciRecord {
    pub(super) name: String,
    pub(super) lane_a_uid: u32,
    pub(super) oci_uid_base: Option<u32>,
    pub(super) oci_network_mode: Option<OciNetworkMode>,
    pub(super) oci_ports: Vec<OciPortMapping>,
    pub(super) oci_pod_id: Option<String>,
    pub(super) oci_service_name: Option<String>,
    pub(super) exit_code: i32,
    pub(super) restart_count: u32,
    pub(super) crash_loop: bool,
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
            unsafe {
                libc::close(fd);
            }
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
    pub net_relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    pub(super) next_inst_gen: AtomicU64,
    pub(super) next_pod_seq: AtomicU32,
    lifecycle_locks: Mutex<HashMap<u32, Arc<Mutex<()>>>>,
    pub instances: Mutex<HashMap<u32, RunningInstance>>,
    pub pods: Mutex<HashMap<String, Arc<PodState>>>,
    pub(super) exited_oci_codes: Mutex<HashMap<u32, ExitedOciRecord>>,
    pub(super) pending_restarts: Mutex<HashMap<u32, Arc<AtomicBool>>>,
    pub(super) shutting_down: AtomicBool,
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

    pub(super) fn lifecycle_mutex(&self, id: u32) -> Arc<Mutex<()>> {
        let mut map = self.lifecycle_locks.lock().unwrap();
        Arc::clone(map.entry(id).or_insert_with(|| Arc::new(Mutex::new(()))))
    }

    pub fn validate_helper_bin_dir(&self, dir: &str) -> Result<PathBuf, String> {
        validate_helper_bin_dir(self.native_lib_dir.as_deref(), &self.app_data_dir, dir)
    }

    pub fn validate_presenter_bin(&self, bin: &str) -> Result<PathBuf, String> {
        validate_presenter_bin(self.native_lib_dir.as_deref(), &self.app_data_dir, bin)
    }

    pub(super) fn validate_trusted_helper_exe(
        &self,
        candidate: &Path,
        expected_name: &str,
    ) -> Result<PathBuf, String> {
        validate_trusted_helper_exe(
            self.native_lib_dir.as_deref(),
            &self.app_data_dir,
            candidate,
            expected_name,
        )
    }

    /// Validate and update the active App `0700` reverse-connect `AF_UNIX` net relay config.
    pub fn update_net_relay(
        &self,
        sock_path: Option<String>,
        token: Option<String>,
    ) -> Result<(), String> {
        let Some(sp) = sock_path
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
        else {
            *self.net_relay_cfg.lock().unwrap() = None;
            return Ok(());
        };
        let Some(tok) = token
            .map(|t| t.trim().to_string())
            .filter(|t| t.len() == 64)
        else {
            return Err("net_relay_token must be a 64-char hex 256-bit token".into());
        };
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

    pub fn is_running(&self, id: u32) -> bool {
        self.instances.lock().unwrap().contains_key(&id)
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
        if let Some(fd) = ov_upper_fd {
            return fstrim_fd(fd);
        }
        let mut p = [0i32; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return Err("pipe2 failed".into());
        }
        let cpid = unsafe { libc::fork() };
        if cpid == 0 {
            unsafe {
                libc::close(p[0]);
            }
            let r = (|| -> Result<u64, String> {
                mounts::enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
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
        unsafe {
            libc::close(p[1]);
        }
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
}
