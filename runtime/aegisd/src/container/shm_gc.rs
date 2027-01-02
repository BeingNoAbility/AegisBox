//! Layer 2 zero-idle-wakeup host cgroup SHM GC for `libaegis-sysvshm.so`.
//!
//! Reclaims orphaned `/dev/shm/.aegis_shm_rm_*` files after guest crashes (`SIGKILL` before
//! `shmdt()`). Uses host UID 0 `/sys/fs/cgroup/aegis/inst_<id>/cgroup.procs` + `/proc/<pid>/maps`
//! ground truth (fail-closed on non-`ENOENT`/`ESRCH` errors), `O_DIRECTORY | O_NOFOLLOW`
//! confinement, 2s `st_ctime` grace window, and non-blocking `flock(LOCK_EX | LOCK_NB)` on
//! `.aegis_shm_gc.lock` (always `LOCK_UN` strictly before `close()`). Zero background threads.

use std::collections::{HashMap, HashSet};
use std::ffi::{CStr, CString};
use std::fs;
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, OwnedFd};
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::sys::{fstat, fstatat_nofollow, lock_or_recover, open_cloexec, openat_cloexec, to_cstr};

const SHM_RM_PREFIX: &str = ".aegis_shm_rm_";
const SHM_GC_LOCK_FILE: &CStr = c".aegis_shm_gc.lock";
const SHM_RM_GRACE_SECS: libc::time_t = 2;
const THROTTLE_PRUNE_THRESHOLD: usize = 256;

static LAST_SWEEP_BY_INST: OnceLock<Mutex<HashMap<u32, Instant>>> = OnceLock::new();

struct FlockGuard(OwnedFd);

impl Drop for FlockGuard {
    fn drop(&mut self) {
        // SAFETY: `self.0` stays open until after `Drop::drop`, so `LOCK_UN` precedes `close()`.
        unsafe {
            let _ = libc::flock(self.0.as_raw_fd(), libc::LOCK_UN);
        }
    }
}

struct DirGuard(*mut libc::DIR);

impl Drop for DirGuard {
    fn drop(&mut self) {
        // SAFETY: `self.0` is an exclusively owned non-null `DIR*` returned by `fdopendir`.
        unsafe {
            libc::closedir(self.0);
        }
    }
}

fn current_unix_secs() -> libc::time_t {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs().min(libc::time_t::MAX as u64) as libc::time_t)
        .unwrap_or(0)
}

fn is_eligible_shm_rm(st_mode: libc::mode_t, st_ctime: libc::time_t, now: libc::time_t) -> bool {
    (st_mode & libc::S_IFMT) == libc::S_IFREG
        && now >= st_ctime
        && now.saturating_sub(st_ctime) >= SHM_RM_GRACE_SECS
}

/// Extract every mapped `.aegis_shm_rm_*` basename from `/proc/<pid>/maps` text.
/// Handles in-NS (`/dev/shm/.aegis_shm_rm_*`), foreign Mount NS (`/.aegis_shm_rm_*`),
/// paths containing spaces, and trailing `" (deleted)"`.
pub(super) fn extract_mapped_shm_rm_names(maps_content: &str, out: &mut HashSet<String>) {
    for line in maps_content.lines() {
        let mut rest = line.trim_start();
        let mut ok = true;
        for _ in 0..5 {
            let Some(ws) = rest.find(char::is_whitespace) else {
                ok = false;
                break;
            };
            rest = rest[ws..].trim_start();
        }
        if !ok || rest.is_empty() {
            continue;
        }
        let clean = rest.strip_suffix(" (deleted)").unwrap_or(rest);
        let base = clean.rsplit('/').next().unwrap_or(clean);
        if base.starts_with(SHM_RM_PREFIX) {
            out.insert(base.to_string());
        }
    }
}

fn parse_cgroup_procs(content: &str) -> Option<Vec<i32>> {
    let mut pids = Vec::new();
    for line in content.lines().map(str::trim).filter(|l| !l.is_empty()) {
        let pid = line.parse::<i32>().ok()?;
        if pid > 0 {
            pids.push(pid);
        }
    }
    (!pids.is_empty()).then_some(pids)
}

fn collect_mapped_shm_rm(
    cg_v2_root: &str,
    inst_id: u32,
    leader_pid: i32,
) -> Option<HashSet<String>> {
    let procs_path = PathBuf::from(cg_v2_root)
        .join("aegis")
        .join(format!("inst_{inst_id}"))
        .join("cgroup.procs");
    let pids = parse_cgroup_procs(&fs::read_to_string(procs_path).ok()?)?;
    // Verify leader_pid still belongs to inst_<id>'s cgroup (closes stop+restart+PID-reuse race).
    if !pids.contains(&leader_pid) {
        return None;
    }
    let mut mapped = HashSet::new();
    for pid in pids {
        match fs::read_to_string(format!("/proc/{pid}/maps")) {
            Ok(content) => extract_mapped_shm_rm_names(&content, &mut mapped),
            Err(e) if matches!(e.raw_os_error(), Some(libc::ENOENT) | Some(libc::ESRCH)) => {}
            Err(_) => return None,
        }
    }
    Some(mapped)
}

