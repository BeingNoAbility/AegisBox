//! Arch-independent (aarch64 + x86_64) Seccomp-BPF filter builder & 4-branch SECCOMP_RET_USER_NOTIF supervisor.
//! - Lane A: pure static BPF (zero USER_NOTIF overhead; does NOT block sched_setaffinity/prlimit64 pid != 0).
//! - Lane B (L3 Landlock ABI >= 6): pure static BPF + blocks prlimit64/sched_set*/ioprio_set/setpriority cross-PID.
//! - Lane B (L1/L2 GKI 5.15-6.6): static blocklist + poll()-driven 4-branch USER_NOTIF firewall (zero FD/thread leak).

mod bpf;
mod notif;
#[cfg(test)]
mod tests;

pub use notif::serve_seccomp_notif;

use aegis_proto::is_valid_oci_uid_block;
use std::os::unix::io::RawFd;

// BPF instruction constants
pub(super) const BPF_LD: u16 = 0x00;
pub(super) const BPF_JMP: u16 = 0x05;
pub(super) const BPF_RET: u16 = 0x06;
pub(super) const BPF_ALU: u16 = 0x04;
pub(super) const BPF_W: u16 = 0x00;
pub(super) const BPF_ABS: u16 = 0x20;
pub(super) const BPF_JEQ: u16 = 0x10;
pub(super) const BPF_JGT: u16 = 0x20;
pub(super) const BPF_JGE: u16 = 0x30;
pub(super) const BPF_K: u16 = 0x00;
pub(super) const BPF_AND: u16 = 0x50;

pub(super) const SECCOMP_RET_KILL_PROCESS: u32 = 0x8000_0000;
pub(super) const SECCOMP_RET_ERRNO: u32 = 0x0005_0000;
pub(super) const SECCOMP_RET_USER_NOTIF: u32 = 0x7fc0_0000;
pub(super) const SECCOMP_RET_ALLOW: u32 = 0x7fff_0000;

const SECCOMP_SET_MODE_FILTER: libc::c_ulong = 1;
const SECCOMP_FILTER_FLAG_NEW_LISTENER: libc::c_ulong = 1 << 3;

#[cfg(target_arch = "aarch64")]
pub(super) const EXPECTED_AUDIT_ARCH: u32 = 0xc000_00b7; // AUDIT_ARCH_AARCH64
#[cfg(target_arch = "x86_64")]
pub(super) const EXPECTED_AUDIT_ARCH: u32 = 0xc000_003e; // AUDIT_ARCH_X86_64

// Syscall numbers verified directly against NDK r28c Linux UAPI headers for aarch64 & x86_64
pub(super) const SYS_PIDFD_SEND_SIGNAL: i64 = 424;
pub(super) const SYS_IO_URING_SETUP: i64 = 425;
pub(super) const SYS_OPEN_TREE: i64 = 428;
pub(super) const SYS_MOVE_MOUNT: i64 = 429;
pub(super) const SYS_FSOPEN: i64 = 430;
pub(super) const SYS_FSCONFIG: i64 = 431;
pub(super) const SYS_FSMOUNT: i64 = 432;
pub(super) const SYS_FSPICK: i64 = 433;
pub(super) const SYS_PIDFD_OPEN: i64 = 434;
pub(super) const SYS_PROCESS_MADVISE: i64 = 440;
pub(super) const SYS_MOUNT_SETATTR: i64 = 442;
pub(super) const SYS_PROCESS_MRELEASE: i64 = 448;

#[cfg(target_arch = "aarch64")]
pub(super) const SYS_SCHED_SETATTR: i64 = 274;
#[cfg(target_arch = "x86_64")]
pub(super) const SYS_SCHED_SETATTR: i64 = 314;

#[cfg(target_arch = "aarch64")]
pub(super) const SYS_PERF_EVENT_OPEN: i64 = 241;
#[cfg(target_arch = "x86_64")]
pub(super) const SYS_PERF_EVENT_OPEN: i64 = 298;

pub(super) const IOPRIO_WHO_PROCESS: u32 = 1;
pub(super) const PRIO_PROCESS: u32 = 0;

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct SockFilter {
    pub(super) code: u16,
    pub(super) jt: u8,
    pub(super) jf: u8,
    pub(super) k: u32,
}

#[repr(C)]
struct SockFprog {
    len: u16,
    filter: *const SockFilter,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct SeccompData {
    pub(super) nr: i32,
    pub(super) arch: u32,
    pub(super) instruction_pointer: u64,
    pub(super) args: [u64; 6],
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct SeccompNotif {
    pub(super) id: u64,
    pub(super) pid: u32,
    pub(super) flags: u32,
    pub(super) data: SeccompData,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct SeccompNotifResp {
    pub(super) id: u64,
    pub(super) val: i64,
    pub(super) error: i32,
    pub(super) flags: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SeccompProfile {
    LaneA,
    LaneBL3Static,
    LaneBUserNotif,
    /// Hardened OCI Service Lane:
    /// All Lane B protections + strict BPF UID/GID fence covering ALL 8 `set*uid`/`set*gid` syscalls
    /// (checking both low32 & high32 + `-1` sentinel where valid) + zero-TOCTOU `setgroups` fence,
    /// hard-blocking Android UIDs, `PROCFS_HIDEPID_GID (65533)`, and foreign blocks!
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

/// Pre-built static Seccomp-BPF program ready for zero-allocation post-`fork()` installation.
pub struct CompiledSeccompFilter {
    filter: Vec<SockFilter>,
    flags: libc::c_ulong,
}

impl CompiledSeccompFilter {
    /// Build and validate the Seccomp-BPF program strictly BEFORE `fork()`.
    pub fn compile(profile: SeccompProfile) -> Result<Self, String> {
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
        let filter = bpf::build_filter(profile);
        if u16::try_from(filter.len()).is_err() {
            return Err("seccomp filter length exceeds u16::MAX".to_string());
        }
        let flags = if profile.needs_listener() {
            SECCOMP_FILTER_FLAG_NEW_LISTENER
        } else {
            0
        };
        Ok(Self { filter, flags })
    }

    /// Install this pre-built filter via raw `SYS_seccomp` (or `PR_SET_SECCOMP` semantics)
    /// with zero heap allocation; async-signal-safe in single-threaded post-`fork()` children.
    /// Returns the raw syscall result (`>= 0` on success; `< 0` on error).
    pub fn install_raw(&self) -> libc::c_long {
        let prog = SockFprog {
            len: self.filter.len() as u16,
            filter: self.filter.as_ptr(),
        };
        // SAFETY: `prog` is a valid `#[repr(C)] struct sock_fprog` whose `filter` pointer remains
        // live and readable for `prog.len` `SockFilter` instructions throughout `SYS_seccomp`.
        unsafe {
            libc::syscall(
                libc::SYS_seccomp,
                SECCOMP_SET_MODE_FILTER,
                self.flags,
                &prog as *const SockFprog,
            )
        }
    }
}

/// Install Seccomp filter. When `profile.needs_listener()` is true, returns `Some(listener_fd)` for the supervisor thread.
pub fn install_seccomp(profile: SeccompProfile) -> Result<Option<RawFd>, String> {
    let compiled = CompiledSeccompFilter::compile(profile)?;
    let rc = compiled.install_raw();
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
