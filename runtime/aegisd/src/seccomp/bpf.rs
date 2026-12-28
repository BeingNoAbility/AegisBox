//! Classic Seccomp-BPF filter construction: static blocklists, cross-PID guards,
//! ptrace/process_vm blocks, and the `LaneBOciService` UID/GID + `setgroups` fence.

use aegis_proto::{AID_INET_GID, NOBODY_UID_GID};

use super::{
    SeccompProfile, SockFilter, BPF_ABS, BPF_ALU, BPF_AND, BPF_JEQ, BPF_JGE, BPF_JGT, BPF_JMP,
    BPF_K, BPF_LD, BPF_RET, BPF_W, EXPECTED_AUDIT_ARCH, IOPRIO_WHO_PROCESS, PRIO_PROCESS,
    SECCOMP_RET_ALLOW, SECCOMP_RET_ERRNO, SECCOMP_RET_KILL_PROCESS, SECCOMP_RET_USER_NOTIF,
    SYS_FSCONFIG, SYS_FSMOUNT, SYS_FSOPEN, SYS_FSPICK, SYS_IO_URING_SETUP, SYS_MOUNT_SETATTR,
    SYS_MOVE_MOUNT, SYS_OPEN_TREE, SYS_PERF_EVENT_OPEN, SYS_PIDFD_OPEN, SYS_PIDFD_SEND_SIGNAL,
    SYS_PROCESS_MADVISE, SYS_PROCESS_MRELEASE, SYS_SCHED_SETATTR,
};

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
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0xFFFF_FFFF, 0, 4));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, high_off));
        ok_patches.push(f.len());
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 0));
        ok_patches.push(f.len());
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0xFFFF_FFFF, 0, 0));
        deny_patches.push(f.len());
        f.push(jump(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 0));
    }

    // For all non-sentinel values, high32 MUST be 0 (block high-32-bit smuggling)
    f.push(stmt(BPF_LD | BPF_W | BPF_ABS, high_off));
    f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0));
    deny_patches.push(f.len());
    f.push(jump(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 0));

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
    f.push(jump(BPF_JMP | BPF_JGE | BPF_K, uid_base, 1, 0));
    deny_patches.push(f.len());
    f.push(jump(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 0));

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
#[allow(clippy::too_many_arguments)]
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

/// Emit the complete `LaneBOciService` UID/GID + `setgroups` fence.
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

fn emit_lane_b_static_rules(f: &mut Vec<SockFilter>, eperm: u32) {
    emit_static_ptrace_and_procvm_block(f, eperm);
    for nr in cross_pid_arg0_syscalls() {
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0)); // pid == 0 -> reload & allow
        f.push(stmt(BPF_RET | BPF_K, eperm));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
    }
    emit_which_who_rule(f, libc::SYS_ioprio_set as u32, IOPRIO_WHO_PROCESS, eperm);
    emit_which_who_rule(f, libc::SYS_setpriority as u32, PRIO_PROCESS, eperm);
}

fn emit_lane_b_user_notif_rules(f: &mut Vec<SockFilter>) {
    for nr in user_notif_signal_syscalls() {
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1));
        f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
    }
    for nr in cross_pid_arg0_syscalls() {
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 4));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 16));
        f.push(jump(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0)); // pid == 0 -> allow
        f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF));
        f.push(stmt(BPF_LD | BPF_W | BPF_ABS, 0));
    }
    emit_which_who_rule(
        f,
        libc::SYS_ioprio_set as u32,
        IOPRIO_WHO_PROCESS,
        SECCOMP_RET_USER_NOTIF,
    );
    emit_which_who_rule(
        f,
        libc::SYS_setpriority as u32,
        PRIO_PROCESS,
        SECCOMP_RET_USER_NOTIF,
    );
}

/// Build classic BPF program for the chosen lane & tier.
pub(super) fn build_filter(profile: SeccompProfile) -> Vec<SockFilter> {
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
            emit_lane_b_static_rules(&mut f, eperm);
        }
        SeccompProfile::LaneBUserNotif => {
            emit_lane_b_user_notif_rules(&mut f);
        }
        SeccompProfile::LaneBOciService {
            uid_base,
            uid_max,
            use_user_notif,
        } => {
            emit_oci_uid_gid_fence(&mut f, uid_base, uid_max, use_user_notif, eperm);
            if use_user_notif {
                emit_lane_b_user_notif_rules(&mut f);
            } else {
                emit_lane_b_static_rules(&mut f, eperm);
            }
        }
    }

    // 6. Default allow
    f.push(stmt(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    f
}