fn open_container_shm_dir(leader_pid: i32) -> Option<OwnedFd> {
    let root_p = to_cstr(&format!("/proc/{leader_pid}/root"), "leader root").ok()?;
    let flags = libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW;
    // `/proc/<pid>/root` is a magic symlink; each child component strictly sets `O_NOFOLLOW`.
    let root_fd = open_cloexec(&root_p, libc::O_RDONLY | libc::O_DIRECTORY, 0).ok()?;
    let dev_fd = openat_cloexec(root_fd.as_fd(), c"dev", flags, 0).ok()?;
    openat_cloexec(dev_fd.as_fd(), c"shm", flags, 0).ok()
}

fn list_aged_shm_rm_candidates(
    shm_dir: BorrowedFd<'_>,
    now: libc::time_t,
) -> Vec<(CString, String, libc::ino_t)> {
    // SAFETY: `shm_dir` is a valid borrowed directory FD; `F_DUPFD_CLOEXEC` creates a fresh FD.
    let dup_fd = unsafe { libc::fcntl(shm_dir.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0) };
    if dup_fd < 0 {
        return Vec::new();
    }
    // SAFETY: `dup_fd` is exclusively owned; `fdopendir` adopts it on success, else we close it.
    let dir_ptr = unsafe { libc::fdopendir(dup_fd) };
    if dir_ptr.is_null() {
        // SAFETY: `fdopendir` returned NULL without adopting `dup_fd`.
        unsafe { libc::close(dup_fd) };
        return Vec::new();
    }
    let _dir = DirGuard(dir_ptr);
    let mut out = Vec::new();
    loop {
        // SAFETY: `dir_ptr` is a live, exclusively owned `DIR*` stream.
        let ent = unsafe { libc::readdir(dir_ptr) };
        if ent.is_null() {
            break;
        }
        // SAFETY: `ent` is non-null from `readdir` and `d_name` is NUL-terminated.
        let name_c = unsafe { CStr::from_ptr((*ent).d_name.as_ptr()) };
        if let Ok(name) = name_c.to_str() {
            if name.starts_with(SHM_RM_PREFIX) {
                if let Ok(st) = fstatat_nofollow(shm_dir, name_c) {
                    if is_eligible_shm_rm(st.st_mode, st.st_ctime, now) {
                        out.push((name_c.to_owned(), name.to_string(), st.st_ino));
                    }
                }
            }
        }
    }
    out
}

