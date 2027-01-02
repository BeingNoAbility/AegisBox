//! Hardened AegisBox Container Runtime.
//! Modularized across:
//! - `lifecycle` & `start_oci`: RAII rollback-guarded container startup, stop, OCI reaper & backoff
//! - `bootstrap` & `mounts`: private Mount/UTS/Net NS, `pivot_root`, minimal `/dev`, hardened `/proc` & `/sys`
//! - `exec` & `exec_child`: Lane A / Lane B / L3 `aegis-anchor` / Tier 2 `PID_NS` execution & SAF Exchange
//! - `pty`, `pod`, `volume_lock`, `health`, `sudo_srv`, `oci_ctl_srv`, `display_gpu`

mod bootstrap;
mod display_gpu;
mod exchange;
mod exec;
mod exec_child;
mod exec_stream;
mod health;
mod lifecycle;
mod mounts;
mod oci_ctl_srv;
mod pod;
mod pty;
mod shm_gc;
mod start_oci;
mod storage_ops;
mod sudo_pty;
mod sudo_srv;
mod teardown;
mod volume_lock;
#[cfg(test)]
mod tests;

use aegis_proto::{
    compute_safe_max_disk_gb, host_data_reserve_bytes, DesktopNetworkMode, GpuMode, InstanceState,
    InstanceSummary, OciHealthStatus, OciNetworkMode, OciPortMapping, OciRestartPolicy,
    PowerProfile, ProbeReport, StartInstanceParams, SudoPolicy, DISK_LINUX_MAX_GB,
    HOST_DATA_LOW_WARNING_BUFFER_BYTES,
};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::os::unix::io::{AsFd, FromRawFd, OwnedFd, RawFd};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Instant;

use crate::cgroup::HybridCgroupManager;
use crate::evdev::ExternalInputManager;
use crate::oci_net::OciNetBridge;
use crate::probe::statvfs_data;
use crate::storage::{check_host_data_reserve, file_allocated_and_logical_bytes};
use crate::sys::{lock_or_recover, read_fd, waitpid_status};
use crate::tproxy::{HostNetworkState, HostNicCache, NetRelayConfig};
use crate::trust::{
    validate_helper_bin_dir, validate_presenter_bin, validate_trusted_helper_exe,
};
use crate::unix_util::zeroize_string;
use crate::usb::{DesktopUsbTarget, UsbPassthroughManager};
use crate::vpn_bridge::VpnProxyBridge;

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
    pub xlorie_has_xkb: bool,
    pub xlorie_bin: Option<String>,
    pub xlorie_params: Option<(u32, u32, u32, u32)>,
    pub gpu_mode_active: GpuMode,
    pub virgl_pid: Option<i32>,
    pub virgl_stop: Arc<AtomicBool>,
    pub driver_icd_in_container: Option<String>,
    pub driver_has_dri_so: bool,
    pub has_sysvshm_shim: bool,
    pub sudo_policy: SudoPolicy,
    pub sudo_token: Option<String>,
    pub proxy_url: Option<String>,
    pub guest_tz: Option<String>,
    pub requested_locale: Option<String>,
    pub guest_locale: aegis_proto::locale::ResolvedGuestLocale,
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
    pub transparent_net_active: bool,
    pub desktop_network_mode: DesktopNetworkMode,
    pub desktop_published_ports: Vec<OciPortMapping>,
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
    pub storage_guard_frozen: bool,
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

pub(super) fn wait_status_to_exit_code(status: libc::c_int) -> i32 {
    if libc::WIFEXITED(status) {
        libc::WEXITSTATUS(status)
    } else if libc::WIFSIGNALED(status) {
        128 + libc::WTERMSIG(status)
    } else {
        1
    }
}

pub struct SpawnHandle {
    pub pid: i32,
    pub wait_fd: Option<RawFd>,
}

