//! Arch-independent (aarch64 + x86_64) Seccomp-BPF filter builder & 4-branch SECCOMP_RET_USER_NOTIF supervisor.
//! - Lane A: pure static BPF (zero USER_NOTIF overhead; does NOT block sched_setaffinity/prlimit64 pid != 0).
//! - Lane B (L3 Landlock ABI >= 6): pure static BPF + blocks prlimit64/sched_set*/ioprio_set/setpriority cross-PID.
//! - Lane B (L1/L2 GKI 5.15-6.6): static blocklist + poll()-driven 4-branch USER_NOTIF firewall (zero FD/thread leak).

use aegis_proto::{
    is_allowed_oci_gid, is_valid_oci_uid_block, AID_INET_GID, NOBODY_UID_GID,
};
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
const BPF_JGT: u16 = 0x20;
const BPF_JGE: u16 = 0x30;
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
const SECCOMP_IOCTL_NOTIF_RECV: libc::c_ulong = 0xc050_2100;
const SECCOMP_IOCTL_NOTIF_SEND: libc::c_ulong = 0xc018_2101;
const SECCOMP_IOCTL_NOTIF_ID_VALID: libc::c_ulong = 0x4008_2102;

#[cfg(target_arch = "aarch64")]
const EXPECTED_AUDIT_ARCH: u32 = 0xc000_00b7; // AUDIT_ARCH_AARCH64
#[cfg(target_arch = "x86_64")]
const EXPECTED_AUDIT_ARCH: u32 = 0xc000_003e; // AUDIT_ARCH_X86_64

// Syscall numbers verified directly against NDK r28c Linux UAPI headers for aarch64 & x86_64
const SYS_PIDFD_SEND_SIGNAL: i64 = 424;
const SYS_IO_URING_SETUP: i64 = 425;
const SYS_OPEN_TREE: i64 = 428;
const SYS_MOVE_MOUNT: i64 = 429;
const SYS_FSOPEN: i64 = 430;
const SYS_FSCONFIG: i64 = 431;
const SYS_FSMOUNT: i64 = 432;
const SYS_FSPICK: i64 = 433;
const SYS_PIDFD_OPEN: i64 = 434;
const SYS_PROCESS_MADVISE: i64 = 440;
const SYS_MOUNT_SETATTR: i64 = 442;
const SYS_PROCESS_MRELEASE: i64 = 448;

#[cfg(target_arch = "aarch64")]
const SYS_SCHED_SETATTR: i64 = 274;
#[cfg(target_arch = "x86_64")]
const SYS_SCHED_SETATTR: i64 = 314;

#[cfg(target_arch = "aarch64")]
const SYS_PERF_EVENT_OPEN: i64 = 241;
#[cfg(target_arch = "x86_64")]
const SYS_PERF_EVENT_OPEN: i64 = 298;

const IOPRIO_WHO_PROCESS: u32 = 1;
const PRIO_PROCESS: u32 = 0;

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
    /// M4 (v1.1) Hardened OCI Service Lane:
    /// All Lane B protections + strict BPF UID/GID fence covering ALL 8 `set*uid`/`set*gid` syscalls
    /// (checking both low32 & high32 + `-1` sentinel where valid) + zero-TOCTOU `setgroups` fence,
    /// hard-blocking Android UIDs `1..=59999`, `PROCFS_HIDEPID_GID (65533)`, and `>= 90000`!
    LaneBOciService {
        uid_base: u32,
        uid_max: u32,
        use_user_notif: bool,
    },
}