fn try_acquire_gc_lock(shm_dir: BorrowedFd<'_>) -> Result<Option<FlockGuard>, ()> {
    let flags = libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_NONBLOCK;
    let fd = match openat_cloexec(shm_dir, SHM_GC_LOCK_FILE, flags, 0) {
        Ok(fd) => fd,
        Err(e) if e.raw_os_error() == Some(libc::ENOENT) => return Ok(None),
        Err(_) => return Err(()),
    };
    let st = fstat(fd.as_fd()).map_err(|_| ())?;
    if (st.st_mode & libc::S_IFMT) != libc::S_IFREG {
        return Err(());
    }
    // SAFETY: `fd` is an exclusively owned regular-file FD; `LOCK_EX | LOCK_NB` never blocks.
    if unsafe { libc::flock(fd.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0 {
        Ok(Some(FlockGuard(fd)))
    } else {
        Err(())
    }
}

/// Sweep orphaned `.aegis_shm_rm_*` files in container `inst_id`'s `/dev/shm` using cgroup v2
/// `/proc/<pid>/maps` ground truth. Returns the number of unlinked orphan files.
pub(super) fn sweep_instance_shm_rm(cg_v2_root: &str, inst_id: u32, leader_pid: i32) -> usize {
    if leader_pid <= 1 {
        return 0;
    }
    let Some(shm_dir) = open_container_shm_dir(leader_pid) else { return 0 };
    let now = current_unix_secs();
    if now <= 0 {
        return 0;
    }
    let candidates = list_aged_shm_rm_candidates(shm_dir.as_fd(), now);
    if candidates.is_empty() {
        return 0;
    }
    let Some(mapped1) = collect_mapped_shm_rm(cg_v2_root, inst_id, leader_pid) else {
        return 0;
    };
    let unmapped: Vec<_> = candidates
        .into_iter()
        .filter(|(_, name, _)| !mapped1.contains(name))
        .collect();
    if unmapped.is_empty() {
        return 0;
    }
    let Ok(_lock) = try_acquire_gc_lock(shm_dir.as_fd()) else { return 0 };
    let Some(mapped2) = collect_mapped_shm_rm(cg_v2_root, inst_id, leader_pid) else {
        return 0;
    };
    let recheck_now = current_unix_secs();
    let mut swept = 0usize;
    for (name_c, name, orig_ino) in &unmapped {
        if mapped2.contains(name) {
            continue;
        }
        let Ok(st) = fstatat_nofollow(shm_dir.as_fd(), name_c) else { continue };
        if st.st_ino != *orig_ino || !is_eligible_shm_rm(st.st_mode, st.st_ctime, recheck_now) {
            continue;
        }
        // SAFETY: `shm_dir` is a valid directory FD and `name_c` is a NUL-terminated C string.
        if unsafe { libc::unlinkat(shm_dir.as_raw_fd(), name_c.as_ptr(), 0) } == 0 {
            swept += 1;
        }
    }
    swept
}

/// Throttled wrapper for frequent event hooks (e.g. `exec_command` completion).
pub(super) fn sweep_instance_shm_rm_throttled(
    cg_v2_root: &str,
    inst_id: u32,
    leader_pid: i32,
    min_interval_secs: u64,
) -> usize {
    let min_gap = Duration::from_secs(min_interval_secs);
    let now = Instant::now();
    {
        let mut map = lock_or_recover(LAST_SWEEP_BY_INST.get_or_init(|| Mutex::new(HashMap::new())));
        if map.get(&inst_id).is_some_and(|p| now.saturating_duration_since(*p) < min_gap) {
            return 0;
        }
        if map.len() >= THROTTLE_PRUNE_THRESHOLD {
            let stale = Duration::from_secs(min_interval_secs.max(60));
            map.retain(|_, t| now.saturating_duration_since(*t) < stale);
        }
        map.insert(inst_id, now);
    }
    sweep_instance_shm_rm(cg_v2_root, inst_id, leader_pid)
}

#[cfg(test)]
mod tests {
    use super::{extract_mapped_shm_rm_names, is_eligible_shm_rm, parse_cgroup_procs};
    use std::collections::HashSet;

    #[test]
    fn extract_mapped_shm_rm_names_handles_normal_deleted_foreign_ns_spaces_and_dedup() {
        let maps = "\
7f1000-7f1400 rw-s 00000000 00:1a 101   /dev/shm/.aegis_shm_rm_10000001
7f1400-7f1800 rw-s 00000000 00:1a 102   /dev/shm/.aegis_shm_rm_10000002 (deleted)
7f1800-7f1c00 rw-s 00000000 00:1a 103   /.aegis_shm_rm_10000003
7f1c00-7f2000 rw-s 00000000 00:1a 103   /.aegis_shm_rm_10000003 (deleted)
7f2000-7f2400 rw-s 00000000 00:1a 104   /mnt/dir with spaces/.aegis_shm_rm_10000004 (deleted)
7f2400-7f2800 rw-s 00000000 00:1a 105   /dev/shm/.aegis_shm_10000005
7f2800-7f2c00 rw-s 00000000 00:1a 106   /dev/shm/.aegis_shm_20000006
7f2c00-7f3000 r--p 00000000 00:1a 107   /dev/shm/.aegis_shm_gc.lock
7f3000-7f3400 rw-p 00000000 00:00 0     [heap]
7f3400-7f3800 rw-p 00000000 00:00 0
";
        let mut out = HashSet::new();
        extract_mapped_shm_rm_names(maps, &mut out);
        assert_eq!(out.len(), 4);
        for k in ["10000001", "10000002", "10000003", "10000004"] {
            assert!(out.contains(&format!(".aegis_shm_rm_{k}")));
        }
        assert!(!out.contains(".aegis_shm_10000005"));
        assert!(!out.contains(".aegis_shm_20000006"));
    }

    #[test]
    fn parse_cgroup_procs_and_grace_filter_fail_closed() {
        assert_eq!(parse_cgroup_procs("101\n202\n\n303\n"), Some(vec![101, 202, 303]));
        assert_eq!(parse_cgroup_procs(""), None);
        assert_eq!(parse_cgroup_procs("101\nbad\n"), None);
        let reg = libc::S_IFREG | 0o600;
        assert!(is_eligible_shm_rm(reg, 100, 102));
        assert!(!is_eligible_shm_rm(reg, 100, 101));
        assert!(!is_eligible_shm_rm(reg, 105, 100));
        assert!(!is_eligible_shm_rm(libc::S_IFLNK | 0o777, 100, 200));
        assert!(!is_eligible_shm_rm(libc::S_IFIFO | 0o600, 100, 200));
    }
}
