//! Container teardown (`stop_instance`, `stop_all`) and RAII `StartRollbackGuard`
//! guaranteeing strict teardown ordering on any startup failure path.

use std::fs;
use std::os::unix::io::RawFd;
use std::path::Path;
use std::sync::atomic::Ordering;

use crate::storage::{offline_trim_ext4_image_minlen, restore_parent_selinux_context};
use crate::sys::{kill, lock_or_recover, waitpid_status};
use crate::unix_util::{
    kill_process_group, reap_pid_blocking, remove_non_symlink_subdir, terminate_pid_bounded,
    WakePipe,
};

use super::{zeroize_start_params, ContainerRuntime};

/// RAII rollback guard for `start_instance_inner`: eliminates all duplicated error-path cleanup blocks
/// and enforces strict teardown order:
/// 1) close raw FDs -> 2) kill virgl PGID -> 3) kill cgroup & Mount NS -> 4) reap direct leader ->
/// 5) release Named Volume flocks -> 6) restore SELinux MCS labels -> 7) unlink host sockets.
pub(super) struct StartRollbackGuard<'a> {
    rt: Option<&'a ContainerRuntime>,
    inst_id: u32,
    inst_gen: u64,
    armed: bool,
    tracked_fds: Vec<RawFd>,
    pub(super) virgl_pid: Option<i32>,
    pub(super) cgroup_created: bool,
    pub(super) kill_before_reap: bool,
    pub(super) reap_pid: Option<i32>,
    pub(super) volumes_armed: bool,
    restore_selinux: Vec<String>,
    unlink_files: Vec<String>,
}

impl<'a> StartRollbackGuard<'a> {
    pub(super) fn new(rt: &'a ContainerRuntime, inst_id: u32, inst_gen: u64) -> Self {
        Self {
            rt: Some(rt),
            inst_id,
            inst_gen,
            armed: true,
            tracked_fds: Vec::new(),
            virgl_pid: None,
            cgroup_created: false,
            kill_before_reap: false,
            reap_pid: None,
            volumes_armed: false,
            restore_selinux: Vec::new(),
            unlink_files: Vec::new(),
        }
    }

    #[cfg(test)]
    pub(super) fn new_detached_for_test(inst_id: u32, inst_gen: u64) -> Self {
        Self {
            rt: None,
            inst_id,
            inst_gen,
            armed: true,
            tracked_fds: Vec::new(),
            virgl_pid: None,
            cgroup_created: false,
            kill_before_reap: false,
            reap_pid: None,
            volumes_armed: false,
            restore_selinux: Vec::new(),
            unlink_files: Vec::new(),
        }
    }

    pub(super) fn track_fd(&mut self, fd: RawFd) {
        if fd >= 0 && !self.tracked_fds.contains(&fd) {
            self.tracked_fds.push(fd);
        }
    }

    #[cfg(test)]
    pub(super) fn track_pair(&mut self, pair: [RawFd; 2]) {
        self.track_fd(pair[0]);
        self.track_fd(pair[1]);
    }

    pub(super) fn track_unlink(&mut self, path: String) {
        self.unlink_files.push(path);
    }

    pub(super) fn track_selinux_restore(&mut self, path: String) {
        self.restore_selinux.push(path);
    }

    pub(super) fn disarm(&mut self) {
        self.armed = false;
        self.tracked_fds.clear();
    }
}

impl<'a> Drop for StartRollbackGuard<'a> {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        for fd in self.tracked_fds.drain(..) {
            if fd >= 0 {
                // SAFETY: Every FD remaining in `tracked_fds` on an armed rollback is exclusively
                // owned by `StartRollbackGuard` and has not been handed off to `RunningInstance`.
                unsafe {
                    libc::close(fd);
                }
            }
        }
        if let Some(vpid) = self.virgl_pid {
            kill_process_group(vpid);
        }
        if self.kill_before_reap {
            if let Some(pid) = self.reap_pid {
                if pid > 1 {
                    let _ = kill(pid, libc::SIGKILL);
                }
            }
        }
        if let Some(rt) = self.rt {
            if self.cgroup_created {
                let _ = rt.cgroups.atomic_kill_and_cleanup(self.inst_id, 0);
            }
        }
        if let Some(pid) = self.reap_pid {
            reap_pid_blocking(pid);
        }
        if let Some(rt) = self.rt {
            if self.volumes_armed {
                rt.release_oci_volumes_for_gen(self.inst_id, self.inst_gen);
            }
        }
        for path in &self.restore_selinux {
            restore_parent_selinux_context(path);
        }
        for path in &self.unlink_files {
            let _ = fs::remove_file(path);
        }
    }
}

impl ContainerRuntime {
    pub fn stop_instance(&self, id: u32, graceful_ms: u64) -> Result<(), String> {
        self.stop_instance_with_trim(id, graceful_ms, false)
    }

