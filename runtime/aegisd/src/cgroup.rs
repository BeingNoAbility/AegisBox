//! Hybrid Cgroup v1/v2 Manager for AegisBox.
//! - v2 (/sys/fs/cgroup/aegis/inst_<id>): process tracking, cgroup.freeze, cgroup.kill, Phantom Process Killer immunity.
//! - v1/v2 adaptive routing for cpuset (handles Android `noprefix` -> `cpus`/`mems` parent copy before PID attach to avoid -ENOSPC),
//!   cpu, and 3-tier memory wall (v2 memory.max -> v1 /dev/memcg -> guest-only oom_score_adj=+500 while keeping aegisd at -500).

use aegis_proto::{CgroupProbe, PowerProfile};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::thread;
use std::time::Duration;

const AEGIS_CG_NAME: &str = "aegis";

#[derive(Debug, Clone)]
pub struct HybridCgroupManager {
    pub info: CgroupProbe,
}

impl HybridCgroupManager {
    pub fn new(info: CgroupProbe) -> Self {
        Self { info }
    }

    /// Move aegisd out of Android's uid_* cgroup into /sys/fs/cgroup/aegis/supervisor
    /// and protect aegisd with oom_score_adj = -500.
    pub fn setup_supervisor(&self) -> Result<(), String> {
        let aegis_root = PathBuf::from(&self.info.v2_root).join(AEGIS_CG_NAME);
        let sup_dir = aegis_root.join("supervisor");
        fs::create_dir_all(&sup_dir).map_err(|e| format!("create supervisor cgroup failed: {e}"))?;

        let my_pid = std::process::id().to_string();
        fs::write(sup_dir.join("cgroup.procs"), &my_pid)
            .map_err(|e| format!("attach supervisor to cgroup v2 failed: {e}"))?;

        // Enable available controllers strictly on our OWN `/sys/fs/cgroup/aegis/cgroup.subtree_control`
        // (NEVER mutating host root `/sys/fs/cgroup/cgroup.subtree_control`!) so pure v2 Android 15/16+
        // exposes `memory.max`, `cpu.weight`, and `cpuset.cpus` inside `aegis/inst_<id>/`!
        if let Ok(avail) = fs::read_to_string(aegis_root.join("cgroup.controllers")) {
            let sub_ctrl = aegis_root.join("cgroup.subtree_control");
            for ctrl in ["memory", "cpu", "cpuset"] {
                if avail.split_whitespace().any(|c| c == ctrl) {
                    let _ = fs::write(&sub_ctrl, format!("+{ctrl}"));
                }
            }
        }

        // Keep aegisd protected against lmkd even under extreme guest memory pressure
        let _ = fs::write("/proc/self/oom_score_adj", "-500");

        // Also ensure parent aegis dirs exist in active v1 trees (cpuset copies parent cpus/mems!)
        if let Some(ref cpuset_root) = self.info.v1_cpuset_root {
            let parent = Path::new(cpuset_root);
            let aegis_cpuset = parent.join(AEGIS_CG_NAME);
            if fs::create_dir_all(&aegis_cpuset).is_ok() {
                let _ = self.copy_v1_cpuset_config(parent, &aegis_cpuset);
            }
        }
        if let Some(ref memcg_root) = self.info.v1_memcg_root {
            let _ = fs::create_dir_all(Path::new(memcg_root).join(AEGIS_CG_NAME));
        }
        if let Some(ref cpuctl_root) = self.info.v1_cpuctl_root {
            let _ = fs::create_dir_all(Path::new(cpuctl_root).join(AEGIS_CG_NAME));
        }
        Ok(())
    }

    fn cpuset_file_names(&self) -> (&'static str, &'static str) {
        if self.info.v1_cpuset_noprefix {
            ("cpus", "mems")
        } else {
            ("cpuset.cpus", "cpuset.mems")
        }
    }

