//! Arch-independent (aarch64 + x86_64) Seccomp-BPF filter builder & 4-branch SECCOMP_RET_USER_NOTIF supervisor.
//! - Lane A: pure static BPF (zero USER_NOTIF overhead; does NOT block sched_setaffinity/prlimit64 pid != 0).
//! - Lane B (L3 Landlock ABI >= 6): pure static BPF + blocks prlimit64/sched_set* pid != 0.
//! - Lane B (L1/L2 GKI 5.15-6.6): static blocklist + 4-branch USER_NOTIF signal & cross-PID firewall.

use std::collections::HashSet;
use std::fs;
use std::os::unix::io::RawFd;
use std::sync::Arc;

use crate::cgroup::HybridCgroupManager;

// BPF instruction constants
const BPF_LD: u16 = 0x00;
const BPF_JMP: u16 = 0x05;
const BPF_RET: u16 = 0x06;
const BPF_ALU: u16 = 0x04;
const BPF_W: u16 = 0x00;
const BPF_ABS: u16 = 0x20;
const BPF_JEQ: u16 = 0x10;
const BPF_K: u16 = 0x00;
const BPF_AND: u16 = 0x50;

const SECCOMP_RET_KILL_PROCESS: u32 = 0x8000_0000;
const SECCOMP_RET_ERRNO: u32 = 0x0005_0000;
const SECCOMP_RET_USER_NOTIF: u32 = 0x7fc0_0000;
const SECCOMP_RET_ALLOW: u32 = 0x7fff_0000;

const SECCOMP_SET_MODE_FILTER: libc::c_ulong = 1;
const SECCOMP_FILTER_FLAG_NEW_LISTENER: libc::c_ulong = 1 << 3;

const SECCOMP_USER_NOTIF_FLAG_CONTINUE: u32 = 1 << 0;

// ioctl numbers for seccomp user_notif (linux/seccomp.h)
// _IOWR('!', 0, struct seccomp_notif)       = 0xc0502100 (sizeof(seccomp_notif) == 80)
// _IOWR('!', 1, struct seccomp_notif_resp)  = 0xc0182101 (sizeof(seccomp_notif_resp) == 24)
// _IOW ('!', 2, __u64)                      = 0x40082102
const SECCOMP_IOCTL_NOTIF_RECV: libc::c_ulong = 0xc050_2100;
const SECCOMP_IOCTL_NOTIF_SEND: libc::c_ulong = 0xc018_2101;
const SECCOMP_IOCTL_NOTIF_ID_VALID: libc::c_ulong = 0x4008_2102;

#[cfg(target_arch = "aarch64")]
const EXPECTED_AUDIT_ARCH: u32 = 0xc000_00b7; // AUDIT_ARCH_AARCH64
#[cfg(target_arch = "x86_64")]
const EXPECTED_AUDIT_ARCH: u32 = 0xc000_003e; // AUDIT_ARCH_X86_64

// Syscalls not always present in older libc crate versions on both arches
const SYS_IO_URING_SETUP: i64 = 425;
const SYS_PIDFD_SEND_SIGNAL: i64 = 424;
const SYS_PIDFD_OPEN: i64 = 434;
const SYS_PROCESS_MADVISE: i64 = 440;
const SYS_PROCESS_MRELEASE: i64 = 448;

#[repr(C)]
#[derive(Clone, Copy)]
struct SockFilter {
    code: u16,
    jt: u8,
    jf: u8,
    k: u32,
}

