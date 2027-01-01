//! Path confinement, PackageManager nativeLibraryDir anchoring, proxy/env sanitization,
//! Pod/Service naming validation, and external Vulkan driver overlay discovery.

use std::collections::HashSet;
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

/// Pure mode/ownership predicate: true iff owned by `root(0)` or `system(1000)`, never world-writable,
/// and group-writable ONLY when group is also `root(0)` or `system(1000)`.
/// Android's PackageManager creates `/data/app`, `/data/app/~~<rand>`, and `/data/app/~~<rand>/<pkg>-<rand>`
/// with `0771`/`0775 system:system`, which unprivileged apps (`uid/gid >= 10000`) cannot write.
pub fn is_trusted_root_or_system_owner_mode(uid: u32, gid: u32, mode: u32) -> bool {
    (uid == 0 || uid == 1000)
        && (mode & 0o002) == 0
        && ((mode & 0o020) == 0 || gid == 0 || gid == 1000)
}

/// Verify a directory (non-symlink) is owned by root (0) or system (1000) and unwritable by unprivileged UIDs/GIDs.
pub fn is_root_or_system_unwritable_dir(dir: &Path) -> bool {
    let Ok(meta) = fs::symlink_metadata(dir) else {
        return false;
    };
    meta.file_type().is_dir()
        && is_trusted_root_or_system_owner_mode(meta.uid(), meta.gid(), meta.mode())
}

/// Verify a regular file (non-symlink) is owned by root (0) or system (1000) and unwritable by unprivileged UIDs/GIDs.
pub fn is_root_or_system_unwritable_reg(file: &Path) -> bool {
    let Ok(meta) = fs::symlink_metadata(file) else {
        return false;
    };
    meta.file_type().is_file()
        && is_trusted_root_or_system_owner_mode(meta.uid(), meta.gid(), meta.mode())
}