impl SeccompProfile {
    pub fn needs_listener(self) -> bool {
        matches!(
            self,
            SeccompProfile::LaneBUserNotif
                | SeccompProfile::LaneBOciService {
                    use_user_notif: true,
                    ..
                }
        )
    }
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
        // Linux 5.2+ new mount API (equivalent to mount/umount2!)
        SYS_OPEN_TREE,
        SYS_MOVE_MOUNT,
        SYS_FSOPEN,
        SYS_FSCONFIG,
        SYS_FSMOUNT,
        SYS_FSPICK,
        SYS_MOUNT_SETATTR,
        libc::SYS_swapon,
        libc::SYS_swapoff,
        libc::SYS_bpf,
        SYS_PERF_EVENT_OPEN,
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

fn cross_pid_arg0_syscalls() -> Vec<u32> {
    vec![
        libc::SYS_prlimit64 as u32,
        libc::SYS_sched_setscheduler as u32,
        libc::SYS_sched_setparam as u32,
        libc::SYS_sched_setaffinity as u32,
        SYS_SCHED_SETATTR as u32,
    ]
}

/// Emit BPF rule for `(which=arg0, who=arg1)` syscalls (`ioprio_set`, `setpriority`):
/// fast-allow ONLY when `arg0 == expected_which && arg1 == 0` (self process);
/// otherwise return `fallback_action` (`EPERM` on L3 static or `USER_NOTIF` on L1/L2).
fn emit_which_who_rule(
    f: &mut Vec<SockFilter>,
    nr: u32,
    expected_which: u32,
    fallback_action: u32,
) {
    // If nr != syscall -> jump 6 instructions to next rule
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 6));
    // Load arg0 (which, offset 16)
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, expected_which, 0, 2));
    // Load arg1 (who, offset 24)
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 24));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0));
    // Fallback action (EPERM or USER_NOTIF)
    f.push(stmt(BPF_RET | BPF_K, fallback_action));
    // Self-target matched: reload syscall nr and continue
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
}

/// Statically block `process_vm_readv`, `process_vm_writev`, and any `ptrace` call other than
/// `PTRACE_TRACEME (0)` (required on L3 Landlock v6 since `LANDLOCK_SCOPE_SIGNAL` does not cover
/// ptrace or cross-process memory syscalls, and stock Android GKI disables `CONFIG_SECURITY_YAMA`).
fn emit_static_ptrace_and_procvm_block(f: &mut Vec<SockFilter>, eperm: u32) {
    for nr in [
        libc::SYS_process_vm_readv as u32,
        libc::SYS_process_vm_writev as u32,
    ] {
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1));
        f.push(stmt(BPF_RET | BPF_K, eperm));
    }
    // ptrace(request=arg0, ...): allow ONLY request == 0 (PTRACE_TRACEME, low32==0 && high32==0)
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::SYS_ptrace as u32, 0, 6));
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 2));
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 20));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0));
    f.push(stmt(BPF_RET | BPF_K, eperm));
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
}

/// Emit classic BPF check validating a single 64-bit syscall argument `arg_idx` (0..=5) as a safe
/// OCI UID or GID. On rejection, jumps to `deny_patches` (which caller patches to a single `RET EPERM`
/// instruction at the end of the syscall block).
///
/// Allowed low32 values:
/// - `0` (root), with `high32 == 0`
/// - `0xFFFF_FFFF` (`-1` no-change sentinel, ONLY when `allow_neg1 == true`), with `high32 in {0, 0xFFFF_FFFF}`
/// - `NOBODY_UID_GID (65534)`, with `high32 == 0`
/// - `AID_INET_GID (3003)` (ONLY when `allow_aid_inet == true`, i.e. GID syscalls), with `high32 == 0`
/// - `[uid_base..=uid_max]`, with `high32 == 0`
///
/// Strictly rejects `1..=59999` (except GID `3003`), `65533`, `>= 90000`, and any high-bit smuggling!
fn emit_oci_id_arg_check(
    f: &mut Vec<SockFilter>,
    arg_idx: u32,
    uid_base: u32,
    uid_max: u32,
    allow_neg1: bool,
    allow_aid_inet: bool,
    deny_patches: &mut Vec<usize>,
) {
    let low_off = 16 + arg_idx * 8;
    let high_off = low_off + 4;
    let mut ok_patches: Vec<usize> = Vec::new();

    // Load low32 of argument
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, low_off));

    // Handle -1 sentinel (0xFFFF_FFFF) first if permitted on this syscall (setre*/setres*/setfs*)
    if allow_neg1 {
        // If low32 != 0xFFFF_FFFF -> skip 4 instructions (check high32 == 0 || 0xFFFF_FFFF)
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0xFFFF_FFFF, 0, 4));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, high_off));
        // If high32 == 0 -> jump to ok
        ok_patches.push(f.len());
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 0));
        // If high32 == 0xFFFF_FFFF -> jump to ok
        ok_patches.push(f.len());
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0xFFFF_FFFF, 0, 0));
        // Otherwise invalid high32 for -1 sentinel -> deny!
        deny_patches.push(f.len());
        f.push(jump(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 0));
    }

    // For all non-sentinel values, high32 MUST be 0 (block high-32-bit smuggling)
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, high_off));
    // If high32 == 0 -> continue; else -> deny!
    let skip_deny_hi = f.len();
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0));
    deny_patches.push(f.len());
    f.push(jump(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 0));
    let _ = skip_deny_hi;

    // Reload low32 and test allowlist
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, low_off));

    // 0 (root) -> ok
    ok_patches.push(f.len());
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 0));

    // 65534 (nobody/nogroup) -> ok
    ok_patches.push(f.len());
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, NOBODY_UID_GID, 0, 0));

    // 3003 (AID_INET) -> ok for GID syscalls ONLY
    if allow_aid_inet {
        ok_patches.push(f.len());
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, AID_INET_GID, 0, 0));
    }

    // Range check: uid_base <= low32 <= uid_max
    // If low32 < uid_base (i.e. NOT >= uid_base) -> deny!
    f.push(jump(BPF_JMP | BPF_JGE | BPF_K, uid_base, 1, 0));
    deny_patches.push(f.len());
    f.push(jump(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 0));

    // If low32 > uid_max -> deny!
    f.push(jump(BPF_JMP | BPF_JGT | BPF_K, uid_max, 0, 1));
    deny_patches.push(f.len());
    f.push(jump(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 0));

    // Patch all ok_patches to jump right here (after this argument's check)
    let ok_target = f.len();
    for idx in ok_patches {
        let delta = ok_target - idx - 1;
        debug_assert!(delta <= u8::MAX as usize);
        f[idx].jt = delta as u8;
    }
}