    fn copy_v1_cpuset_config(&self, parent: &Path, child: &Path) -> Result<(), String> {
        let (cpus_f, mems_f) = self.cpuset_file_names();
        let cpus_val = fs::read_to_string(parent.join(cpus_f))
            .or_else(|_| fs::read_to_string(parent.join("cpus")))
            .or_else(|_| fs::read_to_string(parent.join("cpuset.cpus")))
            .map_err(|e| format!("read parent cpuset cpus failed: {e}"))?;
        let mems_val = fs::read_to_string(parent.join(mems_f))
            .or_else(|_| fs::read_to_string(parent.join("mems")))
            .or_else(|_| fs::read_to_string(parent.join("cpuset.mems")))
            .map_err(|e| format!("read parent cpuset mems failed: {e}"))?;

        let cpus_target = if child.join(cpus_f).exists() {
            child.join(cpus_f)
        } else if child.join("cpus").exists() {
            child.join("cpus")
        } else {
            child.join("cpuset.cpus")
        };
        let mems_target = if child.join(mems_f).exists() {
            child.join(mems_f)
        } else if child.join("mems").exists() {
            child.join("mems")
        } else {
            child.join("cpuset.mems")
        };

        fs::write(&cpus_target, cpus_val.trim())
            .map_err(|e| format!("write {} failed: {e}", cpus_target.display()))?;
        fs::write(&mems_target, mems_val.trim())
            .map_err(|e| format!("write {} failed: {e}", mems_target.display()))?;
        Ok(())
    }

    pub fn v2_instance_dir(&self, inst_id: u32) -> PathBuf {
        PathBuf::from(&self.info.v2_root)
            .join(AEGIS_CG_NAME)
            .join(format!("inst_{inst_id}"))
    }

    /// Dedicated cgroup v2 slice for privileged per-instance helper processes
    /// (`libaegis_virgl.so` + its forked workers, `libaegis_presenter.so`) so `cgroup.kill=1`
    /// atomically terminates all helpers & workers on stop_instance or uninstall with zero orphans!
    pub fn v2_helpers_dir(&self, inst_id: u32) -> PathBuf {
        PathBuf::from(&self.info.v2_root)
            .join(AEGIS_CG_NAME)
            .join(format!("helpers_{inst_id}"))
    }

    pub fn attach_helper_pid(&self, inst_id: u32, pid: i32) -> Result<(), String> {
        let dir = self.v2_helpers_dir(inst_id);
        fs::create_dir_all(&dir).map_err(|e| format!("mkdir v2 helpers slice failed: {e}"))?;
        fs::write(dir.join("cgroup.procs"), pid.to_string())
            .map_err(|e| format!("attach helper pid {pid} to v2 helpers slice failed: {e}"))?;
        Ok(())
    }

    fn kill_and_remove_v2_dir(&self, v2_dir: &Path) {
        if !v2_dir.exists() {
            return;
        }
        let procs_path = v2_dir.join("cgroup.procs");
        let list_dir_pids = || -> Vec<i32> {
            fs::read_to_string(&procs_path)
                .map(|c| {
                    c.lines()
                        .filter_map(|l| l.trim().parse::<i32>().ok())
                        .collect()
                })
                .unwrap_or_default()
        };
        let _ = fs::write(v2_dir.join("cgroup.freeze"), "1");
        let kill_file = v2_dir.join("cgroup.kill");
        let killed_via_v2 = kill_file.exists() && fs::write(&kill_file, "1").is_ok();
        if !killed_via_v2 {
            for pid in list_dir_pids() {
                unsafe {
                    let _ = libc::kill(pid, libc::SIGKILL);
                }
            }
        }
        let _ = fs::write(v2_dir.join("cgroup.freeze"), "0");
        for _ in 0..40 {
            let pids = list_dir_pids();
            if pids.is_empty() {
                break;
            }
            for pid in pids {
                unsafe {
                    let _ = libc::kill(pid, libc::SIGKILL);
                }
            }
            thread::sleep(Duration::from_millis(50));
        }
        let _ = fs::remove_dir(v2_dir);
    }

    pub fn kill_and_cleanup_helpers(&self, inst_id: u32) {
        let hdir = self.v2_helpers_dir(inst_id);
        self.kill_and_remove_v2_dir(&hdir);
    }

    /// Dedicated cgroup v2 slice for an explicit Opt-In Pod's sleeping NetNS holder process
    /// (`/sys/fs/cgroup/aegis/pod_<safe_id>`), automatically reaped on `StopPod` or traceless uninstall!
    pub fn v2_pod_dir(&self, pod_id: &str) -> PathBuf {
        let safe: String = pod_id
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
            .take(48)
            .collect();
        PathBuf::from(&self.info.v2_root)
            .join(AEGIS_CG_NAME)
            .join(format!("pod_{safe}"))
    }