/// Verify that a canonicalized directory is either `aegisd`'s own startup `nativeLibraryDir`
/// OR the PackageManager-owned `/data/app/~~<rand>/<pkg>-<rand>/lib/<abi>` directory created
/// by a live APK upgrade (`adb install -r`) while `aegisd` stayed alive, with EVERY intermediate
/// directory verified as root/system-owned and non-group/world-writable.
pub fn is_trusted_pkg_native_lib_dir(
    native_lib_dir: Option<&Path>,
    app_data_dir: &str,
    canon_dir: &Path,
) -> bool {
    if let Some(own_dir) = native_lib_dir {
        if canon_dir == own_dir {
            return is_root_or_system_unwritable_dir(canon_dir);
        }
    }
    let pkg = Path::new(app_data_dir)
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
    // Exact PackageManager hierarchy (Android 13+ baseline):
    // /data/app/~~<rand>/<pkg>-<rand>/lib/<abi> (4 components under /data/app)
    let (pkg_comp, lib_comp, abi_comp) = match comps.as_slice() {
        [rand_dir, pkg_c, lib_c, abi_c] if rand_dir.starts_with("~~") => (*pkg_c, *lib_c, *abi_c),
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
    if !is_root_or_system_unwritable_dir(&cur) {
        return false;
    }
    for comp in comps {
        cur.push(comp);
        if !is_root_or_system_unwritable_dir(&cur) {
            return false;
        }
    }
    true
}

/// Anchor `helper_bin_dir` to `aegisd`'s own (or live-upgraded PackageManager-owned) `nativeLibraryDir`.
/// Fail-Closed if `native_lib_dir` is unavailable, returning the canonical `PathBuf`.
pub fn validate_helper_bin_dir(
    native_lib_dir: Option<&Path>,
    app_data_dir: &str,
    dir: &str,
) -> Result<PathBuf, String> {
    let Some(own_dir) = native_lib_dir else {
        return Err("fail-closed: aegisd startup native_lib_dir is unavailable".into());
    };
    let canon = fs::canonicalize(dir).map_err(|e| format!("invalid helper_bin_dir {dir}: {e}"))?;
    if !is_trusted_pkg_native_lib_dir(Some(own_dir), app_data_dir, &canon) {
        return Err(format!(
            "helper_bin_dir {} must match trusted package nativeLibraryDir (startup: {})",
            canon.display(),
            own_dir.display()
        ));
    }
    Ok(canon)
}

/// Anchor `presenter_bin` strictly to `aegisd`'s own (or live-upgraded PackageManager-owned) `nativeLibraryDir`.
pub fn validate_presenter_bin(
    native_lib_dir: Option<&Path>,
    app_data_dir: &str,
    bin: &str,
) -> Result<PathBuf, String> {
    let Some(own_dir) = native_lib_dir else {
        return Err("fail-closed: aegisd startup native_lib_dir is unavailable".into());
    };
    let canon = fs::canonicalize(bin).map_err(|e| format!("invalid presenter_bin {bin}: {e}"))?;
    let fname = canon.file_name().and_then(|n| n.to_str()).unwrap_or("");
    let parent_ok = canon
        .parent()
        .map(|p| is_trusted_pkg_native_lib_dir(Some(own_dir), app_data_dir, p))
        .unwrap_or(false);
    let file_ok = is_root_or_system_unwritable_reg(&canon);
    if !parent_ok || !file_ok || fname != "libaegis_presenter.so" {
        return Err(format!(
            "presenter_bin {} must reside in trusted package nativeLibraryDir (startup: {})",
            canon.display(),
            own_dir.display()
        ));
    }
    Ok(canon)
}

/// Validate a trusted helper executable (e.g., `libaegis_xlorie.so` / `libaegis_virgl.so`) inside a canonical dir.
pub fn validate_trusted_helper_exe(
    native_lib_dir: Option<&Path>,
    app_data_dir: &str,
    candidate: &Path,
    expected_name: &str,
) -> Result<PathBuf, String> {
    let canon = fs::canonicalize(candidate)
        .map_err(|e| format!("canonicalize {} failed: {e}", candidate.display()))?;
    let fname = canon.file_name().and_then(|n| n.to_str()).unwrap_or("");
    let parent_ok = canon
        .parent()
        .map(|p| is_trusted_pkg_native_lib_dir(native_lib_dir, app_data_dir, p))
        .unwrap_or(false);
    if fname != expected_name || !parent_ok || !is_root_or_system_unwritable_reg(&canon) {
        return Err(format!(
            "untrusted helper executable rejected: {}",
            canon.display()
        ));
    }
    Ok(canon)
}

/// Strictly validate proxy URLs injected into containers: must be `http://` or `socks5h://`
/// pointing strictly to `127.0.0.1:<port>` with zero control characters / whitespace.
pub fn sanitize_proxy_url(raw: Option<String>) -> Result<Option<String>, String> {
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
        if userinfo
            .bytes()
            .any(|b| matches!(b, b'/' | b'?' | b'#' | b'@'))
        {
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

/// Strictly allowlist environment variables passed over `/run/aegis/sudo.sock` on the SERVER side.
/// Explicitly excludes `PATH` (enforces hardcoded Lane B `secure_path`!), `LD_*`, `BASH_ENV`, `ENV`, `IFS`, `PYTHON*`, `AEGIS_*`.
pub fn sanitize_sudo_env(raw_env: &[String]) -> Vec<String> {
    raw_env
        .iter()
        .filter_map(|entry| {
            let (k, v) = entry.split_once('=')?;
            if entry.len() > 4096 || k.contains('\0') || v.contains('\0') {
                return None;
            }
            if k == "LANGUAGE" {
                let ok = !v.is_empty()
                    && v.len() <= 64
                    && v.bytes().all(|b| {
                        b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b':' | b'-')
                    });
                return ok.then(|| entry.clone());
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
                    | "ALL_PROXY"
                    | "http_proxy"
                    | "https_proxy"
                    | "all_proxy"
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

/// Validate Opt-In Pod ID (`^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$`).
pub fn validate_pod_id(id: &str) -> Result<(), String> {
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

/// Validate and lowercase a Pod Compose service hostname (`^[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}$`).
pub fn validate_service_name(name: &str) -> Result<String, String> {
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

/// Validate an IANA `timezone` string (used for `/usr/share/zoneinfo/` path lookup) against
/// `^[A-Za-z0-9_+/:-]{1,64}$`, strictly rejecting `<`, `>`, leading `/`, and `..` path traversal.
pub fn sanitize_timezone_str(raw: Option<&str>) -> Result<Option<String>, String> {
    let Some(s) = raw else {
        return Ok(None);
    };
    if s.is_empty() {
        return Ok(None);
    }
    if s.len() > 64 {
        return Err("invalid timezone: exceeds 64-byte limit".into());
    }
    if s.starts_with('/') || s.contains("..") {
        return Err("invalid timezone: leading '/' or '..' rejected".into());
    }
    let valid_chars = s
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'+' | b'/' | b':' | b'-'));
    if !valid_chars {
        return Err("invalid timezone: contains disallowed characters".into());
    }
    Ok(Some(s.to_string()))
}

fn is_valid_posix_tz_offset(raw: &str, require_sign: bool) -> bool {
    let bytes = raw.as_bytes();
    if bytes.is_empty() {
        return false;
    }
    let mut i = 0usize;
    if matches!(bytes[0], b'+' | b'-') {
        i = 1;
    } else if require_sign {
        return false;
    }
    let rest = &raw[i..];
    let mut parts = rest.split(':');
    let Some(h_str) = parts.next() else {
        return false;
    };
    if !(1..=2).contains(&h_str.len()) || !h_str.bytes().all(|b| b.is_ascii_digit()) {
        return false;
    }
    let Ok(hours) = h_str.parse::<u8>() else {
        return false;
    };
    if hours > 24 {
        return false;
    }
    if let Some(m_str) = parts.next() {
        if m_str.len() != 2 || !m_str.bytes().all(|b| b.is_ascii_digit()) {
            return false;
        }
        if m_str.parse::<u8>().map(|m| m > 59).unwrap_or(true) {
            return false;
        }
        if let Some(s_str) = parts.next() {
            if s_str.len() != 2 || !s_str.bytes().all(|b| b.is_ascii_digit()) {
                return false;
            }
            if s_str.parse::<u8>().map(|s| s > 59).unwrap_or(true) {
                return false;
            }
            if parts.next().is_some() {
                return false;
            }
        }
    }
    true
}

/// Strictly validate a `tz_posix` value (passed ONLY in `envp`, never in file paths).
/// Accepts ONLY:
/// - `"UTC0"`
/// - Legacy `"UTC[+-][0-9]{1,2}(:[0-9]{2}(:[0-9]{2})?)?"`
/// - POSIX.1-2008 `"<[+-][0-9]{2,4}>[+-]?[0-9]{1,2}(:[0-9]{2}(:[0-9]{2})?)?"`
pub fn sanitize_posix_tz_str(raw: Option<&str>) -> Result<Option<String>, String> {
    let Some(s) = raw else {
        return Ok(None);
    };
    if s.is_empty() {
        return Ok(None);
    }
    if s.len() > 32 {
        return Err("invalid tz_posix: exceeds 32-byte limit".into());
    }
    if s == "UTC0" {
        return Ok(Some(s.to_string()));
    }
    if let Some(rest) = s.strip_prefix("UTC") {
        if is_valid_posix_tz_offset(rest, true) {
            return Ok(Some(s.to_string()));
        }
        return Err("invalid tz_posix: malformed UTC offset".into());
    }
    if let Some(after_open) = s.strip_prefix('<') {
        if let Some((abbr, offset)) = after_open.split_once('>') {
            let ab = abbr.as_bytes();
            let abbr_ok = (3..=5).contains(&ab.len())
                && matches!(ab[0], b'+' | b'-')
                && ab[1..].iter().all(|b| b.is_ascii_digit());
            if abbr_ok && is_valid_posix_tz_offset(offset, false) {
                return Ok(Some(s.to_string()));
            }
        }
    }
    Err("invalid tz_posix: disallowed format or characters".into())
}

/// Resolve the effective guest `TZ` value inside `root`: prefer validated IANA `timezone` if
/// `<root>/usr/share/zoneinfo/<timezone>` exists as a regular file, else fall back to `tz_posix`.
pub fn resolve_guest_tz_in_root(
    root: &Path,
    iana_tz: Option<&str>,
    tz_posix: Option<&str>,
) -> Option<String> {
    if let Some(iana) = iana_tz {
        let zi_path = root.join("usr/share/zoneinfo").join(iana);
        if fs::metadata(&zi_path).map(|m| m.is_file()).unwrap_or(false) {
            return Some(iana.to_string());
        }
    }
    tz_posix.map(|s| s.to_string())
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DriverOverlayInfo {
    pub icd_path: Option<String>,
    pub has_dri_so: bool,
    pub has_valid_linux_vk_so: bool,
    pub synthesized_icd_json: Option<String>,
}

impl DriverOverlayInfo {
    pub fn has_valid_linux_so(&self) -> bool {
        self.icd_path.is_some() || self.has_dri_so
    }
}

/// Inspect a host driver overlay directory, validating every `.so` ELF64 ABI (`glibc`/`musl`)
/// and rejecting Android Bionic `.adpkg` files, wrong-arch `.so` files, and non-relocatable JSONs.
pub fn inspect_driver_overlay(host_driver_dir: &str) -> DriverOverlayInfo {
    let Ok(entries) = fs::read_dir(host_driver_dir) else {
        return DriverOverlayInfo::default();
    };
    let mut items: Vec<(String, PathBuf)> = entries
        .flatten()
        .map(|ent| (ent.file_name().to_string_lossy().into_owned(), ent.path()))
        .collect();
    items.sort_by(|a, b| a.0.cmp(&b.0));

    let expected_machine = crate::driver_elf::host_expected_elf_machine();
    let mut valid_vk_sos: Vec<String> = Vec::new();
    let mut valid_vk_set: HashSet<String> = HashSet::new();
    let mut has_dri_so = false;

    for (name, path) in &items {
        let lower = name.to_ascii_lowercase();
        if !lower.ends_with(".so") {
            continue;
        }
        let cls = crate::driver_elf::classify_driver_so_path(path, expected_machine);
        if !cls.is_valid_linux() {
            eprintln!("[aegisd] ignoring incompatible driver {name}: {cls:?}");
            continue;
        }
        if lower.ends_with("_dri.so") {
            has_dri_so = true;
        } else if !lower.starts_with("libdrm")
            && (lower.contains("vulkan") || lower.contains("turnip") || lower.contains("freedreno"))
        {
            valid_vk_set.insert(name.clone());
            valid_vk_sos.push(name.clone());
        }
    }

    if valid_vk_sos.is_empty() {
        return DriverOverlayInfo { has_dri_so, ..Default::default() };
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

    for (name, path) in &items {
        if name.to_ascii_lowercase().ends_with(".json")
            && crate::driver_elf::is_valid_vulkan_icd_json_for_sos(path, &valid_vk_set)
        {
            return DriverOverlayInfo {
                icd_path: Some(format!("/run/aegis/drivers/{name}")),
                has_dri_so,
                has_valid_linux_vk_so: true,
                synthesized_icd_json: None,
            };
        }
    }

    let synth = serde_json::to_string_pretty(&serde_json::json!({
        "file_format_version": "1.0.0",
        "ICD": { "library_path": format!("/run/aegis/drivers/{}", valid_vk_sos[0]), "api_version": "1.3.290" }
    }))
    .ok()
    .map(|s| format!("{s}\n"));
    DriverOverlayInfo {
        icd_path: synth.as_ref().map(|_| "/run/aegis/drivers_icd.json".to_string()),
        has_dri_so,
        has_valid_linux_vk_so: true,
        synthesized_icd_json: synth,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_proxy_url_accepts_loopback_and_rejects_smuggling() {
        assert_eq!(sanitize_proxy_url(None).unwrap(), None);
        assert_eq!(sanitize_proxy_url(Some("   ".into())).unwrap(), None);
        assert_eq!(
            sanitize_proxy_url(Some("http://aegis:tok@127.0.0.1:41234".into())).unwrap(),
            Some("http://aegis:tok@127.0.0.1:41234".into())
        );
        assert_eq!(
            sanitize_proxy_url(Some("socks5h://127.0.0.1:1080/".into())).unwrap(),
            Some("socks5h://127.0.0.1:1080/".into())
        );

        // Must reject non-loopback hosts, port 0, bad schemes, control chars, authority confusion
        for bad in [
            "https://127.0.0.1:8080",
            "http://192.168.1.1:8080",
            "http://localhost:8080",
            "http://127.0.0.1:0",
            "http://127.0.0.1",
            "http://user@evil.com@127.0.0.1:8080",
            "http://user/path@127.0.0.1:8080",
            "http://user?q@127.0.0.1:8080",
            "http://127.0.0.1:8080\r\nX-Inject: 1",
            "http://127.0.0.1:8080 extra",
        ] {
            assert!(
                sanitize_proxy_url(Some(bad.into())).is_err(),
                "proxy_url '{bad}' must be rejected"
            );
        }
    }

    #[test]
    fn sanitize_sudo_env_strictly_allowlists_safe_vars_only() {
        let raw = vec![
            "PATH=/tmp/evil".into(),
            "LD_PRELOAD=/tmp/pwn.so".into(),
            "BASH_ENV=/tmp/hook.sh".into(),
            "AEGIS_SUDO_TOKEN=leak".into(),
            "TERM=xterm-256color".into(),
            "LANG=C.UTF-8".into(),
            "LANGUAGE=zh_CN:zh".into(),
            "LANGUAGE=zh_CN;id".into(),
            "LANGUAGE=".into(),
            format!("LANGUAGE={}", "a".repeat(65)),
            "MUSL_LOCPATH=/tmp/evil".into(),
            "DEBIAN_FRONTEND=noninteractive".into(),
            "HTTP_PROXY=http://127.0.0.1:8080".into(),
            "TZ=UTC\0bad".into(),
        ];
        let clean = sanitize_sudo_env(&raw);
        assert_eq!(
            clean,
            vec![
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                "LANGUAGE=zh_CN:zh",
                "DEBIAN_FRONTEND=noninteractive",
                "HTTP_PROXY=http://127.0.0.1:8080",
            ]
        );
    }

    #[test]
    fn validate_pod_id_and_service_name_reject_traversal_and_illegal_chars() {
        assert!(validate_pod_id("stack_web-1.prod").is_ok());
        assert!(validate_pod_id("").is_err());
        assert!(validate_pod_id(".hidden").is_err());
        assert!(validate_pod_id("../escape").is_err());
        assert!(validate_pod_id("a/b").is_err());
        assert!(validate_pod_id(&"a".repeat(65)).is_err());

        assert_eq!(validate_service_name("  Redis_Cache-1 ").unwrap(), "redis_cache-1");
        assert!(validate_service_name("").is_err());
        assert!(validate_service_name("-bad").is_err());
        assert!(validate_service_name("db.local").is_err());
        assert!(validate_service_name("db/evil").is_err());
        assert!(validate_service_name(&"s".repeat(64)).is_err());
    }

    #[test]
    fn driver_overlay_rejects_bionic_adpkg_bypasses_host_path_json_and_accepts_valid_icd() {
        use crate::driver_elf::{build_minimal_test_elf64_so, host_expected_elf_machine};
        let mach = host_expected_elf_machine();
        let dir = std::env::temp_dir().join(format!("aegis_drv_ut_{}", std::process::id()));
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
        assert!(!info_bionic.has_valid_linux_so());

        // 2. Valid Linux glibc Turnip .so + community JSON hardcoding /usr/lib/... -> bypass JSON & synthesize!
        let linux_so = build_minimal_test_elf64_so(mach, &["libc.so.6"]);
        fs::write(dir.join("libvulkan_freedreno.so"), &linux_so).unwrap();
        fs::write(dir.join("zink_dri.so"), &linux_so).unwrap();
        fs::write(
            dir.join("community_icd.json"),
            r#"{"file_format_version":"1.0.0","ICD":{"library_path":"/usr/lib/aarch64-linux-gnu/libvulkan_freedreno.so"}}"#,
        )
        .unwrap();
        let info_comm = inspect_driver_overlay(&dir.to_string_lossy());
        assert_eq!(
            info_comm.icd_path.as_deref(),
            Some("/run/aegis/drivers_icd.json")
        );
        assert!(info_comm.has_dri_so);
        assert!(info_comm.has_valid_linux_vk_so);
        assert!(info_comm
            .synthesized_icd_json
            .as_deref()
            .unwrap()
            .contains("/run/aegis/drivers/libvulkan_freedreno.so"));

        // 3. Explicit valid Khronos ICD JSON pointing to /run/aegis/drivers/<valid_so> or ./<valid_so> is accepted!
        fs::write(dir.join("libvulkan_turnip.so"), &linux_so).unwrap();
        let icd_json = dir.join("turnip_icd.json");
        for good_path in [
            "/run/aegis/drivers/libvulkan_turnip.so",
            "./libvulkan_turnip.so",
        ] {
            fs::write(
                &icd_json,
                format!(r#"{{"file_format_version":"1.0.0","ICD":{{"library_path":"{good_path}"}}}}"#),
            )
            .unwrap();
            let info_valid = inspect_driver_overlay(&dir.to_string_lossy());
            assert_eq!(info_valid.icd_path.as_deref(), Some("/run/aegis/drivers/turnip_icd.json"));
            assert!(info_valid.has_valid_linux_vk_so);
            assert!(info_valid.synthesized_icd_json.is_none());
        }
        // Traversal or bare library_path must be bypassed in favor of synthesized drivers_icd.json
        for bad_path in ["libvulkan_turnip.so", "/run/aegis/drivers/../libvulkan_turnip.so"] {
            fs::write(
                &icd_json,
                format!(r#"{{"file_format_version":"1.0.0","ICD":{{"library_path":"{bad_path}"}}}}"#),
            )
            .unwrap();
            let info_bad = inspect_driver_overlay(&dir.to_string_lossy());
            assert_eq!(info_bad.icd_path.as_deref(), Some("/run/aegis/drivers_icd.json"));
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn validate_helper_and_presenter_fail_closed_without_native_lib_dir() {
        assert!(validate_helper_bin_dir(None, "/data/user/0/io.github.beingnoability.aegisbox", "/tmp").is_err());
        assert!(validate_presenter_bin(None, "/data/user/0/io.github.beingnoability.aegisbox", "/tmp/libaegis_presenter.so").is_err());
        assert!(validate_helper_bin_dir(None, "/data/user/0/io.github.beingnoability.aegisbox.github.debug", "/tmp").is_err());
    }

    #[test]
    fn trusted_owner_mode_accepts_android_data_app_system_g_w_and_rejects_unprivileged() {
        // Real Android /data/app (0771 system:system), /data/app/~~rand/<pkg>-rand (0775 system:system), lib/arm64 (0755)
        assert!(is_trusted_root_or_system_owner_mode(1000, 1000, 0o771));
        assert!(is_trusted_root_or_system_owner_mode(1000, 1000, 0o775));
        assert!(is_trusted_root_or_system_owner_mode(1000, 1000, 0o755));
        assert!(is_trusted_root_or_system_owner_mode(0, 0, 0o775));
        // Must reject world-writable, unprivileged group-writable, or unprivileged owner
        assert!(!is_trusted_root_or_system_owner_mode(0, 0, 0o777));
        assert!(!is_trusted_root_or_system_owner_mode(1000, 1000, 0o777));
        assert!(!is_trusted_root_or_system_owner_mode(1000, 10459, 0o775));
        assert!(!is_trusted_root_or_system_owner_mode(0, 10459, 0o770));
        assert!(!is_trusted_root_or_system_owner_mode(10459, 10459, 0o755));
        // Non-group-writable with system owner is fine even if gid is non-system
        assert!(is_trusted_root_or_system_owner_mode(1000, 10459, 0o755));
    }

    #[test]
    fn sanitize_timezone_and_zoneinfo_fallback_enforces_strict_bounds() {
        assert_eq!(sanitize_timezone_str(None).unwrap(), None);
        assert_eq!(sanitize_timezone_str(Some("")).unwrap(), None);
        assert_eq!(
            sanitize_timezone_str(Some("Asia/Shanghai")).unwrap(),
            Some("Asia/Shanghai".into())
        );
        assert_eq!(
            sanitize_timezone_str(Some("America/Argentina/Buenos_Aires")).unwrap(),
            Some("America/Argentina/Buenos_Aires".into())
        );
        assert_eq!(
            sanitize_timezone_str(Some("UTC-8")).unwrap(),
            Some("UTC-8".into())
        );
        assert_eq!(
            sanitize_timezone_str(Some("UTC+5:30")).unwrap(),
            Some("UTC+5:30".into())
        );
        for bad in [
            "/etc/passwd",
            "../etc/passwd",
            "Asia/../../etc/shadow",
            "Asia/Shanghai;id",
            "UTC 8",
            "UTC\n8",
            "UTC\0",
            &"A".repeat(65),
        ] {
            assert!(
                sanitize_timezone_str(Some(bad)).is_err(),
                "timezone '{bad}' must be rejected"
            );
        }

        let dir = std::env::temp_dir().join(format!("aegis_tz_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(dir.join("usr/share/zoneinfo/Asia")).unwrap();
        fs::write(dir.join("usr/share/zoneinfo/Asia/Shanghai"), b"TZif2").unwrap();

        // Zoneinfo present -> prefers IANA timezone
        assert_eq!(
            resolve_guest_tz_in_root(&dir, Some("Asia/Shanghai"), Some("UTC-8")),
            Some("Asia/Shanghai".into())
        );
        // Zoneinfo missing (e.g. Alpine without tzdata) -> falls back to tz_posix
        assert_eq!(
            resolve_guest_tz_in_root(&dir, Some("Europe/Berlin"), Some("<+01>-1")),
            Some("<+01>-1".into())
        );
        // Neither available -> None
        assert_eq!(resolve_guest_tz_in_root(&dir, Some("Europe/Berlin"), None), None);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sanitize_posix_tz_str_accepts_posix2008_and_legacy_and_rejects_injection() {
        assert_eq!(sanitize_posix_tz_str(None).unwrap(), None);
        assert_eq!(sanitize_posix_tz_str(Some("")).unwrap(), None);
        for ok in [
            "UTC0",
            "UTC-8",
            "UTC+5",
            "UTC-5:30",
            "UTC+3:30:15",
            "<+08>-8",
            "<-05>5",
            "<-05>+5",
            "<+0530>-5:30",
            "<-0330>3:30",
            "<+0100>-1:00:30",
            "<+14>-14",
        ] {
            assert_eq!(
                sanitize_posix_tz_str(Some(ok)).unwrap(),
                Some(ok.to_string()),
                "tz_posix '{ok}' should be accepted"
            );
        }
        // IANA sanitize_timezone_str MUST still reject '<' and '>'
        assert!(sanitize_timezone_str(Some("<+08>-8")).is_err());

        for bad in [
            "Asia/Shanghai",
            "UTC",
            "UTC8",
            "UTC-25",
            "UTC-8:60",
            "<>-8",
            "<+8>-8",
            "<+08000>-8",
            "<CST>-8",
            "<+08>",
            "<+08>-8;id",
            "<+08>-8\n",
            "<+08>-8 ",
            "<<+08>>-8",
            "<+08>-8/../../etc/passwd",
            "<+08>-8:30:00:00",
            "UTC-8\0",
        ] {
            assert!(
                sanitize_posix_tz_str(Some(bad)).is_err(),
                "tz_posix '{bad}' must be rejected"
            );
        }
    }
}
