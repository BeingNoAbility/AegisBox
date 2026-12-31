//! 4-branch `SECCOMP_RET_USER_NOTIF` supervisor thread for L1/L2 Lane B and OCI Service containers.
//! - Uses `poll(POLLIN)` before `SECCOMP_IOCTL_NOTIF_RECV` so `POLLHUP` exits cleanly with zero FD/thread leaks.
//! - Uses `pidfd_open` + cgroup re-verification + `pidfd_send_signal` for PGID/broadcast kill forwarding.
//! - Zero-TOCTOU `setgroups(size > 0, list)` audit via `/proc/<pid>/mem` without `FLAG_CONTINUE`.

use aegis_proto::is_allowed_oci_gid;
use std::collections::HashSet;
use std::fs;
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::sync::Arc;

use crate::cgroup::HybridCgroupManager;
use crate::sys::open_cloexec;

use super::{
    SeccompNotif, SeccompNotifResp, IOPRIO_WHO_PROCESS, PRIO_PROCESS, SYS_PIDFD_OPEN,
    SYS_PIDFD_SEND_SIGNAL,
};

const SECCOMP_USER_NOTIF_FLAG_CONTINUE: u32 = 1 << 0;

// ioctl numbers for seccomp user_notif (linux/seccomp.h)
const SECCOMP_IOCTL_NOTIF_RECV: libc::c_ulong = 0xc050_2100;
const SECCOMP_IOCTL_NOTIF_SEND: libc::c_ulong = 0xc018_2101;
const SECCOMP_IOCTL_NOTIF_ID_VALID: libc::c_ulong = 0x4008_2102;

fn read_pid_tgid(tid: i32) -> Option<i32> {
    if tid <= 0 {
        return None;
    }
    let status = fs::read_to_string(format!("/proc/{tid}/status")).ok()?;
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("Tgid:") {
            return rest.trim().parse::<i32>().ok();
        }
    }
    None
}

/// Check whether a process PID or thread TID belongs to this container's cgroup v2 slice.
fn target_in_container(cgroup_pids: &HashSet<i32>, target: i32) -> bool {
    if target <= 0 {
        return false;
    }
    if cgroup_pids.contains(&target) {
        return true;
    }
    read_pid_tgid(target)
        .map(|tgid| cgroup_pids.contains(&tgid))
        .unwrap_or(false)
}

fn read_pid_pgid(pid: i32) -> Option<i32> {
    // /proc/<pid>/stat: pid (comm) state ppid pgrp ...
    let stat = fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let rparen = stat.rfind(')')?;
    let fields: Vec<&str> = stat[rparen + 1..].split_whitespace().collect();
    // fields[0]=state, fields[1]=ppid, fields[2]=pgrp
    fields.get(2)?.parse::<i32>().ok()
}

fn read_pidfd_target_pid(owner_pid: u32, fd: u64) -> Option<i32> {
    let info = fs::read_to_string(format!("/proc/{owner_pid}/fdinfo/{fd}")).ok()?;
    for line in info.lines() {
        if let Some(rest) = line.strip_prefix("Pid:") {
            return rest.trim().parse::<i32>().ok();
        }
    }
    None
}

fn notif_id_valid(notif_fd: RawFd, id: u64) -> bool {
    let mut id_val = id;
    // SAFETY: `notif_fd` is owned by the live `serve_seccomp_notif` loop and `id_val` is a valid
    // stack `u64` matching `SECCOMP_IOCTL_NOTIF_ID_VALID`'s `__u64 *` argument.
    unsafe { libc::ioctl(notif_fd, SECCOMP_IOCTL_NOTIF_ID_VALID as _, &mut id_val) == 0 }
}

/// Send signal to a container PID using pidfd_open + cgroup re-verification + pidfd_send_signal
/// to eliminate PID-reuse TOCTOU races against Android host processes.
fn safe_signal_container_pid(
    cgroups: &HybridCgroupManager,
    inst_id: u32,
    pid: i32,
    sig: i32,
    expected_pgid: Option<i32>,
) -> bool {
    // SAFETY: `SYS_pidfd_open` takes scalar `(pid, flags)` arguments only.
    let raw_pfd =
        unsafe { libc::syscall(SYS_PIDFD_OPEN as libc::c_long, pid as libc::c_int, 0u32) } as i32;
    if raw_pfd < 0 {
        return false;
    }
    // SAFETY: `SYS_pidfd_open` succeeded and returned a newly created, exclusively owned pidfd.
    let pfd = unsafe { OwnedFd::from_raw_fd(raw_pfd) };
    let still_in_container = cgroups.list_pids(inst_id).contains(&pid);
    let pgid_ok = expected_pgid
        .map(|want| read_pid_pgid(pid) == Some(want))
        .unwrap_or(true);
    if still_in_container && pgid_ok {
        // SAFETY: `pfd` is an open pidfd owned by this scope, `sig` is a scalar signal number,
        // and NULL `siginfo_t` pointer requests default kernel-generated siginfo.
        unsafe {
            libc::syscall(
                SYS_PIDFD_SEND_SIGNAL as libc::c_long,
                pfd.as_raw_fd(),
                sig as libc::c_int,
                std::ptr::null::<libc::siginfo_t>(),
                0u32,
            ) == 0
        }
    } else {
        false
    }
}