    pub fn attach_pod_holder_pid(&self, pod_id: &str, pid: i32) -> Result<(), String> {
        let dir = self.v2_pod_dir(pod_id);
        fs::create_dir_all(&dir).map_err(|e| format!("mkdir v2 pod slice failed: {e}"))?;
        fs::write(dir.join("cgroup.procs"), pid.to_string())
            .map_err(|e| format!("attach pod holder pid {pid} to v2 pod slice failed: {e}"))?;
        Ok(())
    }

    pub fn kill_and_cleanup_pod(&self, pod_id: &str) {
        let pdir = self.v2_pod_dir(pod_id);
        self.kill_and_remove_v2_dir(&pdir);
    }

    /// Create v2 + applicable v1 cgroups for an instance.
    /// Returns `true` if a kernel memory controller wall (v2 or v1 memcg) is active,
    /// `false` if we must apply the tier-3 fallback (guest oom_score_adj = +500).
    pub fn create_instance_slice(
        &self,
        inst_id: u32,
        memory_limit_mb: Option<u64>,
    ) -> Result<bool, String> {
        let v2_dir = self.v2_instance_dir(inst_id);
        fs::create_dir_all(&v2_dir).map_err(|e| format!("mkdir v2 slice failed: {e}"))?;

        let mem_bytes = memory_limit_mb
            .map(|mb| mb.saturating_mul(1024 * 1024))
            .unwrap_or_else(default_memory_limit_bytes);
        let soft_bytes = (mem_bytes as f64 * 0.8) as u64;

        let mut mem_controller_active = false;

        // Tier 1 memory wall: cgroup v2 memory.max
        if self.info.v2_has_memory && v2_dir.join("memory.max").exists() {
            let _ = fs::write(v2_dir.join("memory.high"), soft_bytes.to_string());
            if fs::write(v2_dir.join("memory.max"), mem_bytes.to_string()).is_ok() {
                mem_controller_active = true;
            }
        }

        // Tier 2 memory wall: cgroup v1 /dev/memcg
        if !mem_controller_active {
            if let Some(ref memcg_root) = self.info.v1_memcg_root {
                let d = Path::new(memcg_root)
                    .join(AEGIS_CG_NAME)
                    .join(format!("inst_{inst_id}"));
                if fs::create_dir_all(&d).is_ok() {
                    let _ = fs::write(d.join("memory.soft_limit_in_bytes"), soft_bytes.to_string());
                    if fs::write(d.join("memory.limit_in_bytes"), mem_bytes.to_string()).is_ok() {
                        mem_controller_active = true;
                    }
                }
            }
        }

        // v1 cpuset (MUST copy parent cpus/mems before attaching any PID!)
        if let Some(ref cpuset_root) = self.info.v1_cpuset_root {
            let parent = Path::new(cpuset_root).join(AEGIS_CG_NAME);
            let _ = fs::create_dir_all(&parent);
            let _ = self.copy_v1_cpuset_config(Path::new(cpuset_root), &parent);
            let d = parent.join(format!("inst_{inst_id}"));
            if fs::create_dir_all(&d).is_ok() {
                let _ = self.copy_v1_cpuset_config(&parent, &d);
            }
        }

        // v1 cpuctl
        if let Some(ref cpuctl_root) = self.info.v1_cpuctl_root {
            let d = Path::new(cpuctl_root)
                .join(AEGIS_CG_NAME)
                .join(format!("inst_{inst_id}"));
            let _ = fs::create_dir_all(&d);
        }

        Ok(mem_controller_active)
    }