impl SpawnHandle {
    pub fn wait_exit_code(self) -> i32 {
        if let Some(fd) = self.wait_fd {
            // SAFETY: `SpawnHandle` exclusively owns `wait_fd` received from `spawn_via_l3_anchor`;
            // consuming `self` transfers ownership to `OwnedFd` so it is closed once on drop.
            let wait_fd = unsafe { OwnedFd::from_raw_fd(fd) };
            let mut buf = [0u8; 4];
            let mut off = 0;
            while off < 4 {
                match read_fd(wait_fd.as_fd(), &mut buf[off..]) {
                    Ok(0) => break,
                    Ok(n) => off += n,
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(_) => break,
                }
            }
            if off == 4 {
                i32::from_ne_bytes(buf)
            } else {
                1
            }
        } else {
            let status = loop {
                match waitpid_status(self.pid, 0) {
                    Ok((_, st)) => break st,
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(_) => return 1,
                }
            };
            wait_status_to_exit_code(status)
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
    pub host_net_state: Arc<Mutex<HostNetworkState>>,
    pub host_nic_cache: Arc<HostNicCache>,
    pub vpn_bridge: Mutex<Option<Arc<VpnProxyBridge>>>,
    pub(super) next_inst_gen: AtomicU64,
    pub(super) next_pod_seq: AtomicU32,
    lifecycle_locks: Mutex<HashMap<u32, Arc<Mutex<()>>>>,
    pub instances: Mutex<HashMap<u32, RunningInstance>>,
    pub pods: Mutex<HashMap<String, Arc<PodState>>>,
    pub(super) exited_oci_codes: Mutex<HashMap<u32, ExitedOciRecord>>,
    pub(super) pending_restarts: Mutex<HashMap<u32, Arc<AtomicBool>>>,
    pub(super) shutting_down: AtomicBool,
    pub mounted_volumes: Mutex<HashMap<PathBuf, (u32, u64, fs::File)>>,
    pub storage_guard_wake: Arc<(Mutex<bool>, Condvar)>,
    pub host_low_storage: Arc<AtomicBool>,
    pub(super) active_exclusive_tasks: Arc<Mutex<HashSet<u32>>>,
    pub external_input: Arc<ExternalInputManager>,
    pub usb: Arc<UsbPassthroughManager>,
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
            host_net_state: Arc::new(Mutex::new(HostNetworkState::default())),
            host_nic_cache: HostNicCache::new(),
            vpn_bridge: Mutex::new(None),
            next_inst_gen: AtomicU64::new(1),
            next_pod_seq: AtomicU32::new(1),
            lifecycle_locks: Mutex::new(HashMap::new()),
            instances: Mutex::new(HashMap::new()),
            pods: Mutex::new(HashMap::new()),
            exited_oci_codes: Mutex::new(HashMap::new()),
            pending_restarts: Mutex::new(HashMap::new()),
            shutting_down: AtomicBool::new(false),
            mounted_volumes: Mutex::new(HashMap::new()),
            storage_guard_wake: Arc::new((Mutex::new(false), Condvar::new())),
            host_low_storage: Arc::new(AtomicBool::new(false)),
            active_exclusive_tasks: Arc::new(Mutex::new(HashSet::new())),
            external_input: Arc::new(ExternalInputManager::new()),
            usb: UsbPassthroughManager::new_started(),
        }
    }

    /// Resolve a running Desktop Linux host target for USB passthrough (strictly rejects OCI).
    pub fn desktop_usb_target(&self, id: u32) -> Result<DesktopUsbTarget, String> {
        let guard = lock_or_recover(&self.instances);
        let inst = guard
            .get(&id)
            .ok_or_else(|| format!("instance {id} is not running"))?;
        if inst.is_oci {
            return Err(format!(
                "instance {id} is an OCI container; USB passthrough is only supported for Desktop Linux hosts"
            ));
        }
        if inst.state != InstanceState::Running {
            return Err(format!(
                "instance {id} is not running (state={:?})",
                inst.state
            ));
        }
        Ok(DesktopUsbTarget {
            instance_id: id,
            leader_pid: inst.leader_pid,
            lane_a_uid: inst.lane_a_uid,
            cgroup_dir: self
                .cgroups
                .v2_instance_dir(id)
                .to_string_lossy()
                .into_owned(),
        })
    }

    /// Resolve `.xaux/evdev.sock` for a currently running desktop instance.
    pub fn evdev_sock_path_for_instance(&self, id: u32) -> Option<String> {
        let guard = lock_or_recover(&self.instances);
        let inst = guard.get(&id)?;
        if inst.state != InstanceState::Running || inst.is_oci {
            return None;
        }
        Some(format!("{}/.xaux/evdev.sock", inst.host_socket_dir))
    }

    pub fn wake_storage_guard(&self) {
        let (lock, cvar) = &*self.storage_guard_wake;
        if let Ok(mut notified) = lock.lock() {
            *notified = true;
            cvar.notify_all();
        }
    }