#[repr(C)]
struct SockFprog {
    len: u16,
    filter: *const SockFilter,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct SeccompData {
    nr: i32,
    arch: u32,
    instruction_pointer: u64,
    args: [u64; 6],
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct SeccompNotif {
    id: u64,
    pid: u32,
    flags: u32,
    data: SeccompData,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct SeccompNotifResp {
    id: u64,
    val: i64,
    error: i32,
    flags: u32,
}

fn stmt(code: u16, k: u32) -> SockFilter {
    SockFilter {
        code,
        jt: 0,
        jf: 0,
        k,
    }
}

fn jump(code: u16, k: u32, jt: u8, jf: u8) -> SockFilter {
    SockFilter { code, jt, jf, k }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SeccompProfile {
    LaneA,
    LaneBL3Static,
    LaneBUserNotif,
}

fn static_blocked_syscalls() -> Vec<u32> {
    let mut list: Vec<i64> = vec![
        libc::SYS_reboot,
        libc::SYS_kexec_load,
        libc::SYS_init_module,
        libc::SYS_finit_module,
        libc::SYS_delete_module,
        libc::SYS_mount,
        libc::SYS_umount2,
        libc::SYS_pivot_root,
        libc::SYS_setns,
        libc::SYS_swapon,
        libc::SYS_swapoff,
        libc::SYS_bpf,
        SYS_IO_URING_SETUP,
        SYS_PROCESS_MRELEASE,
        SYS_PROCESS_MADVISE,
        libc::SYS_kcmp,
        libc::SYS_move_pages,
        libc::SYS_userfaultfd,
        libc::SYS_clock_settime,
        libc::SYS_settimeofday,
        libc::SYS_syslog,
        libc::SYS_acct,
    ];
    #[cfg(target_arch = "x86_64")]
    {
        list.push(libc::SYS_kexec_file_load);
    }
    #[cfg(target_arch = "aarch64")]
    {
        list.push(294); // SYS_kexec_file_load on aarch64
    }
    list.into_iter().map(|n| n as u32).collect()
}

fn user_notif_signal_syscalls() -> Vec<u32> {
    vec![
        libc::SYS_kill as u32,
        libc::SYS_tkill as u32,
        libc::SYS_tgkill as u32,
        SYS_PIDFD_OPEN as u32,
        SYS_PIDFD_SEND_SIGNAL as u32,
        libc::SYS_rt_sigqueueinfo as u32,
        libc::SYS_rt_tgsigqueueinfo as u32,
        libc::SYS_ptrace as u32,
        libc::SYS_process_vm_readv as u32,
        libc::SYS_process_vm_writev as u32,
    ]
}

fn cross_pid_resource_syscalls() -> Vec<u32> {
    vec![
        libc::SYS_prlimit64 as u32,
        libc::SYS_sched_setscheduler as u32,
        libc::SYS_sched_setparam as u32,
        libc::SYS_sched_setaffinity as u32,
        libc::SYS_ioprio_set as u32,
    ]
}

/// Build classic BPF program for the chosen lane & tier.
fn build_filter(profile: SeccompProfile) -> Vec<SockFilter> {
    let mut f = Vec::with_capacity(128);
    let eperm = SECCOMP_RET_ERRNO | (libc::EPERM as u32 & 0xffff);

    // Offset of seccomp_data.arch == 4, seccomp_data.nr == 0
    // 1. Verify architecture
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 4));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, EXPECTED_AUDIT_ARCH, 1, 0));
    f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS));

    // 2. Load syscall nr
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));

    // 3. Static blocklist -> -EPERM
    for nr in static_blocked_syscalls() {
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1));
        f.push(stmt(BPF_RET | BPF_K, eperm));
    }

    // 4. Block mknodat (and mknod on x86_64) when creating S_IFBLK (0o060000) or S_IFCHR (0o020000)
    // mknodat(dirfd, pathname, mode=arg2, dev) -> arg2 low32 offset = 16 + 2*8 = 32
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::SYS_mknodat as u32, 0, 6));
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 32));
    f.push(stmt(BPF_ALU | BPF_AND | BPF_K, libc::S_IFMT as u32));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::S_IFBLK as u32, 1, 0));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::S_IFCHR as u32, 0, 1));
    f.push(stmt(BPF_RET | BPF_K, eperm));
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0)); // reload nr

    #[cfg(target_arch = "x86_64")]
    {
        // mknod(pathname, mode=arg1, dev) -> arg1 low32 offset = 16 + 1*8 = 24
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::SYS_mknod as u32, 0, 6));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 24));
        f.push(stmt(BPF_ALU | BPF_AND | BPF_K, libc::S_IFMT as u32));
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::S_IFBLK as u32, 1, 0));
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::S_IFCHR as u32, 0, 1));
        f.push(stmt(BPF_RET | BPF_K, eperm));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
    }

    // 5. Lane B specific controls
    match profile {
        SeccompProfile::LaneA => {
            // Pure static BPF: NO USER_NOTIF, NO pid!=0 block on sched_setaffinity/prlimit64!
        }
        SeccompProfile::LaneBL3Static => {
            // L3 Landlock v6 handles signals; statically block cross-PID prlimit64/sched_set* when arg0 != 0
            // Note: ioprio_set(which=arg0, who=arg1, ioprio) uses arg1 for PID (offset 24); others use arg0 (offset 16).
            for nr in cross_pid_resource_syscalls() {
                let arg_offset: u32 = if nr == libc::SYS_ioprio_set as u32 { 24 } else { 16 };
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, arg_offset));
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0)); // pid == 0 -> reload & allow
                f.push(stmt(BPF_RET | BPF_K, eperm));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
            }
        }
        SeccompProfile::LaneBUserNotif => {
            // Intercept cross-process signal & inspection calls -> USER_NOTIF
            for nr in user_notif_signal_syscalls() {
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1));
                f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
            }
            // Intercept prlimit64/sched_set*/ioprio_set only when target pid != 0 -> USER_NOTIF
            for nr in cross_pid_resource_syscalls() {
                let arg_offset: u32 = if nr == libc::SYS_ioprio_set as u32 { 24 } else { 16 };
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, arg_offset));
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0)); // pid == 0 -> allow
                f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
            }
        }
    }

    // 6. Default allow
    f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    f
}