/// Emit BPF rule for a single `set*uid` / `set*gid` syscall checking `num_args` ID arguments.
fn emit_oci_id_syscall_rule(
    f: &mut Vec<SockFilter>,
    nr: u32,
    num_args: u32,
    uid_base: u32,
    uid_max: u32,
    allow_neg1: bool,
    allow_aid_inet: bool,
    eperm: u32,
) {
    let skip_syscall_idx = f.len();
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 0));

    let mut deny_patches: Vec<usize> = Vec::new();
    for arg_idx in 0..num_args {
        emit_oci_id_arg_check(
            f,
            arg_idx,
            uid_base,
            uid_max,
            allow_neg1,
            allow_aid_inet,
            &mut deny_patches,
        );
    }

    // All arguments passed -> allow immediately!
    f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));

    // Shared deny target for this syscall
    let deny_idx = f.len();
    f.push(stmt(BPF_RET | BPF_K, eperm));
    for idx in deny_patches {
        let delta = deny_idx - idx - 1;
        debug_assert!(delta <= u8::MAX as usize);
        f[idx].jt = delta as u8;
    }

    // Patch initial syscall-not-matched jump to land right after the deny instruction
    let next_rule_idx = f.len();
    let skip_delta = next_rule_idx - skip_syscall_idx - 1;
    debug_assert!(skip_delta <= u8::MAX as usize);
    f[skip_syscall_idx].jf = skip_delta as u8;
}