    pub fn has_running_non_frozen_instances(&self) -> bool {
        lock_or_recover(&self.instances)
            .values()
            .any(|i| i.state == InstanceState::Running)
    }

    pub fn has_active_workloads(&self) -> bool {
        !lock_or_recover(&self.instances).is_empty() || !lock_or_recover(&self.pods).is_empty()
    }

    /// Return a `ProbeReport` with live host `/data` free space, reserve, safe cap, low-storage state,
    /// and live `/proc/self/exe` deleted status for seamless APK upgrade handoff.
    pub fn fresh_probe_report(&self) -> ProbeReport {
        let mut p = self.probe.clone();
        let (total, avail) = statvfs_data();
        let reserve = host_data_reserve_bytes(total);
        let low = total > 0 && avail < reserve.saturating_add(HOST_DATA_LOW_WARNING_BUFFER_BYTES);
        self.host_low_storage.store(low, Ordering::Relaxed);
        p.data_total_bytes = total;
        p.data_avail_bytes = avail;
        p.data_reserve_bytes = reserve;
        p.safe_max_disk_gb = compute_safe_max_disk_gb(total, avail, DISK_LINUX_MAX_GB);
        p.host_low_storage = low;
        p.daemon_protocol_rev = aegis_proto::DAEMON_PROTOCOL_REV;
        p.daemon_exe_deleted = crate::watchdog::is_self_exe_deleted();
        p
    }

