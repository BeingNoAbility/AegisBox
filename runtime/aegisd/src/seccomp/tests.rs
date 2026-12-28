use super::bpf::build_filter;
use super::*;

/// Lightweight classic-BPF interpreter verifying our exact bytecode across all profiles,
/// syscalls, jump bounds, `-1` sentinels, and high-32-bit smuggling attempts!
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
fn bpf_jump_offsets_and_arch_check_valid_for_all_profiles() {
    let profiles = [
        SeccompProfile::LaneA,
        SeccompProfile::LaneBL3Static,
        SeccompProfile::LaneBUserNotif,
        SeccompProfile::LaneBOciService {
            uid_base: 200_008_000,
            uid_max: 200_008_099,
            use_user_notif: true,
        },
        SeccompProfile::LaneBOciService {
            uid_base: 200_008_000,
            uid_max: 200_008_099,
            use_user_notif: false,
        },
    ];
    for prof in profiles {
        let prog = build_filter(prof);
        assert!(!prog.is_empty() && prog.len() <= 4096);
        assert_eq!(prog.last().unwrap().code, BPF_RET | BPF_K);
        // Verify every jump instruction lands strictly within program bounds and every LD stays inside SeccompData
        for (pc, ins) in prog.iter().enumerate() {
            let class = ins.code & 0x07;
            if class == BPF_JMP {
                let t = pc + 1 + ins.jt as usize;
                let f = pc + 1 + ins.jf as usize;
                assert!(t < prog.len(), "{prof:?} pc={pc} jt={t} out of bounds {}", prog.len());
                assert!(f < prog.len(), "{prof:?} pc={pc} jf={f} out of bounds {}", prog.len());
            } else if ins.code == (BPF_LD | BPF_W | BPF_ABS) {
                assert!(
                    (ins.k as usize) + 4 <= std::mem::size_of::<SeccompData>(),
                    "{prof:?} pc={pc} load offset {} out of bounds",
                    ins.k
                );
            }
        }
        // Wrong audit_arch MUST trigger SECCOMP_RET_KILL_PROCESS
        let bad_arch = SeccompData {
            nr: libc::SYS_getpid as i32,
            arch: 0xDEAD_BEEF,
            instruction_pointer: 0,
            args: [0; 6],
        };
        assert_eq!(eval_bpf(&prog, &bad_arch), SECCOMP_RET_KILL_PROCESS);
        // Benign syscall allowed
        assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_getpid, [0; 6])), SECCOMP_RET_ALLOW);
    }
}

#[test]
fn lane_a_blocks_host_dangerous_syscalls_but_allows_multithreaded_sched_and_prlimit() {
    let eperm = SECCOMP_RET_ERRNO | (libc::EPERM as u32 & 0xffff);
    let prog = build_filter(SeccompProfile::LaneA);
    assert!(!SeccompProfile::LaneA.needs_listener());

    // Static blocklist must return EPERM
    for nr in [
        libc::SYS_mount,
        libc::SYS_umount2,
        libc::SYS_pivot_root,
        libc::SYS_setns,
        libc::SYS_reboot,
        libc::SYS_bpf,
        SYS_IO_URING_SETUP,
        SYS_PROCESS_MRELEASE,
        SYS_PROCESS_MADVISE,
        libc::SYS_userfaultfd,
    ] {
        assert_eq!(eval_bpf(&prog, &mk_data(nr, [0; 6])), eperm, "syscall {nr} must be blocked");
    }

    // mknodat: S_IFBLK & S_IFCHR blocked, S_IFIFO allowed
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_mknodat, [0, 0, (libc::S_IFBLK | 0o600) as u64, 0, 0, 0])),
        eperm
    );
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_mknodat, [0, 0, (libc::S_IFCHR | 0o600) as u64, 0, 0, 0])),
        eperm
    );
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_mknodat, [0, 0, (libc::S_IFIFO | 0o600) as u64, 0, 0, 0])),
        SECCOMP_RET_ALLOW
    );

    // Lane A MUST allow sched_setaffinity & prlimit64 with pid != 0 (Chromium/JVM/FFmpeg invariant!)
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_sched_setaffinity, [1234, 8, 0, 0, 0, 0])),
        SECCOMP_RET_ALLOW
    );
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_prlimit64, [1234, 0, 0, 0, 0, 0])),
        SECCOMP_RET_ALLOW
    );
}