    pub fn attach_pid(
        &self,
        inst_id: u32,
        pid: i32,
        apply_guest_oom_fallback: bool,
    ) -> Result<(), String> {
        let pid_str = pid.to_string();
        let v2_dir = self.v2_instance_dir(inst_id);
        fs::write(v2_dir.join("cgroup.procs"), &pid_str)
            .map_err(|e| format!("attach pid {pid} to v2 cgroup failed: {e}"))?;

        if let Some(ref memcg_root) = self.info.v1_memcg_root {
            let p = Path::new(memcg_root)
                .join(AEGIS_CG_NAME)
                .join(format!("inst_{inst_id}"))
                .join("cgroup.procs");
            if p.exists() {
                let _ = fs::write(&p, &pid_str);
            }
        }

        if let Some(ref cpuset_root) = self.info.v1_cpuset_root {
            let p = Path::new(cpuset_root)
                .join(AEGIS_CG_NAME)
                .join(format!("inst_{inst_id}"))
                .join("cgroup.procs");
            if p.exists() {
                let _ = fs::write(&p, &pid_str);
            }
        }

        if let Some(ref cpuctl_root) = self.info.v1_cpuctl_root {
            let p = Path::new(cpuctl_root)
                .join(AEGIS_CG_NAME)
                .join(format!("inst_{inst_id}"))
                .join("cgroup.procs");
            if p.exists() {
                let _ = fs::write(&p, &pid_str);
            }
        }

        // Tier-3 memory protection fallback: ONLY guest tasks get +500; aegisd remains at -500.
        if apply_guest_oom_fallback {
            let _ = fs::write(format!("/proc/{pid}/oom_score_adj"), "500");
        }
        Ok(())
    }

    pub fn list_pids(&self, inst_id: u32) -> HashSet<i32> {
        let mut set = HashSet::new();
        let procs = self.v2_instance_dir(inst_id).join("cgroup.procs");
        if let Ok(content) = fs::read_to_string(procs) {
            for line in content.lines() {
                if let Ok(pid) = line.trim().parse::<i32>() {
                    set.insert(pid);
                }
            }
        }
        set
    }

    pub fn memory_usage_bytes(&self, inst_id: u32) -> u64 {
        let v2_cur = self.v2_instance_dir(inst_id).join("memory.current");
        if let Ok(s) = fs::read_to_string(v2_cur) {
            if let Ok(v) = s.trim().parse::<u64>() {
                return v;
            }
        }
        if let Some(ref memcg_root) = self.info.v1_memcg_root {
            let v1_cur = Path::new(memcg_root)
                .join(AEGIS_CG_NAME)
                .join(format!("inst_{inst_id}"))
                .join("memory.usage_in_bytes");
            if let Ok(s) = fs::read_to_string(v1_cur) {
                if let Ok(v) = s.trim().parse::<u64>() {
                    return v;
                }
            }
        }
        // Fallback: sum VmRSS from /proc/<pid>/status for container tasks
        let mut rss_kb: u64 = 0;
        for pid in self.list_pids(inst_id) {
            if let Ok(st) = fs::read_to_string(format!("/proc/{pid}/status")) {
                for line in st.lines() {
                    if let Some(rest) = line.strip_prefix("VmRSS:") {
                        if let Some(num) = rest.split_whitespace().next() {
                            if let Ok(v) = num.parse::<u64>() {
                                rss_kb = rss_kb.saturating_add(v);
                            }
                        }
                        break;
                    }
                }
            }
        }
        rss_kb.saturating_mul(1024)
    }

    pub fn freeze(&self, inst_id: u32) -> Result<(), String> {
        let p = self.v2_instance_dir(inst_id).join("cgroup.freeze");
        fs::write(&p, "1").map_err(|e| format!("freeze failed: {e}"))?;
        // Also freeze privileged helper slice (Xlorie 60/120Hz VSync + virgl) so screen-off achieves 0 CPU wakeups!
        let hp = self.v2_helpers_dir(inst_id).join("cgroup.freeze");
        if hp.exists() {
            let _ = fs::write(&hp, "1");
        }
        Ok(())
    }

    pub fn thaw(&self, inst_id: u32) -> Result<(), String> {
        let hp = self.v2_helpers_dir(inst_id).join("cgroup.freeze");
        if hp.exists() {
            let _ = fs::write(&hp, "0");
        }
        let p = self.v2_instance_dir(inst_id).join("cgroup.freeze");
        fs::write(&p, "0").map_err(|e| format!("thaw failed: {e}"))
    }

