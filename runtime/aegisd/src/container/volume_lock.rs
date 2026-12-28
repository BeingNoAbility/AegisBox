//! Single-writer / single-mount Named Volume OS `flock(LOCK_EX | LOCK_NB)` locking
//! with generation-pinned release and RAII rollback guard.

use aegis_proto::OciVolumeMount;
use std::collections::HashSet;
use std::ffi::CString;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::io::{AsRawFd, FromRawFd};
use std::path::PathBuf;

use crate::oci::{
    validate_confined_volume_image_path, validate_volume_name, validate_volume_target_path,
};
use crate::storage::{restore_parent_selinux_context, run_e2fsck};

use super::ContainerRuntime;

pub(super) struct OciVolumeRollbackGuard<'a> {
    pub(super) rt: &'a ContainerRuntime,
    pub(super) inst_id: u32,
    pub(super) inst_gen: u64,
    pub(super) armed: bool,
}

impl<'a> Drop for OciVolumeRollbackGuard<'a> {
    fn drop(&mut self) {
        if self.armed {
            self.rt
                .release_oci_volumes_for_gen(self.inst_id, self.inst_gen);
        }
    }
}

impl ContainerRuntime {
    pub fn is_volume_in_use(&self, volume_image_path: &str) -> bool {
        let target = fs::canonicalize(volume_image_path)
            .unwrap_or_else(|_| PathBuf::from(volume_image_path));
        self.mounted_volumes.lock().unwrap().contains_key(&target)
    }

    /// Validate and atomically acquire single-writer/single-mount OS `flock(LOCK_EX | LOCK_NB)`
    /// locks for all Named Volumes requested by an OCI container.
    pub(super) fn acquire_oci_volumes(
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
    pub(super) fn release_oci_volumes_for_gen(&self, inst_id: u32, inst_gen: u64) {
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
                guard.remove(k);
            }
            keys
        };
        for p in released {
            restore_parent_selinux_context(&p.to_string_lossy());
        }
    }
}