    /// Stop an instance cleanly; when `auto_trim == true` (user-initiated `StopInstance` ONLY —
    /// NEVER on `stop_all`, `sys.shutdown.requested`, or forced uninstall watchdog!), runs a fast
    /// `offline_trim_ext4_image_minlen(..., 1 MiB)` on the active writable image (`delta.img` if
    /// OverlayFS checkpoint was active, otherwise `rootfs.img`) after all open-unlinked files exit.
    pub fn stop_instance_with_trim(
        &self,
        id: u32,
        graceful_ms: u64,
        auto_trim: bool,
    ) -> Result<(), String> {
        self.external_input.release_if_instance(id);
        if let Some(flag) = lock_or_recover(&self.pending_restarts).remove(&id) {
            flag.store(true, Ordering::SeqCst);
        }
        if let Some(inst) = lock_or_recover(&self.instances).get(&id) {
            inst.cancel_restart.store(true, Ordering::SeqCst);
            inst.cancel_health.store(true, Ordering::SeqCst);
            inst.virgl_stop.store(true, Ordering::SeqCst);
        }

        let lc_mu = self.lifecycle_mutex(id);
        let _lc_guard = lock_or_recover(&lc_mu);

        if let Some(flag) = lock_or_recover(&self.pending_restarts).remove(&id) {
            flag.store(true, Ordering::SeqCst);
        }
        lock_or_recover(&self.exited_oci_codes).remove(&id);
        let removed = lock_or_recover(&self.instances).remove(&id);
        self.usb.release_for_instance(id, true);
        let mut trim_target: Option<String> = None;
        if let Some(mut inst) = removed {
            inst.cancel_restart.store(true, Ordering::SeqCst);
            inst.cancel_health.store(true, Ordering::SeqCst);
            inst.virgl_stop.store(true, Ordering::SeqCst);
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
                // SAFETY: `RunningInstance` was removed from `self.instances` under `lifecycle_mutex`;
                // `ov_upper_fd` is exclusively owned and no longer reachable by `storage_ops`.
                unsafe {
                    libc::close(ov_fd);
                }
            }
            inst.sudo_stop.store(true, Ordering::SeqCst);
            if let Ok(mut wg) = inst.sudo_wake_wr.lock() {
                WakePipe::signal_and_close(&mut wg);
            }
            inst.oci_ctl_stop.store(true, Ordering::SeqCst);
            if let Ok(mut wg) = inst.oci_ctl_wake_wr.lock() {
                WakePipe::signal_and_close(&mut wg);
            }
            if let Some(ref fd_lock) = inst.anchor_ctrl_fd {
                if let Ok(mut fd) = fd_lock.lock() {
                    if *fd >= 0 {
                        // SAFETY: `RunningInstance` was removed from `self.instances` under
                        // `lifecycle_mutex`, and holding `fd_lock` ensures exclusive close before
                        // invalidating `*fd` to `-1`.
                        unsafe {
                            libc::close(*fd);
                        }
                        *fd = -1;
                    }
                }
            }
            let _ = fs::remove_file(format!("{}/sudo.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/oci-ctl.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/virgl.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/dmabuf.sock", inst.host_socket_dir));
            let _ = fs::remove_file(format!("{}/.X0-lock", inst.host_socket_dir));
            remove_non_symlink_subdir(&inst.host_socket_dir, ".xaux");
            remove_non_symlink_subdir(&inst.host_socket_dir, "X11-unix");

            self.cgroups.atomic_kill_and_cleanup(id, graceful_ms)?;
            if !inst.is_oci && !inst.pid_ns_active {
                let _ = waitpid_status(inst.leader_pid, libc::WNOHANG);
            }
            self.release_oci_volumes_for_gen(id, inst.gen);
            restore_parent_selinux_context(&inst.image_path);
            if let Some(ref delta) = inst.overlay_delta_path {
                restore_parent_selinux_context(delta);
            }
            if auto_trim && !self.shutting_down.load(Ordering::SeqCst) {
                // Only trim the writable layer (delta.img when checkpoint active, else rootfs.img)
                trim_target = Some(
                    inst.overlay_delta_path
                        .clone()
                        .unwrap_or_else(|| inst.image_path.clone()),
                );
            }
        } else {
            self.cgroups.atomic_kill_and_cleanup(id, graceful_ms)?;
        }
        if let Some(ref path) = trim_target {
            if !self.is_image_in_use(path) {
                let _ = offline_trim_ext4_image_minlen(path, 1024 * 1024);
            }
        }
        self.wake_storage_guard();
        Ok(())
    }

    pub fn stop_all(&self, graceful_ms: u64) {
        self.shutting_down.store(true, Ordering::SeqCst);
        self.external_input.release_all_urgent();
        self.usb.release_all(true);
        {
            let mut pr = lock_or_recover(&self.pending_restarts);
            for (_, flag) in pr.drain() {
                flag.store(true, Ordering::SeqCst);
            }
        }
        let ids: Vec<u32> = {
            let guard = lock_or_recover(&self.instances);
            for inst in guard.values() {
                inst.cancel_restart.store(true, Ordering::SeqCst);
                inst.virgl_stop.store(true, Ordering::SeqCst);
            }
            guard.keys().copied().collect()
        };
        for id in ids {
            let _ = self.stop_instance(id, graceful_ms);
        }
        self.stop_all_pods();
    }

    /// Confined non-symlink sweep run on `ShutdownDaemon` after `stop_all()` so unprivileged
    /// App-side `wipeAllVaultData()` succeeds with zero SELinux AVC denials even if a previous
    /// crash left `media_rw_data_file`-labeled disk images or root-owned `01777` `X11-unix/` dirs.
    pub fn prepare_vault_for_app_wipe(&self) {
        if self.app_data_dir.is_empty() {
            return;
        }
        prepare_vault_for_app_wipe_at(Path::new(&self.app_data_dir));
    }
}

