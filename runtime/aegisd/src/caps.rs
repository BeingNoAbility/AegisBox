//! Capability dropping (PR_CAPBSET_DROP + capset), PR_SET_NO_NEW_PRIVS, and close_range (anti-CVE-2024-21626).

use std::fs;

const LINUX_CAPABILITY_VERSION_3: u32 = 0x2008_0522;

#[repr(C)]
struct CapUserHeader {
    version: u32,
    pid: i32,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct CapUserData {
    effective: u32,
    permitted: u32,
    inheritable: u32,
}

// Linux capability numbers (include/uapi/linux/capability.h)
const CAP_CHOWN: u32 = 0;
const CAP_DAC_OVERRIDE: u32 = 1;
const CAP_DAC_READ_SEARCH: u32 = 2;
const CAP_FOWNER: u32 = 3;
const CAP_FSETID: u32 = 4;
const CAP_KILL: u32 = 5;
const CAP_SETGID: u32 = 6;
const CAP_SETUID: u32 = 7;
const CAP_SETPCAP: u32 = 8;
const CAP_NET_BIND_SERVICE: u32 = 10;
const CAP_AUDIT_WRITE: u32 = 29;
const CAP_LAST_CAP_UPPER: u32 = 44;

/// Allowed minimal capabilities for Lane B (UID 0 package management / service admin).
/// Strictly excludes CAP_SYS_ADMIN, CAP_SYS_BOOT, CAP_SYS_MODULE, CAP_SYS_RAWIO,
/// CAP_MKNOD, CAP_NET_ADMIN, CAP_SYS_PTRACE, CAP_MAC_ADMIN, CAP_MAC_OVERRIDE,
/// CAP_SYS_TIME, CAP_SYS_CHROOT, CAP_SYSLOG, CAP_BPF, CAP_PERFMON.
const LANE_B_KEEP_CAPS: &[u32] = &[
    CAP_CHOWN,
    CAP_DAC_OVERRIDE,
    CAP_DAC_READ_SEARCH,
    CAP_FOWNER,
    CAP_FSETID,
    CAP_KILL,
    CAP_SETGID,
    CAP_SETUID,
    CAP_NET_BIND_SERVICE,
    CAP_AUDIT_WRITE,
];

fn max_cap() -> u32 {
    fs::read_to_string("/proc/sys/kernel/cap_last_cap")
        .ok()
        .and_then(|s| s.trim().parse::<u32>().ok())
        .unwrap_or(CAP_LAST_CAP_UPPER)
}

fn capset_mask(mask: u64) -> Result<(), String> {
    let hdr = CapUserHeader {
        version: LINUX_CAPABILITY_VERSION_3,
        pid: 0,
    };
    let data = [
        CapUserData {
            effective: (mask & 0xffff_ffff) as u32,
            permitted: (mask & 0xffff_ffff) as u32,
            inheritable: 0,
        },
        CapUserData {
            effective: ((mask >> 32) & 0xffff_ffff) as u32,
            permitted: ((mask >> 32) & 0xffff_ffff) as u32,
            inheritable: 0,
        },
    ];
    let rc = unsafe { libc::syscall(libc::SYS_capset, &hdr, data.as_ptr()) };
    if rc != 0 {
        return Err(format!("capset failed: {}", std::io::Error::last_os_error()));
    }
    Ok(())
}

/// Permanently drop ALL capabilities from bounding set, switch to UID/GID `uid`, and set NO_NEW_PRIVS.
pub fn drop_to_lane_a(uid: u32, extra_gids: &[u32]) -> Result<(), String> {
    let last = max_cap();
    for cap in 0..=last {
        unsafe {
            let _ = libc::prctl(libc::PR_CAPBSET_DROP, cap as libc::c_ulong, 0, 0, 0);
        }
    }

    unsafe {
        if !extra_gids.is_empty() {
            let _ = libc::setgroups(extra_gids.len() as _, extra_gids.as_ptr());
        } else {
            let _ = libc::setgroups(0, std::ptr::null());
        }
        if libc::setresgid(uid, uid, uid) != 0 {
            return Err(format!("setresgid({uid}) failed: {}", std::io::Error::last_os_error()));
        }
        if libc::setresuid(uid, uid, uid) != 0 {
            return Err(format!("setresuid({uid}) failed: {}", std::io::Error::last_os_error()));
        }
    }

    capset_mask(0)?;
    set_no_new_privs()?;
    Ok(())
}

/// Permanently drop all host-dangerous capabilities from bounding set for Lane B (UID 0),
/// clear inherited Android supplementary groups (e.g. AID_READPROC 3009 / AID_SDCARD_RW 1015)
/// down to strictly [0, 3003], keep ONLY minimal package-management caps, and set PR_SET_NO_NEW_PRIVS.
pub fn drop_to_lane_b() -> Result<(), String> {
    let lane_b_gids: [u32; 2] = [0, 3003];
    unsafe {
        let _ = libc::setgroups(lane_b_gids.len() as _, lane_b_gids.as_ptr());
        let _ = libc::setresgid(0, 0, 0);
        let _ = libc::setresuid(0, 0, 0);
    }

    let last = max_cap();
    let mut keep_mask: u64 = 0;
    for &c in LANE_B_KEEP_CAPS {
        if c <= last {
            keep_mask |= 1u64 << c;
        }
    }

    for cap in 0..=last {
        if (keep_mask & (1u64 << cap)) == 0 {
            unsafe {
                let _ = libc::prctl(libc::PR_CAPBSET_DROP, cap as libc::c_ulong, 0, 0, 0);
            }
        }
    }

    capset_mask(keep_mask)?;
    set_no_new_privs()?;
    Ok(())
}

/// Permanently drop all host-dangerous capabilities for `LaneBOciService` (UID 0 OCI entrypoints
/// that drop privileges to mapped safe & `netd`-exempt UIDs `200_008_000..=1_999_908_099`).
/// Sets supplementary groups strictly to `[3003]` (`AID_INET` ONLY — NEVER `0`, `3009`, `1015`, or `65533`!)
/// so when workers drop via `setgid`/`setuid` (with `setgroups` fenced by Seccomp), zero root or
/// Android-privileged supplementary group is ever retained!
pub fn drop_to_lane_b_oci() -> Result<(), String> {
    let oci_gids: [u32; 1] = [aegis_proto::AID_INET_GID];
    unsafe {
        let _ = libc::setgroups(oci_gids.len() as _, oci_gids.as_ptr());
        let _ = libc::setresgid(0, 0, 0);
        let _ = libc::setresuid(0, 0, 0);
    }

    let last = max_cap();
    let mut keep_mask: u64 = 0;
    for &c in LANE_B_KEEP_CAPS {
        if c <= last {
            keep_mask |= 1u64 << c;
        }
    }

    for cap in 0..=last {
        if (keep_mask & (1u64 << cap)) == 0 {
            unsafe {
                let _ = libc::prctl(libc::PR_CAPBSET_DROP, cap as libc::c_ulong, 0, 0, 0);
            }
        }
    }

    capset_mask(keep_mask)?;
    set_no_new_privs()?;
    Ok(())
}

/// Drop all host-dangerous caps for the L3 shared-domain `aegis-anchor` supervisor, while retaining
/// ONLY `CAP_SETPCAP` in addition to `LANE_B_KEEP_CAPS` so forked Lane A / Lane B children can
/// execute `PR_CAPBSET_DROP` to clear their own bounding sets cleanly (and drop `CAP_SETPCAP`).
pub fn drop_to_l3_anchor() -> Result<(), String> {
    let lane_b_gids: [u32; 2] = [0, 3003];
    unsafe {
        let _ = libc::setgroups(lane_b_gids.len() as _, lane_b_gids.as_ptr());
        let _ = libc::setresgid(0, 0, 0);
        let _ = libc::setresuid(0, 0, 0);
    }

    let last = max_cap();
    let mut keep_mask: u64 = 0;
    for &c in LANE_B_KEEP_CAPS {
        if c <= last {
            keep_mask |= 1u64 << c;
        }
    }
    if CAP_SETPCAP <= last {
        keep_mask |= 1u64 << CAP_SETPCAP;
    }

    for cap in 0..=last {
        if (keep_mask & (1u64 << cap)) == 0 {
            unsafe {
                let _ = libc::prctl(libc::PR_CAPBSET_DROP, cap as libc::c_ulong, 0, 0, 0);
            }
        }
    }

    capset_mask(keep_mask)?;
    set_no_new_privs()?;
    Ok(())
}

pub fn set_no_new_privs() -> Result<(), String> {
    let rc = unsafe { libc::prctl(libc::PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) };
    if rc != 0 {
        return Err(format!(
            "PR_SET_NO_NEW_PRIVS failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

pub fn set_non_dumpable() {
    unsafe {
        let _ = libc::prctl(libc::PR_SET_DUMPABLE, 0, 0, 0, 0);
    }
}

/// Close all FDs >= min_fd using Linux 5.9+ close_range(3, ~0U, 0) (anti-CVE-2024-21626).
pub fn close_fds_from(min_fd: u32) {
    #[cfg(target_arch = "aarch64")]
    const SYS_CLOSE_RANGE: libc::c_long = 436;
    #[cfg(target_arch = "x86_64")]
    const SYS_CLOSE_RANGE: libc::c_long = 436;

    let rc = unsafe { libc::syscall(SYS_CLOSE_RANGE, min_fd as libc::c_uint, !0u32, 0u32) };
    if rc == 0 {
        return;
    }

    // Fallback: close open FDs listed in /proc/self/fd
    if let Ok(entries) = fs::read_dir("/proc/self/fd") {
        let mut to_close = Vec::new();
        for e in entries.flatten() {
            if let Ok(fd) = e.file_name().to_string_lossy().parse::<i32>() {
                if fd >= min_fd as i32 {
                    to_close.push(fd);
                }
            }
        }
        for fd in to_close {
            unsafe {
                let _ = libc::close(fd);
            }
        }
    }
}
