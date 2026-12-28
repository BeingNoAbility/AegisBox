//! Deterministic per-container OCI UID/GID remapping, `/etc/passwd` & `/etc/group` rewriting,
//! and fail-closed `Config.User` resolution hardened against untrusted `/etc/aegis-oci-idmap.json`.

use aegis_proto::{
    is_allowed_oci_gid, is_allowed_oci_uid, is_valid_oci_uid_block, AID_INET_GID, NOBODY_UID_GID,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::Path;

use crate::storage::{ensure_real_dir, write_file_no_symlink};

/// Deterministic, collision-free per-container UID/GID remapper persisted to `/etc/aegis-oci-idmap.json`.
/// Maps EVERY unsafe UID/GID strictly into `[uid_base..=uid_max]`, while preserving `0` (root)
/// and `65534` (nobody/nogroup).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OciIdRemapper {
    pub uid_base: u32,
    pub uid_max: u32,
    pub uids: HashMap<u32, u32>,
    pub gids: HashMap<u32, u32>,
}

impl OciIdRemapper {
    pub fn new(uid_base: u32, uid_max: u32) -> Result<Self, String> {
        if !is_valid_oci_uid_block(uid_base, uid_max) {
            return Err(format!("invalid OCI UID block {uid_base}..={uid_max}"));
        }
        Ok(Self {
            uid_base,
            uid_max,
            uids: HashMap::new(),
            gids: HashMap::new(),
        })
    }

    fn remap_in_table(table: &mut HashMap<u32, u32>, raw: u32, base: u32, max: u32) -> u32 {
        if raw == 0 || raw == NOBODY_UID_GID {
            return raw;
        }
        if raw >= base && raw <= max {
            return raw;
        }
        if let Some(&mapped) = table.get(&raw) {
            return mapped;
        }
        let span = max - base + 1;
        // 37 is coprime to 100 -> spreads sequential UIDs (1..100) cleanly with linear probing
        let start_off = (raw.wrapping_mul(37)) % span;
        let used: HashSet<u32> = table.values().copied().collect();
        for step in 0..span {
            let cand = base + ((start_off + step) % span);
            if !used.contains(&cand) {
                table.insert(raw, cand);
                return cand;
            }
        }
        let fallback = base + start_off;
        table.insert(raw, fallback);
        fallback
    }

    pub fn remap_uid(&mut self, raw: u32) -> u32 {
        Self::remap_in_table(&mut self.uids, raw, self.uid_base, self.uid_max)
    }

    pub fn remap_gid(&mut self, raw: u32) -> u32 {
        Self::remap_in_table(&mut self.gids, raw, self.uid_base, self.uid_max)
    }

    pub fn lookup_or_deterministic_uid(&self, raw: u32) -> u32 {
        if raw == 0 || raw == NOBODY_UID_GID {
            return raw;
        }
        if raw >= self.uid_base && raw <= self.uid_max {
            return raw;
        }
        if let Some(&mapped) = self.uids.get(&raw) {
            return mapped;
        }
        let span = self.uid_max - self.uid_base + 1;
        self.uid_base + (raw.wrapping_mul(37) % span)
    }

    pub fn lookup_or_deterministic_gid(&self, raw: u32) -> u32 {
        if raw == 0 || raw == NOBODY_UID_GID || raw == AID_INET_GID {
            return raw;
        }
        if raw >= self.uid_base && raw <= self.uid_max {
            return raw;
        }
        if let Some(&mapped) = self.gids.get(&raw) {
            return mapped;
        }
        let span = self.uid_max - self.uid_base + 1;
        self.uid_base + (raw.wrapping_mul(37) % span)
    }
}

/// Rewrite `/etc/passwd` and `/etc/group` inside `root` consistently with `remapper` so service
/// daemons drop privileges strictly into `[uid_base..=uid_max]`.
pub(crate) fn rewrite_passwd_and_group(
    root: &Path,
    remapper: &mut OciIdRemapper,
) -> Result<(), String> {
    let passwd_path = root.join("etc/passwd");
    if fs::symlink_metadata(&passwd_path)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        if let Ok(content) = fs::read_to_string(&passwd_path) {
            let mut out = String::with_capacity(content.len() + 128);
            for line in content.lines() {
                let parts: Vec<&str> = line.split(':').collect();
                if parts.len() >= 7 {
                    if let (Ok(uid), Ok(gid)) = (parts[2].parse::<u32>(), parts[3].parse::<u32>()) {
                        let new_uid = remapper.remap_uid(uid);
                        let new_gid = remapper.remap_gid(gid);
                        out.push_str(&format!(
                            "{}:{}:{}:{}:{}:{}:{}\n",
                            parts[0], parts[1], new_uid, new_gid, parts[4], parts[5], parts[6]
                        ));
                        continue;
                    }
                }
                out.push_str(line);
                out.push('\n');
            }
            let _ = write_file_no_symlink(&passwd_path, out.as_bytes());
        }
    }

    let group_path = root.join("etc/group");
    if fs::symlink_metadata(&group_path)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        if let Ok(content) = fs::read_to_string(&group_path) {
            let mut out = String::with_capacity(content.len() + 128);
            let mut has_aid_inet = false;
            for line in content.lines() {
                let parts: Vec<&str> = line.split(':').collect();
                if parts.len() >= 4 {
                    if let Ok(gid) = parts[2].parse::<u32>() {
                        if gid == AID_INET_GID && parts[0] == "aid_inet" {
                            has_aid_inet = true;
                            out.push_str(line);
                            out.push('\n');
                            continue;
                        }
                        let new_gid = remapper.remap_gid(gid);
                        out.push_str(&format!(
                            "{}:{}:{}:{}\n",
                            parts[0], parts[1], new_gid, parts[3]
                        ));
                        continue;
                    }
                }
                out.push_str(line);
                out.push('\n');
            }
            if !has_aid_inet {
                out.push_str("aid_inet:x:3003:\n");
            }
            let _ = write_file_no_symlink(&group_path, out.as_bytes());
        }
    } else {
        let _ = ensure_real_dir(&root.join("etc"));
        let _ = write_file_no_symlink(&group_path, b"root:x:0:\naid_inet:x:3003:\n");
    }

    // Persist idmap metadata inside rootfs so runtime numeric `Config.User` resolves identically
    if let Ok(json) = serde_json::to_string_pretty(remapper) {
        let _ = write_file_no_symlink(&root.join("etc/aegis-oci-idmap.json"), json.as_bytes());
    }
    Ok(())
}

