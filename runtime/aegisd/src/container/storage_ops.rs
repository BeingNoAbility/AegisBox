//! Online/offline sparse ext4 `FITRIM` and offline grow-only `resize2fs` operations
//! extracted from `container/mod.rs`.

use aegis_proto::{ResizeTarget, StorageOpResult, DISK_LINUX_MAX_GB, DISK_OCI_VOLUME_MAX_GB};
use std::io;
use std::os::unix::io::AsFd;

use crate::backup::validate_confined_vault_image_path;
use crate::oci::validate_confined_volume_image_path;
use crate::storage::{
    file_allocated_and_logical_bytes, fstrim_fd_minlen, fstrim_path_minlen,
    offline_trim_ext4_image_minlen, resize_ext4_image_offline,
};
use crate::sys::{lock_or_recover, pipe2_cloexec, read_fd, waitpid_status, write_all_fd};

use super::{mounts, ContainerRuntime};

impl ContainerRuntime {
    pub fn trim_instance(&self, id: u32) -> Result<StorageOpResult, String> {
        self.trim_instance_minlen(id, 0)
    }

    pub fn trim_instance_minlen(&self, id: u32, minlen: u64) -> Result<StorageOpResult, String> {
        let lc_mu = self.lifecycle_mutex(id);
        let _lc_guard = lock_or_recover(&lc_mu);
        self.trim_instance_locked(id, minlen)
    }

    /// Caller MUST hold `self.lifecycle_mutex(id)` so `ov_upper_fd` and `leader_pid` cannot be torn down mid-trim.
    /// Supports both `Running` and `Frozen` instances (enabling self-rescue reclaim after Tier-2 storage-guard freeze).
    pub(super) fn trim_instance_locked(
        &self,
        id: u32,
        minlen: u64,
    ) -> Result<StorageOpResult, String> {
        let (leader_pid, ov_upper_fd, writable_img_path) = {
            let guard = lock_or_recover(&self.instances);
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} not running"))?;
            let path = inst
                .overlay_delta_path
                .clone()
                .unwrap_or_else(|| inst.image_path.clone());
            (inst.leader_pid, inst.ov_upper_fd, path)
        };
        let (alloc_before, _) = file_allocated_and_logical_bytes(&writable_img_path);
        if let Some(fd) = ov_upper_fd {
            fstrim_fd_minlen(fd, minlen)?;
            // SAFETY: `sync` takes no arguments and flushes kernel dirty buffers to backing storage.
            unsafe {
                libc::sync();
            }
            let (alloc_after, logical_after) = file_allocated_and_logical_bytes(&writable_img_path);
            return Ok(StorageOpResult {
                logical_bytes: logical_after,
                allocated_bytes: alloc_after,
                reclaimed_bytes: alloc_before.saturating_sub(alloc_after),
            });
        }
        let (p_rd, p_wr) = pipe2_cloexec().map_err(|_| "pipe2 failed".to_string())?;
        // SAFETY: Short-lived helper fork to enter the container's mount NS for `FITRIM("/")`;
        // the child writes a status string to `p_wr` and terminates immediately via `_exit`.
        let cpid = unsafe { libc::fork() };
        if cpid < 0 {
            return Err("fork trim_instance failed".into());
        }
        if cpid == 0 {
            drop(p_rd);
            let r = (|| -> Result<u64, String> {
                mounts::enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
                let n = fstrim_path_minlen("/", minlen)?;
                // SAFETY: `sync` takes no arguments and flushes trimmed blocks to backing storage.
                unsafe {
                    libc::sync();
                }
                Ok(n)
            })();
            let out = match r {
                Ok(n) => format!("OK:{n}"),
                Err(e) => format!("ERR:{e}"),
            };
            let _ = write_all_fd(p_wr.as_fd(), out.as_bytes());
            drop(p_wr);
            // SAFETY: Post-fork helper child terminates directly via `_exit` without running parent destructors.
            unsafe {
                libc::_exit(0);
            }
        }
        drop(p_wr);
        let mut buf = [0u8; 256];
        let n = loop {
            match read_fd(p_rd.as_fd(), &mut buf) {
                Ok(n) => break n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(_) => break 0,
            }
        };
        drop(p_rd);
        loop {
            match waitpid_status(cpid, 0) {
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                _ => break,
            }
        }
        let s = String::from_utf8_lossy(&buf[..n]);
        if s.starts_with("OK:") {
            let (alloc_after, logical_after) = file_allocated_and_logical_bytes(&writable_img_path);
            Ok(StorageOpResult {
                logical_bytes: logical_after,
                allocated_bytes: alloc_after,
                reclaimed_bytes: alloc_before.saturating_sub(alloc_after),
            })
        } else {
            Err(s.strip_prefix("ERR:").unwrap_or(&s).to_string())
        }
    }

    /// Offline grow-only resize for a stopped instance rootfs (or base.img) or an unmounted OCI Named Volume.
    pub fn resize_image_target(
        &self,
        target: &ResizeTarget,
        new_size_gb: u32,
    ) -> Result<StorageOpResult, String> {
        match target {
            ResizeTarget::InstanceRootfs { id, image_path } => {
                let lc_mu = self.lifecycle_mutex(*id);
                let _lc_guard = lock_or_recover(&lc_mu);
                let canon = validate_confined_vault_image_path(&self.app_data_dir, image_path)?;
                let canon_str = canon.to_string_lossy().into_owned();
                if self.is_running(*id) || self.is_image_in_use(&canon_str) {
                    return Err("cannot resize an image while its instance is running".into());
                }
                resize_ext4_image_offline(&canon_str, new_size_gb, DISK_LINUX_MAX_GB)
            }
            ResizeTarget::OciVolume {
                volume_name,
                volume_image_path,
            } => {
                let canon =
                    validate_confined_volume_image_path(&self.app_data_dir, volume_image_path)?;
                let canon_str = canon.to_string_lossy().into_owned();
                if self.is_volume_in_use(&canon_str) {
                    return Err(format!(
                        "VOLUME_BUSY: cannot resize volume '{volume_name}' while mounted"
                    ));
                }
                resize_ext4_image_offline(&canon_str, new_size_gb, DISK_OCI_VOLUME_MAX_GB)
            }
        }
    }

    /// Full offline `FITRIM(minlen = 0)` for a stopped instance image or an unmounted OCI Named Volume.
    pub fn trim_offline_target(&self, target: &ResizeTarget) -> Result<StorageOpResult, String> {
        match target {
            ResizeTarget::InstanceRootfs { id, image_path } => {
                let lc_mu = self.lifecycle_mutex(*id);
                let _lc_guard = lock_or_recover(&lc_mu);
                let canon = validate_confined_vault_image_path(&self.app_data_dir, image_path)?;
                let canon_str = canon.to_string_lossy().into_owned();
                if self.is_running(*id) || self.is_image_in_use(&canon_str) {
                    return Err("instance is running; use trim_instance for online trim".into());
                }
                offline_trim_ext4_image_minlen(&canon_str, 0)
            }
            ResizeTarget::OciVolume {
                volume_name,
                volume_image_path,
            } => {
                let canon =
                    validate_confined_volume_image_path(&self.app_data_dir, volume_image_path)?;
                let canon_str = canon.to_string_lossy().into_owned();
                if self.is_volume_in_use(&canon_str) {
                    return Err(format!(
                        "VOLUME_BUSY: cannot trim volume '{volume_name}' while mounted"
                    ));
                }
                offline_trim_ext4_image_minlen(&canon_str, 0)
            }
        }
    }
}