    /// Dynamically apply CPU scheduling weight & big.LITTLE core affinity for Balanced / Performance / Server.
    pub fn apply_power_profile(&self, inst_id: u32, profile: PowerProfile) -> Result<(), String> {
        let (v2_weight, v1_shares, prefer_efficiency) = match profile {
            PowerProfile::Balanced => ("100", "1024", false),
            PowerProfile::Performance => ("200", "2048", false),
            PowerProfile::Server => ("50", "512", true),
        };

        let v2_dir = self.v2_instance_dir(inst_id);
        if self.info.v2_has_cpu && v2_dir.join("cpu.weight").exists() {
            let _ = fs::write(v2_dir.join("cpu.weight"), v2_weight);
        }
        if let Some(ref cpuctl_root) = self.info.v1_cpuctl_root {
            let shares = Path::new(cpuctl_root)
                .join(AEGIS_CG_NAME)
                .join(format!("inst_{inst_id}"))
                .join("cpu.shares");
            if shares.exists() {
                let _ = fs::write(shares, v1_shares);
            }
        }

        // Core affinity: Server mode pins to lowest-frequency efficiency cluster on big.LITTLE SoCs
        // (falls back to all online CPUs on homogeneous CPUs like emulators).
        let target_cpus = if prefer_efficiency {
            detect_efficiency_cpus()
        } else {
            None
        };

        if let Some(ref cpuset_root) = self.info.v1_cpuset_root {
            let parent = Path::new(cpuset_root).join(AEGIS_CG_NAME);
            let child = parent.join(format!("inst_{inst_id}"));
            if child.exists() {
                let (cpus_f, _) = self.cpuset_file_names();
                let cpus_target = if child.join(cpus_f).exists() {
                    child.join(cpus_f)
                } else if child.join("cpus").exists() {
                    child.join("cpus")
                } else {
                    child.join("cpuset.cpus")
                };
                if let Some(ref eff) = target_cpus {
                    let _ = fs::write(&cpus_target, eff);
                } else {
                    let _ = self.copy_v1_cpuset_config(&parent, &child);
                }
            }
        } else if self.info.v2_has_cpuset && v2_dir.join("cpuset.cpus").exists() {
            if let Some(ref eff) = target_cpus {
                let _ = fs::write(v2_dir.join("cpuset.cpus"), eff);
            } else {
                let _ = fs::write(v2_dir.join("cpuset.cpus"), "");
            }
        }
        Ok(())
    }

    /// Graceful SIGTERM -> freeze -> atomic cgroup.kill (with 5.10 fallback) -> wait empty -> rmdir v2 & v1 slices.
    pub fn atomic_kill_and_cleanup(&self, inst_id: u32, graceful_ms: u64) -> Result<(), String> {
        let v2_dir = self.v2_instance_dir(inst_id);
        if v2_dir.exists() {
            // Ensure thawed before graceful SIGTERM
            let _ = self.thaw(inst_id);

            if graceful_ms > 0 {
                for pid in self.list_pids(inst_id) {
                    unsafe {
                        let _ = libc::kill(pid, libc::SIGTERM);
                    }
                }
                let deadline = std::time::Instant::now() + Duration::from_millis(graceful_ms);
                while std::time::Instant::now() < deadline {
                    if self.list_pids(inst_id).is_empty() {
                        break;
                    }
                    thread::sleep(Duration::from_millis(50));
                }
            }

            // Freeze first so no fork-bomb child can escape during teardown
            let _ = self.freeze(inst_id);
            let kill_file = v2_dir.join("cgroup.kill");
            let killed_via_v2 = kill_file.exists() && fs::write(&kill_file, "1").is_ok();
            if !killed_via_v2 {
                for pid in self.list_pids(inst_id) {
                    unsafe {
                        let _ = libc::kill(pid, libc::SIGKILL);
                    }
                }
            }
            let _ = self.thaw(inst_id);

            // Wait for cgroup.events populated 0 (up to 3s)
            for _ in 0..60 {
                if self.list_pids(inst_id).is_empty() {
                    break;
                }
                for pid in self.list_pids(inst_id) {
                    unsafe {
                        let _ = libc::kill(pid, libc::SIGKILL);
                    }
                }
                thread::sleep(Duration::from_millis(50));
            }
            let _ = fs::remove_dir(&v2_dir);
        }

        // Always atomically kill & remove helper cgroup slice (virgl + forked workers + presenter)
        self.kill_and_cleanup_helpers(inst_id);

        // Sync-clean v1 instance slices
        for root_opt in [
            &self.info.v1_memcg_root,
            &self.info.v1_cpuset_root,
            &self.info.v1_cpuctl_root,
        ] {
            if let Some(ref root) = root_opt {
                let d = Path::new(root)
                    .join(AEGIS_CG_NAME)
                    .join(format!("inst_{inst_id}"));
                let _ = fs::remove_dir(&d);
            }
        }
        Ok(())
    }