/// Install Seccomp filter. When `profile == LaneBUserNotif`, returns `Some(listener_fd)` for the supervisor thread.
pub fn install_seccomp(profile: SeccompProfile) -> Result<Option<RawFd>, String> {
    let filter = build_filter(profile);
    let prog = SockFprog {
        len: filter.len() as u16,
        filter: filter.as_ptr(),
    };
    let flags = if profile == SeccompProfile::LaneBUserNotif {
        SECCOMP_FILTER_FLAG_NEW_LISTENER
    } else {
        0
    };
    let rc = unsafe {
        libc::syscall(
            libc::SYS_seccomp,
            SECCOMP_SET_MODE_FILTER,
            flags,
            &prog as *const SockFprog,
        )
    };
    if rc < 0 {
        return Err(format!(
            "seccomp({profile:?}) install failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    if profile == SeccompProfile::LaneBUserNotif {
        Ok(Some(rc as RawFd))
    } else {
        Ok(None)
    }
}

fn read_pid_tgid(tid: i32) -> Option<i32> {
    let status = fs::read_to_string(format!("/proc/{tid}/status")).ok()?;
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("Tgid:") {
            return rest.trim().parse::<i32>().ok();
        }
    }
    None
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
    unsafe { libc::ioctl(notif_fd, SECCOMP_IOCTL_NOTIF_ID_VALID as _, &mut id_val) == 0 }
}

fn forward_signal_to_pgid(
    cgroup_pids: &HashSet<i32>,
    target_pgid: i32,
    sig: i32,
) -> Result<(), i32> {
    let mut delivered = false;
    for &p in cgroup_pids {
        if read_pid_pgid(p) == Some(target_pgid) {
            unsafe {
                if libc::kill(p, sig) == 0 {
                    delivered = true;
                }
            }
        }
    }
    if delivered {
        Ok(())
    } else {
        Err(libc::ESRCH)
    }
}

/// Runs in a dedicated daemon thread for a Lane B listener FD until the Lane B process tree exits.
pub fn serve_seccomp_notif(
    notif_fd: RawFd,
    inst_id: u32,
    cgroups: Arc<HybridCgroupManager>,
) {
    loop {
        let mut req = SeccompNotif::default();
        let rc = unsafe { libc::ioctl(notif_fd, SECCOMP_IOCTL_NOTIF_RECV as _, &mut req) };
        if rc < 0 {
            let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if err == libc::EINTR || err == libc::ENOENT {
                continue;
            }
            // Listener closed (all traced processes exited)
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
                if pids.contains(&target_pid) && notif_id_valid(notif_fd, req.id) {
                    resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
                } else {
                    resp.error = -libc::ESRCH;
                }
            } else if target_pid == 0 {
                // Forward ONLY to members in caller's PGID that belong to this container cgroup
                if let Some(caller_pgid) = read_pid_pgid(req.pid as i32) {
                    if let Err(e) = forward_signal_to_pgid(&pids, caller_pgid, sig) {
                        resp.error = -e;
                    }
                } else {
                    resp.error = -libc::ESRCH;
                }
            } else if target_pid == -1 {
                // Broadcast ONLY to this container's cgroup.procs (never Android host!)
                let caller = req.pid as i32;
                let mut sent = false;
                for &p in &pids {
                    if p != caller && p > 1 {
                        unsafe {
                            if libc::kill(p, sig) == 0 {
                                sent = true;
                            }
                        }
                    }
                }
                if !sent && sig != 0 {
                    resp.error = -libc::ESRCH;
                }
            } else {
                // target_pid < -1: extract PGID = -target_pid, NEVER CONTINUE raw negative PGID!
                let target_pgid = target_pid.saturating_neg();
                if let Err(e) = forward_signal_to_pgid(&pids, target_pgid, sig) {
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
            let allowed = read_pid_tgid(tid)
                .map(|tgid| pids.contains(&tgid))
                .unwrap_or(false);
            if allowed && notif_id_valid(notif_fd, req.id) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::ESRCH;
            }
        } else if nr == SYS_PIDFD_SEND_SIGNAL {
            let pfd = req.data.args[0];
            let allowed = read_pidfd_target_pid(req.pid, pfd)
                .map(|target| pids.contains(&target))
                .unwrap_or(false);
            if allowed && notif_id_valid(notif_fd, req.id) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::ESRCH;
            }
        } else if nr == libc::SYS_ptrace {
            let pid = req.data.args[1] as i32;
            if pid > 0 && pids.contains(&pid) && notif_id_valid(notif_fd, req.id) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::EPERM;
            }
        } else if nr == libc::SYS_ioprio_set {
            let who = req.data.args[1] as i32;
            if who == 0 || (who > 0 && pids.contains(&who) && notif_id_valid(notif_fd, req.id)) {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::EPERM;
            }
        } else {
            // pidfd_open, rt_sigqueueinfo, process_vm_readv/writev, prlimit64, sched_set*
            let target = req.data.args[0] as i32;
            if target == 0
                || (target > 0 && pids.contains(&target) && notif_id_valid(notif_fd, req.id))
            {
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            } else {
                resp.error = -libc::ESRCH;
            }
        }

        let _ = unsafe { libc::ioctl(notif_fd, SECCOMP_IOCTL_NOTIF_SEND as _, &mut resp) };
    }

    unsafe {
        let _ = libc::close(notif_fd);
    }
}