#[test]
fn lane_b_user_notif_and_l3_static_guard_signals_and_priority() {
    let eperm = SECCOMP_RET_ERRNO | (libc::EPERM as u32 & 0xffff);
    let notif_prog = build_filter(SeccompProfile::LaneBUserNotif);
    let l3_prog = build_filter(SeccompProfile::LaneBL3Static);
    assert!(SeccompProfile::LaneBUserNotif.needs_listener());
    assert!(!SeccompProfile::LaneBL3Static.needs_listener());

    // L1/L2 USER_NOTIF intercepts kill/tgkill/prlimit64(pid!=0)/ioprio_set(who!=0)/setpriority(who!=0)
    assert_eq!(eval_bpf(&notif_prog, &mk_data(libc::SYS_kill, [1, 9, 0, 0, 0, 0])), SECCOMP_RET_USER_NOTIF);
    assert_eq!(eval_bpf(&notif_prog, &mk_data(libc::SYS_tgkill, [1, 1, 9, 0, 0, 0])), SECCOMP_RET_USER_NOTIF);
    assert_eq!(eval_bpf(&notif_prog, &mk_data(libc::SYS_prlimit64, [0, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
    assert_eq!(eval_bpf(&notif_prog, &mk_data(libc::SYS_prlimit64, [1, 0, 0, 0, 0, 0])), SECCOMP_RET_USER_NOTIF);
    assert_eq!(
        eval_bpf(&notif_prog, &mk_data(libc::SYS_ioprio_set, [IOPRIO_WHO_PROCESS as u64, 0, 0, 0, 0, 0])),
        SECCOMP_RET_ALLOW
    );
    assert_eq!(
        eval_bpf(&notif_prog, &mk_data(libc::SYS_ioprio_set, [IOPRIO_WHO_PROCESS as u64, 1, 0, 0, 0, 0])),
        SECCOMP_RET_USER_NOTIF
    );
    assert_eq!(
        eval_bpf(&notif_prog, &mk_data(libc::SYS_setpriority, [PRIO_PROCESS as u64, 0, 0, 0, 0, 0])),
        SECCOMP_RET_ALLOW
    );
    assert_eq!(
        eval_bpf(&notif_prog, &mk_data(libc::SYS_setpriority, [PRIO_PROCESS as u64, 1, 0, 0, 0, 0])),
        SECCOMP_RET_USER_NOTIF
    );

    // L3 static returns EPERM on cross-PID resource & priority mutations, ALLOW on self
    assert_eq!(eval_bpf(&l3_prog, &mk_data(libc::SYS_prlimit64, [0, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
    assert_eq!(eval_bpf(&l3_prog, &mk_data(libc::SYS_prlimit64, [1, 0, 0, 0, 0, 0])), eperm);
    assert_eq!(
        eval_bpf(&l3_prog, &mk_data(libc::SYS_setpriority, [PRIO_PROCESS as u64, 0, 0, 0, 0, 0])),
        SECCOMP_RET_ALLOW
    );
    assert_eq!(
        eval_bpf(&l3_prog, &mk_data(libc::SYS_setpriority, [2 /* PRIO_USER */, 0, 0, 0, 0, 0])),
        eperm
    );
}

#[test]
fn lane_b_oci_service_uid_gid_fence_covers_all_syscalls_and_edge_cases() {
    let eperm = SECCOMP_RET_ERRNO | (libc::EPERM as u32 & 0xffff);
    let prog = build_filter(SeccompProfile::LaneBOciService {
        uid_base: 200_008_000,
        uid_max: 200_008_099,
        use_user_notif: true,
    });

    // Allowed UIDs: 0, 65534, 200_008_000..=200_008_099
    assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [0, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
    assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [200_008_000, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
    assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [200_008_099, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
    assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setuid, [65534, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);

    // Forbidden UIDs: Android system/app/legacy/hidepid/out-of-block
    for bad_uid in [
        1u64, 33, 1000, 3003, 8000, 10001, 59999, 60001, 61000, 65533, 90001,
        200_007_999, 200_008_100, 0xFFFF_FFFF,
    ] {
        assert_eq!(
            eval_bpf(&prog, &mk_data(libc::SYS_setuid, [bad_uid, 0, 0, 0, 0, 0])),
            eperm,
            "setuid({bad_uid}) must return EPERM"
        );
    }
    // High-32-bit smuggling must be rejected!
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_setuid, [(1u64 << 32) | 200_008_037, 0, 0, 0, 0, 0])),
        eperm
    );

    // -1 sentinel allowed on setreuid / setresuid / setfsuid
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_setreuid, [0xFFFF_FFFF, 200_008_037, 0, 0, 0, 0])),
        SECCOMP_RET_ALLOW
    );
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_setresuid, [u64::MAX, 200_008_037, u64::MAX, 0, 0, 0])),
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
    assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgid, [200_008_050, 0, 0, 0, 0, 0])), SECCOMP_RET_ALLOW);
    assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgid, [65533, 0, 0, 0, 0, 0])), eperm);
    assert_eq!(eval_bpf(&prog, &mk_data(libc::SYS_setgid, [3009, 0, 0, 0, 0, 0])), eperm);
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_setregid, [u64::MAX, 65533, 0, 0, 0, 0])),
        eperm
    );
    assert_eq!(
        eval_bpf(&prog, &mk_data(libc::SYS_setresgid, [200_008_050, 200_008_050, u64::MAX, 0, 0, 0])),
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
        uid_base: 200_008_000,
        uid_max: 200_008_099,
        use_user_notif: false,
    });
    assert_eq!(
        eval_bpf(&prog_l3, &mk_data(libc::SYS_setgroups, [1, 0x1000, 0, 0, 0, 0])),
        SECCOMP_RET_ERRNO
    );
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
}

#[test]
fn install_seccomp_rejects_invalid_oci_uid_block_fail_closed() {
    let err = install_seccomp(SeccompProfile::LaneBOciService {
        uid_base: 61_000,
        uid_max: 61_099,
        use_user_notif: true,
    });
    assert!(err.is_err());
}