fn forward_signal_to_pgid(
    cgroups: &HybridCgroupManager,
    inst_id: u32,
    cgroup_pids: &HashSet<i32>,
    target_pgid: i32,
    sig: i32,
) -> Result<(), i32> {
    let mut delivered = false;
    for &p in cgroup_pids {
        if read_pid_pgid(p) == Some(target_pgid)
            && safe_signal_container_pid(cgroups, inst_id, p, sig, Some(target_pgid))
        {
            delivered = true;
        }
    }
    if delivered {
        Ok(())
    } else {
        Err(libc::ESRCH)
    }
}

/// Safely read up to `count` 32-bit GIDs from tracee's memory via `/proc/<pid>/mem` (`pread`)
/// after validating `NOTIF_ID_VALID`. Used strictly for audit-checking `setgroups()` without ever
/// issuing `SECCOMP_USER_NOTIF_FLAG_CONTINUE` on a userspace pointer (eliminating TOCTOU!).
fn read_tracee_gids(pid: u32, remote_addr: u64, count: usize) -> Option<Vec<u32>> {
    if count == 0 || count > 64 || remote_addr == 0 {
        return None;
    }
    let byte_len = count.checked_mul(4)?;
    let path = std::ffi::CString::new(format!("/proc/{pid}/mem")).ok()?;
    let mem_fd = open_cloexec(&path, libc::O_RDONLY, 0).ok()?;
    let mut raw = vec![0u8; byte_len];
    // SAFETY: `mem_fd` is an open `/proc/<pid>/mem` FD and `raw` provides `byte_len` writable bytes.
    let n = unsafe {
        libc::pread64(
            mem_fd.as_raw_fd(),
            raw.as_mut_ptr() as *mut libc::c_void,
            byte_len,
            remote_addr as libc::off64_t,
        )
    };
    drop(mem_fd);
    if n != byte_len as isize {
        return None;
    }
    let mut out = Vec::with_capacity(count);
    for chunk in raw.chunks_exact(4) {
        out.push(u32::from_ne_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]));
    }
    Some(out)
}