/// Resolve an OCI `Config.User` string inside `root` into `(uid, gid)` strictly confined to
/// `{0, 65534, [uid_base..=uid_max]}` (and `3003` for GID only). Fail-closed on unknown names
/// and hardened against poisoned container-writable `/etc/aegis-oci-idmap.json`.
pub fn resolve_oci_user_in_dir(
    root: &Path,
    user_spec: &str,
    uid_base: u32,
    uid_max: u32,
) -> Result<(u32, u32), String> {
    if !is_valid_oci_uid_block(uid_base, uid_max) {
        return Err(format!(
            "invalid authoritative OCI UID block {uid_base}..={uid_max}"
        ));
    }
    let trimmed = user_spec.trim();
    if trimmed.is_empty()
        || trimmed == "0"
        || trimmed == "root"
        || trimmed == "0:0"
        || trimmed == "root:root"
    {
        return Ok((0, 0));
    }

    let mut remapper: OciIdRemapper = fs::read_to_string(root.join("etc/aegis-oci-idmap.json"))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_else(|| OciIdRemapper {
            uid_base,
            uid_max,
            uids: HashMap::new(),
            gids: HashMap::new(),
        });
    remapper.uid_base = uid_base;
    remapper.uid_max = uid_max;
    remapper
        .uids
        .retain(|&k, &mut v| k != 0 && v != 0 && is_allowed_oci_uid(v, uid_base, uid_max));
    remapper
        .gids
        .retain(|&k, &mut v| k != 0 && v != 0 && is_allowed_oci_gid(v, uid_base, uid_max));

    let (user_part, group_part) = match trimmed.split_once(':') {
        Some((u, g)) => (u.trim(), Some(g.trim())),
        None => (trimmed, None),
    };

    let (resolved_uid, default_gid) =
        if user_part.is_empty() || user_part == "0" || user_part == "root" {
            (0u32, 0u32)
        } else if let Ok(num_uid) = user_part.parse::<u32>() {
            (
                remapper.lookup_or_deterministic_uid(num_uid),
                remapper.lookup_or_deterministic_gid(num_uid),
            )
        } else {
            let passwd = fs::read_to_string(root.join("etc/passwd")).map_err(|e| {
                format!(
                    "fail-closed: cannot resolve OCI user '{user_part}' (/etc/passwd unreadable: {e})"
                )
            })?;
            let mut found: Option<(u32, u32)> = None;
            for line in passwd.lines() {
                let parts: Vec<&str> = line.split(':').collect();
                if parts.len() >= 4 && parts[0] == user_part {
                    let u = parts[2]
                        .parse::<u32>()
                        .map_err(|_| format!("invalid UID in /etc/passwd for '{user_part}'"))?;
                    let g = parts[3]
                        .parse::<u32>()
                        .map_err(|_| format!("invalid GID in /etc/passwd for '{user_part}'"))?;
                    found = Some((
                        remapper.lookup_or_deterministic_uid(u),
                        remapper.lookup_or_deterministic_gid(g),
                    ));
                    break;
                }
            }
            found.ok_or_else(|| {
                format!(
                    "fail-closed: OCI user '{user_part}' not found in /etc/passwd (refusing fallback to UID 0)"
                )
            })?
        };

    let resolved_gid = match group_part {
        Some(g_str) if !g_str.is_empty() => {
            if g_str == "0" || g_str == "root" {
                0u32
            } else if let Ok(num_gid) = g_str.parse::<u32>() {
                remapper.lookup_or_deterministic_gid(num_gid)
            } else {
                let group = fs::read_to_string(root.join("etc/group")).map_err(|e| {
                    format!(
                        "fail-closed: cannot resolve OCI group '{g_str}' (/etc/group unreadable: {e})"
                    )
                })?;
                let mut found: Option<u32> = None;
                for line in group.lines() {
                    let parts: Vec<&str> = line.split(':').collect();
                    if parts.len() >= 3 && parts[0] == g_str {
                        let g = parts[2]
                            .parse::<u32>()
                            .map_err(|_| format!("invalid GID in /etc/group for '{g_str}'"))?;
                        found = Some(remapper.lookup_or_deterministic_gid(g));
                        break;
                    }
                }
                found.ok_or_else(|| {
                    format!("fail-closed: OCI group '{g_str}' not found in /etc/group")
                })?
            }
        }
        _ => default_gid,
    };

    if !is_allowed_oci_uid(resolved_uid, uid_base, uid_max)
        || !is_allowed_oci_gid(resolved_gid, uid_base, uid_max)
    {
        return Err(format!(
            "fail-closed: resolved OCI identity ({resolved_uid}:{resolved_gid}) violates safe block {uid_base}..={uid_max}"
        ));
    }

    Ok((resolved_uid, resolved_gid))
}

pub fn resolve_oci_user_in_root(
    user_spec: &str,
    uid_base: u32,
    uid_max: u32,
) -> Result<(u32, u32), String> {
    resolve_oci_user_in_dir(Path::new("/"), user_spec, uid_base, uid_max)
}