    /// Clean up all /sys/fs/cgroup/aegis and /dev/*/aegis directories during traceless uninstall.
    pub fn cleanup_all_root_slices(&self) {
        // Move self back to root cgroup.procs so supervisor dir can be rmdir'd cleanly
        let root_procs = PathBuf::from(&self.info.v2_root).join("cgroup.procs");
        let _ = fs::write(&root_procs, std::process::id().to_string());

        let v2_aegis = PathBuf::from(&self.info.v2_root).join(AEGIS_CG_NAME);
        if let Ok(entries) = fs::read_dir(&v2_aegis) {
            for ent in entries.flatten() {
                let p = ent.path();
                if p.file_name().and_then(|n| n.to_str()) != Some("supervisor") {
                    self.kill_and_remove_v2_dir(&p);
                } else {
                    let _ = fs::remove_dir(&p);
                }
            }
        }
        let _ = fs::remove_dir(&v2_aegis);

        for root_opt in [
            &self.info.v1_memcg_root,
            &self.info.v1_cpuset_root,
            &self.info.v1_cpuctl_root,
        ] {
            if let Some(ref root) = root_opt {
                let aegis_dir = Path::new(root).join(AEGIS_CG_NAME);
                if let Ok(entries) = fs::read_dir(&aegis_dir) {
                    for ent in entries.flatten() {
                        let _ = fs::remove_dir(ent.path());
                    }
                }
                let _ = fs::remove_dir(&aegis_dir);
            }
        }
    }
}

fn default_memory_limit_bytes() -> u64 {
    if let Ok(meminfo) = fs::read_to_string("/proc/meminfo") {
        for line in meminfo.lines() {
            if let Some(rest) = line.strip_prefix("MemTotal:") {
                if let Some(kb_str) = rest.split_whitespace().next() {
                    if let Ok(kb) = kb_str.parse::<u64>() {
                        let total = kb.saturating_mul(1024);
                        // Default 65% of physical RAM
                        return (total as f64 * 0.65) as u64;
                    }
                }
            }
        }
    }
    2 * 1024 * 1024 * 1024 // fallback 2 GiB
}

/// Detect the efficiency (lowest-frequency) CPU cluster on heterogeneous Android big.LITTLE / tri-cluster SoCs.
/// Returns `None` on homogeneous CPUs (e.g. AVDs) so all cores remain available.
fn detect_efficiency_cpus() -> Option<String> {
    let mut freqs: Vec<(u32, u64)> = Vec::new();
    for cpu in 0..64u32 {
        // Skip hotplugged-offline CPUs (writing an offline CPU into v1 cpuset returns -EINVAL!)
        let online_p = format!("/sys/devices/system/cpu/cpu{cpu}/online");
        if let Ok(on) = fs::read_to_string(&online_p) {
            if on.trim() == "0" {
                continue;
            }
        }
        let p = format!("/sys/devices/system/cpu/cpu{cpu}/cpufreq/cpuinfo_max_freq");
        if let Ok(s) = fs::read_to_string(&p) {
            if let Ok(khz) = s.trim().parse::<u64>() {
                if khz > 0 {
                    freqs.push((cpu, khz));
                }
            }
        }
    }
    if freqs.len() < 2 {
        return None;
    }
    let min_f = freqs.iter().map(|(_, f)| *f).min()?;
    let max_f = freqs.iter().map(|(_, f)| *f).max()?;
    if min_f == max_f {
        return None; // Homogeneous CPU (all same frequency)
    }
    let eff: Vec<String> = freqs
        .into_iter()
        .filter(|(_, f)| *f == min_f)
        .map(|(c, _)| c.to_string())
        .collect();
    if eff.is_empty() {
        None
    } else {
        Some(eff.join(","))
    }
}