fn is_real_dir(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .map(|m| m.is_dir() && !m.file_type().is_symlink())
        .unwrap_or(false)
}

fn is_real_file(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .map(|m| m.is_file() && !m.file_type().is_symlink())
        .unwrap_or(false)
}

pub(crate) fn prepare_vault_for_app_wipe_at(app_data_dir: &Path) {
    if !is_real_dir(app_data_dir) {
        return;
    }
    let files_dir = app_data_dir.join("files");
    let vault_dir = files_dir.join("vault");
    if is_real_dir(&files_dir) && is_real_dir(&vault_dir) {
        let instances_dir = vault_dir.join("instances");
        if is_real_dir(&instances_dir) {
            if let Ok(entries) = fs::read_dir(&instances_dir) {
                for entry in entries.flatten() {
                    let inst_path = entry.path();
                    if !is_real_dir(&inst_path) {
                        continue;
                    }
                    for img_name in ["rootfs.img", "rootfs.img.bak", "delta.img"] {
                        let img = inst_path.join(img_name);
                        if is_real_file(&img) {
                            restore_parent_selinux_context(&img.to_string_lossy());
                        }
                    }
                }
            }
        }
        let volumes_dir = vault_dir.join("volumes");
        if is_real_dir(&volumes_dir) {
            if let Ok(entries) = fs::read_dir(&volumes_dir) {
                for entry in entries.flatten() {
                    let vol = entry.path();
                    let is_img = vol
                        .file_name()
                        .and_then(|n| n.to_str())
                        .map(|n| n.ends_with(".img") || n.ends_with(".img.bak"))
                        .unwrap_or(false);
                    if is_img && is_real_file(&vol) {
                        restore_parent_selinux_context(&vol.to_string_lossy());
                    }
                }
            }
        }
    }

    let cache_dir = app_data_dir.join("cache");
    let run_dir = cache_dir.join("run");
    if is_real_dir(&cache_dir) && is_real_dir(&run_dir) {
        if let Ok(entries) = fs::read_dir(&run_dir) {
            for entry in entries.flatten() {
                let ct_path = entry.path();
                let is_ct = ct_path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .map(|n| n.starts_with("ct_"))
                    .unwrap_or(false);
                if !is_ct || !is_real_dir(&ct_path) {
                    continue;
                }
                let ct_str = ct_path.to_string_lossy();
                for name in [
                    "X11-unix",
                    ".xaux",
                    "sudo.sock",
                    "oci-ctl.sock",
                    "virgl.sock",
                    "dmabuf.sock",
                    ".X0-lock",
                    "oci.log",
                ] {
                    remove_non_symlink_subdir(&ct_str, name);
                }
            }
        }
    }
}

#[cfg(test)]
mod wipe_tests {
    use super::*;

    #[test]
    fn prepare_vault_for_app_wipe_cleans_ct_runtime_without_following_symlinks() {
        let base = std::env::temp_dir().join(format!("aegis_wipe_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let app_dir = base.join("app");
        let victim = base.join("victim");
        let ct1 = app_dir.join("cache/run/ct_1");
        let ct2 = app_dir.join("cache/run/ct_2");
        fs::create_dir_all(ct1.join("X11-unix")).unwrap();
        fs::create_dir_all(&ct2).unwrap();
        fs::create_dir_all(&victim).unwrap();
        fs::write(ct1.join("X11-unix/X0"), b"sock").unwrap();
        fs::write(ct1.join("oci.log"), b"log").unwrap();
        fs::write(victim.join("keep.txt"), b"safe").unwrap();
        std::os::unix::fs::symlink(&victim, ct2.join("X11-unix")).unwrap();

        prepare_vault_for_app_wipe_at(&app_dir);

        assert!(!ct1.join("X11-unix").exists());
        assert!(!ct1.join("oci.log").exists());
        assert!(fs::symlink_metadata(ct2.join("X11-unix")).is_err());
        assert!(victim.join("keep.txt").exists());
        let _ = fs::remove_dir_all(&base);
    }
}
