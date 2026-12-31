//! Pure-`libc` process, credential, namespace, signal, and `close_range` primitives.

use std::io;
use std::os::unix::io::{AsRawFd, BorrowedFd};
use std::ptr;

// Linux 5.9+ unified UAPI syscall number across aarch64 and x86_64.
const SYS_CLOSE_RANGE: libc::c_long = 436;

#[inline]
fn check_zero(rc: libc::c_int) -> io::Result<()> {
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

/// Disassociate parts of the execution context (`CLONE_NEWNS`, `CLONE_NEWNET`, `CLONE_NEWUTS`, ...).
#[allow(dead_code)]
pub(crate) fn unshare(flags: libc::c_int) -> io::Result<()> {
    // SAFETY: `unshare` takes only an integer flag bitmask with no pointer arguments.
    let rc = unsafe { libc::unshare(flags) };
    check_zero(rc)
}

/// Reassociate the calling thread with the namespace referenced by `fd`.
#[allow(dead_code)]
pub(crate) fn setns(fd: BorrowedFd<'_>, nstype: libc::c_int) -> io::Result<()> {
    // SAFETY: `fd` is a valid borrowed namespace FD and `nstype` is an integer namespace flag.
    let rc = unsafe { libc::setns(fd.as_raw_fd(), nstype) };
    check_zero(rc)
}

/// Invoke `prctl(2)` with integer arguments (e.g. `PR_SET_DUMPABLE`, `PR_SET_NO_NEW_PRIVS`,
/// `PR_CAPBSET_DROP`, `PR_SET_PDEATHSIG`).
#[allow(dead_code)]
pub(crate) fn prctl(
    option: libc::c_int,
    arg2: libc::c_ulong,
    arg3: libc::c_ulong,
    arg4: libc::c_ulong,
    arg5: libc::c_ulong,
) -> io::Result<libc::c_int> {
    // SAFETY: All five arguments are scalar values matching the kernel `prctl(2)` ABI;
    // callers must only pass non-pointer `prctl` options to this wrapper.
    let rc = unsafe { libc::prctl(option, arg2, arg3, arg4, arg5) };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(rc)
    }
}

/// Create a new session and become its session leader (`setsid(2)`).
#[allow(dead_code)]
pub(crate) fn setsid() -> io::Result<libc::pid_t> {
    // SAFETY: `setsid` takes no arguments and cannot violate memory safety.
    let pid = unsafe { libc::setsid() };
    if pid < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(pid)
    }
}

/// Set the process group ID of `pid` to `pgid` (`setpgid(2)`).
#[allow(dead_code)]
pub(crate) fn setpgid(pid: libc::pid_t, pgid: libc::pid_t) -> io::Result<()> {
    // SAFETY: `setpgid` takes scalar process/group IDs and cannot violate memory safety.
    let rc = unsafe { libc::setpgid(pid, pgid) };
    check_zero(rc)
}

/// Send signal `sig` to `pid` (or process group when `pid <= 0`).
#[allow(dead_code)]
pub(crate) fn kill(pid: libc::pid_t, sig: libc::c_int) -> io::Result<()> {
    // SAFETY: `kill` takes scalar target and signal numbers and cannot violate memory safety.
    let rc = unsafe { libc::kill(pid, sig) };
    check_zero(rc)
}

/// Wait for child state change (`waitpid(2)`), returning `(waited_pid, raw_status)`.
#[allow(dead_code)]
pub(crate) fn waitpid_status(
    pid: libc::pid_t,
    options: libc::c_int,
) -> io::Result<(libc::pid_t, libc::c_int)> {
    let mut status: libc::c_int = 0;
    // SAFETY: `status` is a valid aligned stack `c_int` writable by the kernel.
    let wpid = unsafe { libc::waitpid(pid, &mut status, options) };
    if wpid < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok((wpid, status))
    }
}

/// Replace the calling thread's supplementary group IDs with `groups` (empty slice clears all).
#[allow(dead_code)]
pub(crate) fn set_supplementary_groups(groups: &[libc::gid_t]) -> io::Result<()> {
    let ptr = if groups.is_empty() {
        ptr::null()
    } else {
        groups.as_ptr()
    };
    // SAFETY: When `groups` is empty, count is 0 and pointer is NULL; otherwise `ptr` points
    // to `groups.len()` readable `gid_t` entries for the duration of the syscall.
    let rc = unsafe { libc::setgroups(groups.len(), ptr) };
    check_zero(rc)
}

/// Set real, effective, and saved group IDs atomically to `gid`.
#[allow(dead_code)]
pub(crate) fn setresgid_all(gid: libc::gid_t) -> io::Result<()> {
    // SAFETY: `setresgid` takes scalar GIDs and cannot violate memory safety.
    let rc = unsafe { libc::setresgid(gid, gid, gid) };
    check_zero(rc)
}

/// Set real, effective, and saved user IDs atomically to `uid`.
#[allow(dead_code)]
pub(crate) fn setresuid_all(uid: libc::uid_t) -> io::Result<()> {
    // SAFETY: `setresuid` takes scalar UIDs and cannot violate memory safety.
    let rc = unsafe { libc::setresuid(uid, uid, uid) };
    check_zero(rc)
}

/// Set the process file mode creation mask (`umask(2)`) and return the previous mask.
#[allow(dead_code)]
pub(crate) fn umask(mask: libc::mode_t) -> libc::mode_t {
    // SAFETY: `umask` always succeeds and takes only a scalar mode bitmask.
    unsafe { libc::umask(mask) }
}

/// Attempt Linux 5.9+ `close_range(first_fd, ~0U, 0)` (anti-CVE-2024-21626).
/// Returns `true` on success; callers fall back to scanning `/proc/self/fd` when `false`.
#[allow(dead_code)]
pub(crate) fn close_range_from(first_fd: u32) -> bool {
    // SAFETY: `SYS_close_range` takes three scalar `unsigned int` arguments (`first`, `last`, `flags`)
    // and closes open descriptors >= `first_fd`; callers only invoke this in single-threaded
    // post-fork child contexts where closing FDs >= `first_fd` cannot invalidate live Rust I/O handles.
    let rc = unsafe {
        libc::syscall(
            SYS_CLOSE_RANGE,
            first_fd as libc::c_uint,
            u32::MAX as libc::c_uint,
            0 as libc::c_uint,
        )
    };
    rc == 0
}