    /// Tier-2 storage guard: atomically `cgroup.freeze` all currently Running instances (< 1ms).
    /// Acquires per-instance `lifecycle_mutex` with `try_lock()` so concurrent Stop/Restart is never corrupted.
    pub fn freeze_running_for_storage_guard(&self) -> usize {
        let ids: Vec<u32> = {
            let guard = lock_or_recover(&self.instances);
            guard
                .values()
                .filter(|i| i.state == InstanceState::Running)
                .map(|i| i.id)
                .collect()
        };
        let mut frozen = 0usize;
        for id in ids {
            let lc_mu = self.lifecycle_mutex(id);
            let Ok(_lc_guard) = lc_mu.try_lock() else {
                continue;
            };
            let still_running = lock_or_recover(&self.instances)
                .get(&id)
                .map(|i| i.state == InstanceState::Running)
                .unwrap_or(false);
            if !still_running {
                continue;
            }
            self.external_input.release_if_instance(id);
            if self.cgroups.freeze(id).is_ok() {
                let bridge = {
                    let mut guard = lock_or_recover(&self.instances);
                    if let Some(inst) = guard.get_mut(&id) {
                        inst.state = InstanceState::Frozen;
                        inst.storage_guard_frozen = true;
                        if inst.oci_pod_id.is_none() {
                            inst.oci_net_bridge.clone()
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                };
                if let Some(br) = bridge {
                    br.set_frozen(true);
                }
                frozen += 1;
            }
        }
        frozen
    }

    /// Tier-1 storage guard: trigger online `FITRIM(minlen)` on all currently Running instances.
    /// Uses non-blocking `lifecycle_mutex.try_lock()` so slow teardowns never stall the storage guard.
    pub fn auto_trim_running_instances(&self, minlen: u64) -> u64 {
        let ids: Vec<u32> = {
            let guard = lock_or_recover(&self.instances);
            guard
                .values()
                .filter(|i| i.state == InstanceState::Running)
                .map(|i| i.id)
                .collect()
        };
        let mut total_reclaimed = 0u64;
        for id in ids {
            let lc_mu = self.lifecycle_mutex(id);
            let Ok(_lc_guard) = lc_mu.try_lock() else {
                continue;
            };
            let still_running = lock_or_recover(&self.instances)
                .get(&id)
                .map(|i| i.state == InstanceState::Running)
                .unwrap_or(false);
            if !still_running {
                continue;
            }
            if let Ok(r) = self.trim_instance_locked(id, minlen) {
                total_reclaimed = total_reclaimed.saturating_add(r.reclaimed_bytes);
            }
        }
        total_reclaimed
    }

    pub(super) fn lifecycle_mutex(&self, id: u32) -> Arc<Mutex<()>> {
        let mut map = lock_or_recover(&self.lifecycle_locks);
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

    pub fn list_instances(&self) -> Vec<InstanceSummary> {
        let mut out: Vec<InstanceSummary> = {
            let guard = lock_or_recover(&self.instances);
            guard
                .values()
                .map(|inst| {
                    let pids = self.cgroups.list_pids(inst.id);
                    let mem = self.cgroups.memory_usage_bytes(inst.id);
                    let (disk_used_bytes, disk_logical_bytes) =
                        file_allocated_and_logical_bytes(&inst.image_path);
                    let delta_used_bytes = inst
                        .overlay_delta_path
                        .as_deref()
                        .map(|p| file_allocated_and_logical_bytes(p).0)
                        .unwrap_or(0);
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
                        transparent_net_active: inst.transparent_net_active,
                        desktop_network_mode: inst.desktop_network_mode,
                        mirrored_ports: inst
                            .oci_net_bridge
                            .as_ref()
                            .map(|b| b.mirrored_ports())
                            .unwrap_or_default(),
                        oci_health_status: *lock_or_recover(&inst.oci_health_status),
                        oci_health_failing_streak: inst
                            .oci_health_failing_streak
                            .load(Ordering::Relaxed),
                        oci_ctl_enabled: inst.oci_ctl_enabled,
                        disk_used_bytes,
                        disk_logical_bytes,
                        delta_used_bytes,
                        storage_guard_frozen: inst.storage_guard_frozen,
                    }
                })
                .collect()
        };
        let live_ids: HashSet<u32> = out.iter().map(|s| s.id).collect();
        let exited = lock_or_recover(&self.exited_oci_codes);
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
                transparent_net_active: false,
                desktop_network_mode: DesktopNetworkMode::default(),
                mirrored_ports: Vec::new(),
                oci_health_status: None,
                oci_health_failing_streak: 0,
                oci_ctl_enabled: false,
                disk_used_bytes: 0,
                disk_logical_bytes: 0,
                delta_used_bytes: 0,
                storage_guard_frozen: false,
            });
        }
        out
    }

    /// Returns true if `image_path` (canonicalized) is currently mounted as base or delta by ANY running instance.
    pub fn is_image_in_use(&self, image_path: &str) -> bool {
        let target = fs::canonicalize(image_path).unwrap_or_else(|_| PathBuf::from(image_path));
        let guard = lock_or_recover(&self.instances);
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
        lock_or_recover(&self.instances).contains_key(&id)
    }

    pub fn set_power_profile(&self, id: u32, profile: PowerProfile) -> Result<(), String> {
        {
            let mut guard = lock_or_recover(&self.instances);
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
        let lc_mu = self.lifecycle_mutex(id);
        let _lc_guard = lock_or_recover(&lc_mu);
        self.external_input.release_if_instance(id);
        self.cgroups.freeze(id)?;
        let (bridge, leader_pid) = {
            let mut guard = lock_or_recover(&self.instances);
            if let Some(inst) = guard.get_mut(&id) {
                inst.state = InstanceState::Frozen;
                let br = if inst.oci_pod_id.is_none() {
                    inst.oci_net_bridge.clone()
                } else {
                    None
                };
                (br, Some(inst.leader_pid))
            } else {
                (None, None)
            }
        };
        if let Some(br) = bridge {
            br.set_frozen(true);
        }
        if let Some(lpid) = leader_pid {
            let _ = shm_gc::sweep_instance_shm_rm(&self.cgroups.info.v2_root, id, lpid);
        }
        Ok(())
    }

    pub fn thaw_instance(&self, id: u32) -> Result<(), String> {
        let lc_mu = self.lifecycle_mutex(id);
        let _lc_guard = lock_or_recover(&lc_mu);
        if let Err(e) = check_host_data_reserve() {
            if let Some(inst) = lock_or_recover(&self.instances).get_mut(&id) {
                inst.storage_guard_frozen = true;
            }
            self.host_low_storage.store(true, Ordering::Relaxed);
            return Err(format!("STORAGE_GUARD_LOW_SPACE: {e}"));
        }
        self.cgroups.thaw(id)?;
        let bridge = {
            let mut guard = lock_or_recover(&self.instances);
            if let Some(inst) = guard.get_mut(&id) {
                inst.state = InstanceState::Running;
                inst.storage_guard_frozen = false;
                if inst.oci_pod_id.is_none() {
                    inst.oci_net_bridge.clone()
                } else {
                    None
                }
            } else {
                None
            }
        };
        if let Some(br) = bridge {
            br.set_frozen(false);
        }
        self.wake_storage_guard();
        Ok(())
    }
}
