//! Dual-libc (`glibc` / `musl`) & flat custom GPU driver overlay inspection and vault confinement.
//!
//! Pure safe Rust (zero `unsafe`). Enforces strict confinement of `driver_overlay_dir` inside
//! `<app_data_dir>/files/vault/drivers/<subdir>` and matches each guest container's detected
//! `GuestLibc` to an ELF64-verified Linux Turnip/Mesa driver variant before bind-mounting.

use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};

use crate::driver_elf::{
    classify_driver_so_path, host_expected_elf_machine, is_valid_vulkan_icd_json_for_sos,
    DriverElfClass, GuestLibc,
};

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DriverVariantOverlay {
    pub host_dir: PathBuf,
    pub icd_path: Option<String>,
    pub has_dri_so: bool,
    pub has_valid_linux_vk_so: bool,
    pub synthesized_icd_json: Option<String>,
}

impl DriverVariantOverlay {
    pub fn has_valid_linux_so(&self) -> bool {
        self.icd_path.is_some() || self.has_dri_so
    }

    fn has_valid_vk_icd(&self) -> bool {
        self.has_valid_linux_vk_so && self.icd_path.is_some()
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DriverOverlayInfo {
    pub glibc: Option<DriverVariantOverlay>,
    pub musl: Option<DriverVariantOverlay>,
    pub is_dual_bundle: bool,
}

impl DriverOverlayInfo {
    /// Whether `GpuMode::Auto` may promote an Adreno/KGSL desktop container to Track 1 Turnip.
    /// Dual-libc bundles require BOTH `glibc` and `musl` variants to provide a valid Vulkan ICD
    /// so every distro has a matching binary; flat custom SAF overlays succeed if either matches.
    pub fn has_auto_track1_vk_overlay(&self) -> bool {
        let glibc_ok = self.glibc.as_ref().is_some_and(DriverVariantOverlay::has_valid_vk_icd);
        let musl_ok = self.musl.as_ref().is_some_and(DriverVariantOverlay::has_valid_vk_icd);
        if self.is_dual_bundle {
            glibc_ok && musl_ok
        } else {
            glibc_ok || musl_ok
        }
    }

    /// Select the ELF64-verified driver variant for the container's detected `GuestLibc`.
    /// Fails closed (`None`) for `GuestLibc::Unknown` so a wrong-libc `.so` is never mounted.
    pub fn variant_for(&self, libc: GuestLibc) -> Option<&DriverVariantOverlay> {
        match libc {
            GuestLibc::Glibc => self.glibc.as_ref(),
            GuestLibc::Musl => self.musl.as_ref(),
            GuestLibc::Unknown => None,
        }
    }
}

/// Defense-in-depth confinement: canonicalize `raw_dir` and require that it is a real
/// (non-symlink) proper subdirectory strictly inside `<app_data_dir>/files/vault/drivers`.
pub fn canonicalize_driver_overlay_dir(
    app_data_dir: &str,
    raw_dir: &str,
) -> Result<PathBuf, String> {
    let trimmed = raw_dir.trim().trim_end_matches(['/', '\\']);
    if trimmed.is_empty() {
        return Err("invalid driver_overlay_dir: empty path".into());
    }
    let drivers_root = PathBuf::from(app_data_dir).join("files/vault/drivers");
    let root_lmeta = fs::symlink_metadata(&drivers_root).map_err(|e| {
        format!(
            "vault drivers dir unavailable ({}): {e}",
            drivers_root.display()
        )
    })?;
    if root_lmeta.file_type().is_symlink() || !root_lmeta.file_type().is_dir() {
        return Err(format!(
            "vault drivers root {} must be a non-symlink directory",
            drivers_root.display()
        ));
    }
    let root_canon = fs::canonicalize(&drivers_root).map_err(|e| {
        format!(
            "canonicalize vault drivers dir ({}): {e}",
            drivers_root.display()
        )
    })?;

    let lmeta = fs::symlink_metadata(trimmed)
        .map_err(|e| format!("stat driver_overlay_dir {trimmed}: {e}"))?;
    if lmeta.file_type().is_symlink() || !lmeta.file_type().is_dir() {
        return Err(format!(
            "driver_overlay_dir {trimmed} must be a non-symlink directory"
        ));
    }
    let dir_canon = fs::canonicalize(trimmed)
        .map_err(|e| format!("canonicalize driver_overlay_dir {trimmed}: {e}"))?;
    if !dir_canon.starts_with(&root_canon) || dir_canon == root_canon {
        return Err(format!(
            "driver_overlay_dir {} escapes vault drivers root {}",
            dir_canon.display(),
            root_canon.display()
        ));
    }
    Ok(dir_canon)
}

fn scan_sorted_entries(dir: &Path) -> Vec<(String, PathBuf)> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut items: Vec<(String, PathBuf)> = entries
        .flatten()
        .map(|ent| (ent.file_name().to_string_lossy().into_owned(), ent.path()))
        .collect();
    items.sort_by(|a, b| a.0.cmp(&b.0));
    items
}

fn check_non_symlink_subdir(dir: &Path) -> bool {
    match fs::symlink_metadata(dir) {
        Ok(meta) if meta.file_type().is_symlink() => {
            eprintln!(
                "[aegisd] rejecting symlinked driver variant dir: {}",
                dir.display()
            );
            false
        }
        Ok(meta) => meta.file_type().is_dir(),
        Err(_) => false,
    }
}

fn record_driver_so(
    name: &str,
    valid_vk_sos: &mut Vec<String>,
    valid_vk_set: &mut HashSet<String>,
    has_dri_so: &mut bool,
) {
    let lower = name.to_ascii_lowercase();
    if lower.ends_with("_dri.so") {
        *has_dri_so = true;
    } else if !lower.starts_with("libdrm")
        && (lower.contains("vulkan") || lower.contains("turnip") || lower.contains("freedreno"))
    {
        valid_vk_set.insert(name.to_string());
        valid_vk_sos.push(name.to_string());
    }
}

fn build_variant_overlay(
    host_dir: PathBuf,
    items: &[(String, PathBuf)],
    mut valid_vk_sos: Vec<String>,
    valid_vk_set: &HashSet<String>,
    has_dri_so: bool,
) -> Option<DriverVariantOverlay> {
    if valid_vk_sos.is_empty() {
        return has_dri_so.then_some(DriverVariantOverlay {
            host_dir,
            has_dri_so: true,
            ..Default::default()
        });
    }

    valid_vk_sos.sort_by_key(|n| {
        let l = n.to_ascii_lowercase();
        let rank = if l.contains("vulkan") {
            0u8
        } else if l.contains("turnip") {
            1u8
        } else {
            2u8
        };
        (rank, n.clone())
    });

    for (name, path) in items {
        if name.to_ascii_lowercase().ends_with(".json")
            && is_valid_vulkan_icd_json_for_sos(path, valid_vk_set)
        {
            return Some(DriverVariantOverlay {
                host_dir,
                icd_path: Some(format!("/run/aegis/drivers/{name}")),
                has_dri_so,
                has_valid_linux_vk_so: true,
                synthesized_icd_json: None,
            });
        }
    }

    let synth = serde_json::to_string_pretty(&serde_json::json!({
        "file_format_version": "1.0.0",
        "ICD": {
            "library_path": format!("/run/aegis/drivers/{}", valid_vk_sos[0]),
            "api_version": "1.3.290"
        }
    }))
    .ok()
    .map(|s| format!("{s}\n"));

    Some(DriverVariantOverlay {
        host_dir,
        icd_path: synth
            .as_ref()
            .map(|_| "/run/aegis/drivers_icd.json".to_string()),
        has_dri_so,
        has_valid_linux_vk_so: true,
        synthesized_icd_json: synth,
    })
}

fn inspect_single_abi_dir(
    dir: PathBuf,
    required_class: DriverElfClass,
    expected_machine: u16,
) -> Option<DriverVariantOverlay> {
    let items = scan_sorted_entries(&dir);
    let mut valid_vk_sos = Vec::new();
    let mut valid_vk_set = HashSet::new();
    let mut has_dri_so = false;

    for (name, path) in &items {
        if !name.to_ascii_lowercase().ends_with(".so") {
            continue;
        }
        let cls = classify_driver_so_path(path, expected_machine);
        if cls != required_class {
            eprintln!(
                "[aegisd] ignoring incompatible driver {name} in {}: got {cls:?}, expected {required_class:?}",
                dir.display()
            );
            continue;
        }
        record_driver_so(name, &mut valid_vk_sos, &mut valid_vk_set, &mut has_dri_so);
    }

    build_variant_overlay(dir, &items, valid_vk_sos, &valid_vk_set, has_dri_so)
}

/// Inspect a host driver overlay directory supporting both:
/// - **Dual-libc bundle layout** (`glibc/` and/or `musl/` non-symlink subdirs), strictly enforcing
///   `DriverElfClass::LinuxGlibc` in `glibc/` and `DriverElfClass::LinuxMusl` in `musl/`.
/// - **Flat custom overlay layout** (SAF imports / legacy), bucketing top-level `.so` binaries by
///   ELF64 ABI (`LinuxGlibc` vs `LinuxMusl`) and rejecting Android Bionic / wrong-arch `.so` files.
pub fn inspect_driver_overlay(host_driver_dir: &str) -> DriverOverlayInfo {
    let base = Path::new(host_driver_dir);
    if !base.is_dir() {
        return DriverOverlayInfo::default();
    }

    let expected_machine = host_expected_elf_machine();
    let glibc_dir = base.join("glibc");
    let musl_dir = base.join("musl");
    let has_glibc_dir = check_non_symlink_subdir(&glibc_dir);
    let has_musl_dir = check_non_symlink_subdir(&musl_dir);

    if has_glibc_dir || has_musl_dir {
        return DriverOverlayInfo {
            glibc: if has_glibc_dir {
                inspect_single_abi_dir(glibc_dir, DriverElfClass::LinuxGlibc, expected_machine)
            } else {
                None
            },
            musl: if has_musl_dir {
                inspect_single_abi_dir(musl_dir, DriverElfClass::LinuxMusl, expected_machine)
            } else {
                None
            },
            is_dual_bundle: true,
        };
    }

    let items = scan_sorted_entries(base);
    let mut glibc_vk_sos = Vec::new();
    let mut glibc_vk_set = HashSet::new();
    let mut glibc_has_dri = false;
    let mut musl_vk_sos = Vec::new();
    let mut musl_vk_set = HashSet::new();
    let mut musl_has_dri = false;

    for (name, path) in &items {
        if !name.to_ascii_lowercase().ends_with(".so") {
            continue;
        }
        match classify_driver_so_path(path, expected_machine) {
            DriverElfClass::LinuxGlibc => record_driver_so(
                name,
                &mut glibc_vk_sos,
                &mut glibc_vk_set,
                &mut glibc_has_dri,
            ),
            DriverElfClass::LinuxMusl => record_driver_so(
                name,
                &mut musl_vk_sos,
                &mut musl_vk_set,
                &mut musl_has_dri,
            ),
            other => {
                eprintln!("[aegisd] ignoring incompatible driver {name}: {other:?}");
            }
        }
    }

    DriverOverlayInfo {
        glibc: build_variant_overlay(
            base.to_path_buf(),
            &items,
            glibc_vk_sos,
            &glibc_vk_set,
            glibc_has_dri,
        ),
        musl: build_variant_overlay(
            base.to_path_buf(),
            &items,
            musl_vk_sos,
            &musl_vk_set,
            musl_has_dri,
        ),
        is_dual_bundle: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::driver_elf::{build_minimal_test_elf64_so, host_expected_elf_machine};

    fn musl_dep_for_host() -> &'static str {
        #[cfg(target_arch = "aarch64")]
        {
            "ld-musl-aarch64.so.1"
        }
        #[cfg(target_arch = "x86_64")]
        {
            "ld-musl-x86_64.so.1"
        }
    }

    #[test]
    fn flat_overlay_rejects_bionic_bypasses_host_path_json_and_accepts_valid_icd() {
        let mach = host_expected_elf_machine();
        let dir = std::env::temp_dir().join(format!("aegis_drv_flat_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        // 1. Bionic AdrenoTools .adpkg (meta.json + Bionic .so) MUST be ignored completely!
        fs::write(
            dir.join("meta.json"),
            r#"{"name":"Turnip","libraryName":"vulkan.adreno.so"}"#,
        )
        .unwrap();
        let bionic_so = build_minimal_test_elf64_so(mach, &["liblog.so", "libc.so"]);
        fs::write(dir.join("vulkan.adreno.so"), &bionic_so).unwrap();
        fs::write(dir.join("libvulkan_freedreno.so"), &bionic_so).unwrap();
        let info_bionic = inspect_driver_overlay(&dir.to_string_lossy());
        assert_eq!(info_bionic, DriverOverlayInfo::default());
        assert!(!info_bionic.has_auto_track1_vk_overlay());
        assert!(info_bionic.variant_for(GuestLibc::Glibc).is_none());

        // 2. Valid Linux glibc Turnip .so + community JSON hardcoding /usr/lib/... -> synthesize!
        let linux_so = build_minimal_test_elf64_so(mach, &["libc.so.6"]);
        fs::write(dir.join("libvulkan_freedreno.so"), &linux_so).unwrap();
        fs::write(dir.join("zink_dri.so"), &linux_so).unwrap();
        fs::write(
            dir.join("community_icd.json"),
            r#"{"file_format_version":"1.0.0","ICD":{"library_path":"/usr/lib/aarch64-linux-gnu/libvulkan_freedreno.so"}}"#,
        )
        .unwrap();
        let info_comm = inspect_driver_overlay(&dir.to_string_lossy());
        assert!(!info_comm.is_dual_bundle);
        assert!(info_comm.has_auto_track1_vk_overlay());
        assert!(info_comm.variant_for(GuestLibc::Musl).is_none());
        assert!(info_comm.variant_for(GuestLibc::Unknown).is_none());
        let g = info_comm.variant_for(GuestLibc::Glibc).unwrap();
        assert!(g.has_valid_linux_so());
        assert!(!DriverVariantOverlay::default().has_valid_linux_so());
        assert_eq!(g.host_dir, dir);
        assert_eq!(g.icd_path.as_deref(), Some("/run/aegis/drivers_icd.json"));
        assert!(g.has_dri_so);
        assert!(g.has_valid_linux_vk_so);
        assert!(g
            .synthesized_icd_json
            .as_deref()
            .unwrap()
            .contains("/run/aegis/drivers/libvulkan_freedreno.so"));

        // 3. Explicit valid Khronos ICD JSON pointing to /run/aegis/drivers/<so> or ./<so>
        fs::write(dir.join("libvulkan_turnip.so"), &linux_so).unwrap();
        let icd_json = dir.join("turnip_icd.json");
        for good_path in [
            "/run/aegis/drivers/libvulkan_turnip.so",
            "./libvulkan_turnip.so",
        ] {
            fs::write(
                &icd_json,
                format!(
                    r#"{{"file_format_version":"1.0.0","ICD":{{"library_path":"{good_path}"}}}}"#
                ),
            )
            .unwrap();
            let info_valid = inspect_driver_overlay(&dir.to_string_lossy());
            let gv = info_valid.variant_for(GuestLibc::Glibc).unwrap();
            assert_eq!(
                gv.icd_path.as_deref(),
                Some("/run/aegis/drivers/turnip_icd.json")
            );
            assert!(gv.has_valid_linux_vk_so);
            assert!(gv.synthesized_icd_json.is_none());
        }
        // Traversal or bare library_path must be bypassed in favor of synthesized drivers_icd.json
        for bad_path in [
            "libvulkan_turnip.so",
            "/run/aegis/drivers/../libvulkan_turnip.so",
        ] {
            fs::write(
                &icd_json,
                format!(
                    r#"{{"file_format_version":"1.0.0","ICD":{{"library_path":"{bad_path}"}}}}"#
                ),
            )
            .unwrap();
            let info_bad = inspect_driver_overlay(&dir.to_string_lossy());
            let gv = info_bad.variant_for(GuestLibc::Glibc).unwrap();
            assert_eq!(gv.icd_path.as_deref(), Some("/run/aegis/drivers_icd.json"));
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn dual_libc_bundle_enforces_both_variants_and_strict_abi_isolation() {
        let mach = host_expected_elf_machine();
        let dir = std::env::temp_dir().join(format!("aegis_drv_dual_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(dir.join("glibc")).unwrap();
        fs::create_dir_all(dir.join("musl")).unwrap();

        let glibc_so = build_minimal_test_elf64_so(mach, &["libc.so.6"]);
        let musl_so = build_minimal_test_elf64_so(mach, &[musl_dep_for_host()]);
        let bionic_so = build_minimal_test_elf64_so(mach, &["libc.so", "liblog.so"]);

        // Bundle metadata JSON must be ignored
        fs::write(dir.join("installed.json"), r#"{"version":"26.1.0"}"#).unwrap();

        // Populate glibc/ with valid glibc Turnip + mismatched musl/Bionic decoys sorting earlier
        fs::write(dir.join("glibc/libvulkan_00_wrong_musl.so"), &musl_so).unwrap();
        fs::write(dir.join("glibc/libvulkan_01_bionic.so"), &bionic_so).unwrap();
        fs::write(dir.join("glibc/libvulkan_freedreno.so"), &glibc_so).unwrap();

        // Before musl/ has a valid musl Turnip, Auto Track 1 MUST return false!
        fs::write(dir.join("musl/libvulkan_wrong_glibc.so"), &glibc_so).unwrap();
        let partial = inspect_driver_overlay(&dir.to_string_lossy());
        assert!(partial.is_dual_bundle);
        assert!(!partial.has_auto_track1_vk_overlay());
        assert!(partial.variant_for(GuestLibc::Glibc).is_some());
        assert!(partial.variant_for(GuestLibc::Musl).is_none());
        assert!(partial.variant_for(GuestLibc::Unknown).is_none());

        // Add valid musl Turnip + explicit ICD JSON in musl/
        fs::write(dir.join("musl/libvulkan_freedreno.so"), &musl_so).unwrap();
        fs::write(
            dir.join("musl/freedreno_icd.json"),
            r#"{"file_format_version":"1.0.0","ICD":{"library_path":"/run/aegis/drivers/libvulkan_freedreno.so"}}"#,
        )
        .unwrap();

        let full = inspect_driver_overlay(&dir.to_string_lossy());
        assert!(full.is_dual_bundle);
        assert!(full.has_auto_track1_vk_overlay());
        assert!(full.variant_for(GuestLibc::Unknown).is_none());

        let gv = full.variant_for(GuestLibc::Glibc).unwrap();
        assert_eq!(gv.host_dir, dir.join("glibc"));
        assert!(!gv.has_dri_so);
        assert_eq!(gv.icd_path.as_deref(), Some("/run/aegis/drivers_icd.json"));
        assert!(gv
            .synthesized_icd_json
            .as_deref()
            .unwrap()
            .contains("/run/aegis/drivers/libvulkan_freedreno.so"));

        let mv = full.variant_for(GuestLibc::Musl).unwrap();
        assert_eq!(mv.host_dir, dir.join("musl"));
        assert!(!mv.has_dri_so);
        assert_eq!(
            mv.icd_path.as_deref(),
            Some("/run/aegis/drivers/freedreno_icd.json")
        );
        assert!(mv.synthesized_icd_json.is_none());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn libdrm_freedreno_is_skipped_and_vulkan_priority_is_enforced() {
        let mach = host_expected_elf_machine();
        let dir = std::env::temp_dir().join(format!("aegis_drv_prio_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let glibc_so = build_minimal_test_elf64_so(mach, &["libc.so.6"]);

        // libdrm_freedreno.so alone must NOT be mistaken for a Vulkan ICD
        fs::write(dir.join("libdrm_freedreno.so"), &glibc_so).unwrap();
        let only_drm = inspect_driver_overlay(&dir.to_string_lossy());
        assert!(!only_drm.has_auto_track1_vk_overlay());
        assert!(only_drm.variant_for(GuestLibc::Glibc).is_none());

        // freedreno -> rank 2
        fs::write(dir.join("libfreedreno_icd.so"), &glibc_so).unwrap();
        let r2 = inspect_driver_overlay(&dir.to_string_lossy());
        assert!(r2
            .variant_for(GuestLibc::Glibc)
            .unwrap()
            .synthesized_icd_json
            .as_deref()
            .unwrap()
            .contains("/run/aegis/drivers/libfreedreno_icd.so"));

        // turnip (rank 1) beats freedreno (rank 2) even though 't' > 'f'
        fs::write(dir.join("libturnip_kgsl.so"), &glibc_so).unwrap();
        let r1 = inspect_driver_overlay(&dir.to_string_lossy());
        assert!(r1
            .variant_for(GuestLibc::Glibc)
            .unwrap()
            .synthesized_icd_json
            .as_deref()
            .unwrap()
            .contains("/run/aegis/drivers/libturnip_kgsl.so"));

        // vulkan (rank 0) beats turnip (rank 1) even though 'z' > 't'
        fs::write(dir.join("libz_vulkan.so"), &glibc_so).unwrap();
        let r0 = inspect_driver_overlay(&dir.to_string_lossy());
        assert!(r0
            .variant_for(GuestLibc::Glibc)
            .unwrap()
            .synthesized_icd_json
            .as_deref()
            .unwrap()
            .contains("/run/aegis/drivers/libz_vulkan.so"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn canonicalize_driver_overlay_dir_enforces_vault_drivers_confinement() {
        let base = std::env::temp_dir().join(format!("aegis_drv_vault_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let app_dir = base.join("app");
        let drivers_root = app_dir.join("files/vault/drivers");
        let valid_bundle = drivers_root.join("turnip_v26");
        let sibling_evil = app_dir.join("files/vault/drivers_evil/turnip_v26");
        let outside = base.join("outside_drv");
        fs::create_dir_all(&valid_bundle).unwrap();
        fs::create_dir_all(&sibling_evil).unwrap();
        fs::create_dir_all(&outside).unwrap();
        let reg_file = drivers_root.join("not_a_dir.so");
        fs::write(&reg_file, b"x").unwrap();

        let app_str = app_dir.to_string_lossy();
        // Valid proper subdirectory inside vault/drivers -> accepted
        let ok = canonicalize_driver_overlay_dir(&app_str, &valid_bundle.to_string_lossy());
        assert!(ok.is_ok(), "valid bundle should succeed: {ok:?}");
        assert_eq!(ok.unwrap(), fs::canonicalize(&valid_bundle).unwrap());

        // Trailing slash on valid dir is accepted
        let ok_slash = canonicalize_driver_overlay_dir(
            &app_str,
            &format!("{}/", valid_bundle.to_string_lossy()),
        );
        assert!(ok_slash.is_ok());

        // Vault drivers root itself MUST be rejected
        assert!(canonicalize_driver_overlay_dir(&app_str, &drivers_root.to_string_lossy()).is_err());
        // Outside dir MUST be rejected
        assert!(canonicalize_driver_overlay_dir(&app_str, &outside.to_string_lossy()).is_err());
        // Prefix-collision sibling dir (`drivers_evil`) MUST be rejected
        assert!(
            canonicalize_driver_overlay_dir(&app_str, &sibling_evil.to_string_lossy()).is_err()
        );
        // Dot-dot traversal escaping drivers root MUST be rejected
        assert!(canonicalize_driver_overlay_dir(
            &app_str,
            &format!("{}/../drivers_evil/turnip_v26", drivers_root.to_string_lossy())
        )
        .is_err());
        // Regular file MUST be rejected
        assert!(canonicalize_driver_overlay_dir(&app_str, &reg_file.to_string_lossy()).is_err());
        // Empty path MUST be rejected
        assert!(canonicalize_driver_overlay_dir(&app_str, "   ").is_err());

        #[cfg(unix)]
        {
            let link_out = drivers_root.join("escape_link");
            std::os::unix::fs::symlink(&outside, &link_out).unwrap();
            assert!(
                canonicalize_driver_overlay_dir(&app_str, &link_out.to_string_lossy()).is_err()
            );
            // Trailing-slash lstat symlink bypass MUST also fail
            assert!(canonicalize_driver_overlay_dir(
                &app_str,
                &format!("{}/", link_out.to_string_lossy())
            )
            .is_err());

            // Symlinked glibc/ subdir inside a dual bundle MUST be rejected
            let sym_bundle = drivers_root.join("sym_bundle");
            fs::create_dir_all(sym_bundle.join("musl")).unwrap();
            std::os::unix::fs::symlink(&outside, sym_bundle.join("glibc")).unwrap();
            let info = inspect_driver_overlay(&sym_bundle.to_string_lossy());
            assert!(info.is_dual_bundle);
            assert!(info.variant_for(GuestLibc::Glibc).is_none());
        }

        let _ = fs::remove_dir_all(&base);
    }
}