/// Emit the complete `LaneBOciService` UID/GID + `setgroups` fence:
/// - Covers ALL 8 `setuid`/`setreuid`/`setresuid`/`setfsuid`/`setgid`/`setregid`/`setresgid`/`setfsgid` syscalls.
/// - Covers `setgroups(size, list)`:
///   - `size == 0` -> fast-allow (dropping all supplementary groups is always safe).
///   - `size > 0` on L1/L2 (`use_user_notif == true`) -> `SECCOMP_RET_USER_NOTIF` (inspects `list`, returns `-EPERM`
///     on any forbidden GID, or safe emulated `0` no-op on safe GIDs — ZERO userspace-pointer TOCTOU!).
///   - `size > 0` on L3 (`use_user_notif == false`) -> `SECCOMP_RET_ERRNO | 0` (safe kernel no-op preserving `[3003]`,
///     ZERO TOCTOU and ZERO `USER_NOTIF` overhead!).
fn emit_oci_uid_gid_fence(
    f: &mut Vec<SockFilter>,
    uid_base: u32,
    uid_max: u32,
    use_user_notif: bool,
    eperm: u32,
) {
    // 4 UID syscalls (NEVER allow AID_INET 3003 as a UID!)
    emit_oci_id_syscall_rule(f, libc::SYS_setuid as u32, 1, uid_base, uid_max, false, false, eperm);
    emit_oci_id_syscall_rule(f, libc::SYS_setreuid as u32, 2, uid_base, uid_max, true, false, eperm);
    emit_oci_id_syscall_rule(f, libc::SYS_setresuid as u32, 3, uid_base, uid_max, true, false, eperm);
    emit_oci_id_syscall_rule(f, libc::SYS_setfsuid as u32, 1, uid_base, uid_max, true, false, eperm);

    // 4 GID syscalls (allow AID_INET 3003 in addition to 0, 65534, and [uid_base..=uid_max])
    emit_oci_id_syscall_rule(f, libc::SYS_setgid as u32, 1, uid_base, uid_max, false, true, eperm);
    emit_oci_id_syscall_rule(f, libc::SYS_setregid as u32, 2, uid_base, uid_max, true, true, eperm);
    emit_oci_id_syscall_rule(f, libc::SYS_setresgid as u32, 3, uid_base, uid_max, true, true, eperm);
    emit_oci_id_syscall_rule(f, libc::SYS_setfsgid as u32, 1, uid_base, uid_max, true, true, eperm);

    // setgroups(size=arg0, list=arg1): allow size==0, fence size>0 without pointer TOCTOU!
    let nonzero_action = if use_user_notif {
        SECCOMP_RET_USER_NOTIF
    } else {
        SECCOMP_RET_ERRNO // errno=0 -> safe no-op preserving [3003] without executing sys_setgroups!
    };
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, libc::SYS_setgroups as u32, 0, 5));
    // Check both low32 and high32 of arg0 (size) == 0
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 2));
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 20));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0));
    f.push(stmt(BPF_RET | BPF_K, nonzero_action));
    // Reload syscall nr
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
}

/// Build classic BPF program for the chosen lane & tier.
fn build_filter(profile: SeccompProfile) -> Vec<SockFilter> {
    let mut f = Vec::with_capacity(320);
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
            // L3 Landlock v6 handles signals; statically block cross-PID resource, ptrace & process_vm_* syscalls
            emit_static_ptrace_and_procvm_block(&mut f, eperm);
            for nr in cross_pid_arg0_syscalls() {
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0)); // pid == 0 -> reload & allow
                f.push(stmt(BPF_RET | BPF_K, eperm));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
            }
            emit_which_who_rule(&mut f, libc::SYS_ioprio_set as u32, IOPRIO_WHO_PROCESS, eperm);
            emit_which_who_rule(&mut f, libc::SYS_setpriority as u32, PRIO_PROCESS, eperm);
        }
        SeccompProfile::LaneBUserNotif => {
            // Intercept cross-process signal & inspection calls -> USER_NOTIF
            for nr in user_notif_signal_syscalls() {
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1));
                f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
            }
            // Intercept prlimit64/sched_set* only when target pid != 0 -> USER_NOTIF
            for nr in cross_pid_arg0_syscalls() {
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
                f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0)); // pid == 0 -> allow
                f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
                f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
            }
            // Intercept ioprio_set/setpriority whenever not strictly (WHO_PROCESS/PRIO_PROCESS, 0)
            emit_which_who_rule(
                &mut f,
                libc::SYS_ioprio_set as u32,
                IOPRIO_WHO_PROCESS,
                SECCOMP_RET_USER_NOTIF,
            );
            emit_which_who_rule(
                &mut f,
                libc::SYS_setpriority as u32,
                PRIO_PROCESS,
                SECCOMP_RET_USER_NOTIF,
            );
        }
        SeccompProfile::LaneBOciService {
            uid_base,
            uid_max,
            use_user_notif,
        } => {
            // 5a. Mandatory Android-safe UID/GID + setgroups fence FIRST
            emit_oci_uid_gid_fence(&mut f, uid_base, uid_max, use_user_notif, eperm);

            // 5b. Standard Lane B cross-process protections (USER_NOTIF on L1/L2, static on L3)
            if use_user_notif {
                for nr in user_notif_signal_syscalls() {
                    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1));
                    f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
                }
                for nr in cross_pid_arg0_syscalls() {
                    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
                    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
                    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0));
                    f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
                    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
                }
                emit_which_who_rule(
                    &mut f,
                    libc::SYS_ioprio_set as u32,
                    IOPRIO_WHO_PROCESS,
                    SECCOMP_RET_USER_NOTIF,
                );
                emit_which_who_rule(
                    &mut f,
                    libc::SYS_setpriority as u32,
                    PRIO_PROCESS,
                    SECCOMP_RET_USER_NOTIF,
                );
            } else {
                emit_static_ptrace_and_procvm_block(&mut f, eperm);
                for nr in cross_pid_arg0_syscalls() {
                    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
                    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
                    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0));
                    f.push(stmt(BPF_RET | BPF_K, eperm));
                    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
                }
                emit_which_who_rule(&mut f, libc::SYS_ioprio_set as u32, IOPRIO_WHO_PROCESS, eperm);
                emit_which_who_rule(&mut f, libc::SYS_setpriority as u32, PRIO_PROCESS, eperm);
            }
        }
    }

    // 6. Default allow
    f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    f
}