/// Runs in a dedicated daemon thread for a Lane B (or `LaneBOciService`) listener FD until ALL traced
/// processes exit. Uses `poll(POLLIN)` before `SECCOMP_IOCTL_NOTIF_RECV` so `POLLHUP` terminates cleanly
/// with ZERO FD/thread leaks!
pub fn serve_seccomp_notif(
    notif_fd: RawFd,
    inst_id: u32,
    cgroups: Arc<HybridCgroupManager>,
    oci_uid_range: Option<(u32, u32)>,
) {
    if notif_fd < 0 {
        return;
    }
    // SAFETY: Caller transfers exclusive ownership of the seccomp listener FD returned by
    // `install_seccomp`; wrapping it in `OwnedFd` guarantees deterministic close on loop exit.
    let notif_owned = unsafe { OwnedFd::from_raw_fd(notif_fd) };
    let notif_fd = notif_owned.as_raw_fd();

    loop {
        // Per man 2 seccomp_unotify: SECCOMP_IOCTL_NOTIF_RECV blocks forever after all tracees exit
        // unless we poll() for POLLHUP first!
        let mut pfd = libc::pollfd {
            fd: notif_fd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` points to 1 initialized `libc::pollfd` entry for the owned `notif_fd`.
        let prc = unsafe { libc::poll(&mut pfd, 1, -1) };
        if prc < 0 {
            let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if err == libc::EINTR {
                continue;
            }
            break;
        }
        if (pfd.revents & libc::POLLIN) == 0 {
            if (pfd.revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
                break;
            }
            continue;
        }

        let mut req = SeccompNotif::default();
        // SAFETY: `notif_fd` is owned by `notif_owned` and `req` is a zero-initialized `#[repr(C)]`
        // struct matching Linux's `struct seccomp_notif` layout for `SECCOMP_IOCTL_NOTIF_RECV`.
        let rc = unsafe { libc::ioctl(notif_fd, SECCOMP_IOCTL_NOTIF_RECV as _, &mut req) };
        if rc < 0 {
            let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if err == libc::EINTR || err == libc::ENOENT {
                continue;
            }
            break;
        }

        let pids = cgroups.list_pids(inst_id);
        let nr = req.data.nr as i64;
        let mut resp = SeccompNotifResp {
            id: req.id,
            val: 0,
            error: 0,
            flags: 0,
        };

        if nr == libc::SYS_kill {
            let target_pid = req.data.args[0] as i32;
            let sig = req.data.args[1] as i32;

            if target_pid > 0 {
                if target_in_container(&pids, target_pid) && notif_id_valid(notif_fd, req.id) {
                    resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
                } else {
                    resp.error = -libc::ESRCH;
                }
            } else if target_pid == 0 {
                if let Some(caller_pgid) = read_pid_pgid(req.pid as i32) {
                    if let Err(e) = forward_signal_to_pgid(&cgroups, inst_id, &pids, caller_pgid, sig) {
                        resp.error = -e;
                    }
                } else {
                    resp.error = -libc::ESRCH;
                }
            } else if target_pid == -1 {
                let caller_tgid = read_pid_tgid(req.pid as i32).unwrap_or(req.pid as i32);
                let mut sent = false;
                for &p in &pids {
                    if p != caller_tgid
                        && p > 1
                        && safe_signal_container_pid(&cgroups, inst_id, p, sig, None)
                    {
                        sent = true;
                    }
                }
                if !sent && sig != 0 {
                    resp.error = -libc::ESRCH;
                }
            } else {
                // target_pid < -1: extract PGID = -target_pid, NEVER CONTINUE raw negative PGID!
                let target_pgid = target_pid.saturating_neg();
                if let Err(e) = forward_signal_to_pgid(&cgroups, inst_id, &pids, target_pgid, sig) {
                    resp.error = -e;
                }
            }
        } else if nr == libc::SYS_tgkill || nr == libc::SYS_rt_tgsigqueueinfo {
            let tgid = req.data.args[0] as i32;
            if tgid > 0 && pids.contains(&tgid) && notif_id_valid(notif_fd, req.id) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::ESRCH;
            }
        } else if nr == libc::SYS_tkill {
            let tid = req.data.args[0] as i32;
            if target_in_container(&pids, tid) && notif_id_valid(notif_fd, req.id) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::ESRCH;
            }
        } else if nr == SYS_PIDFD_SEND_SIGNAL {
            let pfd_num = req.data.args[0];
            let allowed = read_pidfd_target_pid(req.pid, pfd_num)
                .map(|target| target_in_container(&pids, target))
                .unwrap_or(false);
            if allowed && notif_id_valid(notif_fd, req.id) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::ESRCH;
            }
        } else if nr == libc::SYS_ptrace {
            let ptrace_req = req.data.args[0];
            let pid = req.data.args[1] as i32;
            let allowed = ptrace_req == 0 || target_in_container(&pids, pid);
            if allowed && notif_id_valid(notif_fd, req.id) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::EPERM;
            }
        } else if nr == libc::SYS_ioprio_set {
            let which = req.data.args[0] as u32;
            let who = req.data.args[1] as i32;
            if which == IOPRIO_WHO_PROCESS
                && (who == 0 || (target_in_container(&pids, who) && notif_id_valid(notif_fd, req.id)))
            {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::EPERM;
            }
        } else if nr == libc::SYS_setgroups {
            // Zero-TOCTOU setgroups(size > 0, list) fence: NEVER issue CONTINUE on userspace pointer!
            let size = req.data.args[0];
            let list_ptr = req.data.args[1];
            let allowed = if let Some((uid_base, uid_max)) = oci_uid_range {
                if size <= 64 && notif_id_valid(notif_fd, req.id) {
                    read_tracee_gids(req.pid, list_ptr, size as usize)
                        .map(|gids| gids.iter().all(|&g| is_allowed_oci_gid(g, uid_base, uid_max)))
                        .unwrap_or(false)
                } else {
                    false
                }
            } else {
                false
            };
            if allowed {
                resp.val = 0;
                resp.error = 0;
                resp.flags = 0;
            } else {
                resp.error = -libc::EPERM;
            }
        } else if nr == libc::SYS_setpriority {
            let which = req.data.args[0] as u32;
            let who = req.data.args[1] as i32;
            if which == PRIO_PROCESS
                && (who == 0 || (target_in_container(&pids, who) && notif_id_valid(notif_fd, req.id)))
            {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::EPERM;
            }
        } else {
            // pidfd_open, rt_sigqueueinfo, process_vm_readv/writev, prlimit64, sched_set*, sched_setattr
            let target = req.data.args[0] as i32;
            if target == 0
                || (target_in_container(&pids, target) && notif_id_valid(notif_fd, req.id))
            {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::ESRCH;
            }
        }

        // SAFETY: `notif_fd` is owned by `notif_owned` and `resp` is an initialized `#[repr(C)]`
        // struct matching Linux's `struct seccomp_notif_resp` layout for `SECCOMP_IOCTL_NOTIF_SEND`.
        let _ = unsafe { libc::ioctl(notif_fd, SECCOMP_IOCTL_NOTIF_SEND as _, &mut resp) };
    }
}