/// Install Seccomp filter. When `profile.needs_listener()` is true, returns `Some(listener_fd)` for the supervisor thread.
pub fn install_seccomp(profile: SeccompProfile) -> Result<Option<RawFd>, String> {
    if let SeccompProfile::LaneBOciService {
        uid_base, uid_max, ..
    } = profile
    {
        if !is_valid_oci_uid_block(uid_base, uid_max) {
            return Err(format!(
                "refusing invalid OCI UID block {uid_base}..={uid_max}"
            ));
        }
    }
    let filter = build_filter(profile);
    let prog = SockFprog {
        len: filter.len() as u16,
        filter: filter.as_ptr(),
    };
    let flags = if profile.needs_listener() {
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
    if profile.needs_listener() {
        Ok(Some(rc as RawFd))
    } else {
        Ok(None)
    }
}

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
    let pfd = unsafe { libc::syscall(SYS_PIDFD_OPEN as libc::c_long, pid as libc::c_int, 0u32) } as i32;
    if pfd < 0 {
        return false;
    }
    let still_in_container = cgroups.list_pids(inst_id).contains(&pid);
    let pgid_ok = expected_pgid
        .map(|want| read_pid_pgid(pid) == Some(want))
        .unwrap_or(true);
    let ok = if still_in_container && pgid_ok {
        unsafe {
            libc::syscall(
                SYS_PIDFD_SEND_SIGNAL as libc::c_long,
                pfd,
                sig as libc::c_int,
                std::ptr::null::<libc::siginfo_t>(),
                0u32,
            ) == 0
        }
    } else {
        false
    };
    unsafe {
        libc::close(pfd);
    }
    ok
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
    let fd = unsafe { libc::open(path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
    if fd < 0 {
        return None;
    }
    let mut raw = vec![0u8; byte_len];
    let n = unsafe {
        libc::pread64(
            fd,
            raw.as_mut_ptr() as *mut libc::c_void,
            byte_len,
            remote_addr as libc::off64_t,
        )
    };
    unsafe {
        libc::close(fd);
    }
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
/// processes exit. Uses poll(POLLIN) before SECCOMP_IOCTL_NOTIF_RECV so POLLHUP terminates cleanly
/// with ZERO FD/thread leaks!
pub fn serve_seccomp_notif(
    notif_fd: RawFd,
    inst_id: u32,
    cgroups: Arc<HybridCgroupManager>,
    oci_uid_range: Option<(u32, u32)>,
) {
    loop {
        // Per man 2 seccomp_unotify: SECCOMP_IOCTL_NOTIF_RECV blocks forever after all tracees exit
        // unless we poll() for POLLHUP first!
        let mut pfd = libc::pollfd {
            fd: notif_fd,
            events: libc::POLLIN,
            revents: 0,
        };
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
                // Forward ONLY to members in caller's PGID that belong to this container cgroup
                if let Some(caller_pgid) = read_pid_pgid(req.pid as i32) {
                    if let Err(e) = forward_signal_to_pgid(&cgroups, inst_id, &pids, caller_pgid, sig) {
                        resp.error = -e;
                    }
                } else {
                    resp.error = -libc::ESRCH;
                }
            } else if target_pid == -1 {
                // Broadcast ONLY to this container's cgroup.procs via pidfd (never Android host!)
                // Resolve caller's TGID so a multithreaded Lane B caller never signals its own process!
                let caller_tgid = read_pid_tgid(req.pid as i32).unwrap_or(req.pid as i32);
                let mut sent = false;
                for &p in &pids {
                    if p != caller_tgid && p > 1 && safe_signal_container_pid(&cgroups, inst_id, p, sig, None) {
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
            // PTRACE_TRACEME (0) traces self and is needed by gdb/strace inside Lane B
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
            // M4 LaneBOciService: zero-TOCTOU setgroups(size > 0, list) fence!
            // NEVER issue CONTINUE on a userspace pointer: reject any forbidden GID with -EPERM,
            // and return emulated success (val=0, error=0, flags=0) when every requested GID is
            // strictly inside the container's safe GID set (keeping kernel Groups: strictly [3003]).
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
                resp.flags = 0; // Safe emulated no-op (zero TOCTOU!)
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

        let _ = unsafe { libc::ioctl(notif_fd, SECCOMP_IOCTL_NOTIF_SEND as _, &mut resp) };
    }

    unsafe {
        let _ = libc::close(notif_fd);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Lightweight classic-BPF interpreter verifying our exact `LaneBOciService` UID/GID fence
    /// bytecode across all 8 `set*uid`/`set*gid` syscalls, `setgroups`, `-1` sentinels, and
    /// high-32-bit smuggling attempts!
    fn eval_bpf(prog: &[SockFilter], data: &SeccompData) -> u32 {
        let raw = unsafe {
            std::slice::from_raw_parts(
                data as *const SeccompData as *const u8,
                std::mem::size_of::<SeccompData>(),
            )
        };
        let mut pc: usize = 0;
        let mut acc: u32 = 0;
        for _ in 0..10_000 {
            let ins = prog[pc];
            match ins.code {
                x if x == (BPF_LD | BPF_W | BPF_ABS) => {
                    let off = ins.k as usize;
                    acc = u32::from_ne_bytes([raw[off], raw[off + 1], raw[off + 2], raw[off + 3]]);
                    pc += 1;
                }
                x if x == (BPF_ALU | BPF_AND | BPF_K) => {
                    acc &= ins.k;
                    pc += 1;
                }
                x if x == (BPF_JMP | BPF_JEQ | BPF_K) => {
                    pc += 1 + if acc == ins.k { ins.jt as usize } else { ins.jf as usize };
                }
                x if x == (BPF_JMP | BPF_JGE | BPF_K) => {
                    pc += 1 + if acc >= ins.k { ins.jt as usize } else { ins.jf as usize };
                }
                x if x == (BPF_JMP | BPF_JGT | BPF_K) => {
                    pc += 1 + if acc > ins.k { ins.jt as usize } else { ins.jf as usize };
                }
                x if x == (BPF_RET | BPF_K) => return ins.k,
                other => panic!("unexpected BPF opcode {other:#x} at pc={pc}"),
            }
        }
        panic!("BPF program did not terminate");
    }

    fn mk_data(nr: i64, args: [u64; 6]) -> SeccompData {
        SeccompData {
            nr: nr as i32,
            arch: EXPECTED_AUDIT_ARCH,
            instruction_pointer: 0,
            args,
        }
    }

    #[test]
    fn lane_b_oci_service_uid_gid_fence_covers_all_syscalls_and_edge_cases() {
        let eperm = SECCOMP_RET_ERRNO | (libc::EPERM as u32 & 0xffff);
        let prog = build_filter(SeccompProfile::LaneBOciService {
            uid_base: 61000,
            uid_max: 61099,
            use_user_notif: true,
        });

        // Allowed UIDs: 0, 65534, 61000..=61099
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [0, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [61000, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [61099, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [65534, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);

        // Forbidden UIDs: 1..=59999 (incl. 1000 AID_SYSTEM, 3003 AID_INET, 10001 app), 60001 desktop, 65533 hidepid, 90001+
        for bad_uid in [1u64, 33, 1000, 3003, 10001, 59999, 60001, 61100, 65533, 90001, 0xFFFF_FFFF] {
            assert_eq!(
                eval_bpf(&prog, &mk_data(libc::SYS_setuid, [bad_uid, 0, 0, 0, 0, 0])),
                eperm,
                "setuid({bad_uid}) must return EPERM"
            );
        }
        // High-32-bit smuggling must be rejected!
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setuid, [(1u64 << 32) | 61037, 0, 0, 0, 0, 0])),
            eperm
        );

        // -1 sentinel allowed on setreuid / setresuid / setfsuid (both zero-extended and sign-extended!)
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setreuid, [0xFFFF_FFFF, 61037, 0, 0, 0, 0])),
            SECCOMP_RET_ALLOW
        );
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setresuid, [u64::MAX, 61037, u64::MAX, 0, 0, 0])),
            SECCOMP_RET_ALLOW
        );
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setresuid, [u64::MAX, 1000, u64::MAX, 0, 0, 0])),
            eperm
        );
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setfsuid, [0xFFFF_FFFF, 0, 0, 0, 0, 0])),
            SECCOMP_RET_ALLOW
        );
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setfsuid, [1000, 0, 0, 0, 0, 0])),
            eperm
        );

        // GID syscalls: 3003 (AID_INET) allowed ONLY on GID syscalls; 65533 & 1000 & 3009 blocked!
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgid, [3003, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgid, [61050, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgid, [65533, 0, 0, 0, 0, 0])), eperm);
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgid, [3009, 0, 0, 0, 0, 0])), eperm);
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setregid, [u64::MAX, 65533, 0, 0, 0, 0])),
            eperm
        );
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setresgid, [61050, 61050, u64::MAX, 0, 0, 0])),
            SECCOMP_RET_ALLOW
        );
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setfsgid, [65533, 0, 0, 0, 0, 0])), eperm);

        // setgroups: size==0 -> ALLOW; size>0 -> USER_NOTIF (or RET_ERRNO|0 on L3)
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgroups, [0, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setgroups, [1, 0x1000, 0, 0, 0, 0])),
            SECCOMP_RET_USER_NOTIF
        );
        let prog_l3 = build_filter(SeccompProfile::LaneBOciService {
            uid_base: 61000,
            uid_max: 61099,
            use_user_notif: false,
        });
        assert_eq!(
            eval_bpf(&prog_l3, &mk_data(libc::SYS_setgroups, [1, 0x1000, 0, 0, 0, 0])),
            SECCOMP_RET_ERRNO // errno=0 safe no-op
        );
        // M4-P0-1: L3 static profiles MUST block process_vm_readv/writev and non-TRACEME ptrace!
        assert_eq!(
            eval_bpf(&prog_l3, &mk_data(libc::SYS_process_vm_readv, [1, 0, 0, 0, 0, 0])),
            eperm
        );
        assert_eq!(
            eval_bpf(&prog_l3, &mk_data(libc::SYS_process_vm_writev, [1, 0, 0, 0, 0, 0])),
            eperm
        );
        assert_eq!(
            eval_bpf(&prog_l3, &mk_data(libc::SYS_ptrace, [16 /* PTRACE_ATTACH */, 1, 0, 0, 0, 0])),
            eperm
        );
        assert_eq!(
            eval_bpf(&prog_l3, &mk_data(libc::SYS_ptrace, [0 /* PTRACE_TRACEME */, 0, 0, 0, 0, 0])),
            SECCOMP_RET_ALLOW
        );

        // Verify Android 15+ netd-exempt synthetic high-UserId OCI UID block (200_008_000..=200_008_099)
        let prog_high = build_filter(SeccompProfile::LaneBOciService {
            uid_base: 200_008_000,
            uid_max: 200_008_099,
            use_user_notif: true,
        });
        assert_eq!(eval_bpf(&prog_high, &mk_data(libc::SYS_setuid, [0, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog_high, &mk_data(libc::SYS_setuid, [200_008_000, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog_high, &mk_data(libc::SYS_setuid, [200_008_099, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog_high, &mk_data(libc::SYS_setuid, [65534, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        assert_eq!(eval_bpf(&prog_high, &mk_data(libc::SYS_setgid, [3003, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
        for bad_uid in [1000u64, 8000, 10001, 61000, 65533, 200_007_999, 200_008_100, (1u64 << 32) | 200_008_000] {
            assert_eq!(
                eval_bpf(&prog_high, &mk_data(libc::SYS_setuid, [bad_uid, 0, 0, 0, 0, 0])),
                eperm,
                "high-uid block must reject setuid({bad_uid})"
            );
        }
    }
}
