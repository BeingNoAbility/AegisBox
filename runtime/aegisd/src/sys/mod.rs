//! Thin pure-`libc` system & synchronization primitives for `aegisd`.
//! Zero third-party OS wrapper crates (keeps 16KB static/dynamic Android NDK builds clean).

#![deny(clippy::undocumented_unsafe_blocks)]

mod fd_io;
mod fs_mount;
mod proc_ns;

#[allow(unused_imports)]
pub(crate) use fd_io::*;
pub(crate) use fs_mount::*;
#[allow(unused_imports)]
pub(crate) use proc_ns::*;

use std::ffi::CString;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixListener;
use std::sync::{Condvar, Mutex, MutexGuard, PoisonError, WaitTimeoutResult};
use std::time::Duration;

/// Lock a mutex without panicking on poison (`aegisd` release uses `panic = "abort"`,
/// so recovery only fires in debug/test teardown and prevents cascading double-panics).
#[inline]
pub(crate) fn lock_or_recover<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Wait on a `Condvar` without panicking on poison.
#[inline]
#[allow(dead_code)]
pub(crate) fn wait_or_recover<'a, T>(
    cv: &Condvar,
    guard: MutexGuard<'a, T>,
) -> MutexGuard<'a, T> {
    cv.wait(guard).unwrap_or_else(PoisonError::into_inner)
}

/// Timed wait on a `Condvar` without panicking on poison.
#[inline]
#[allow(dead_code)]
pub(crate) fn wait_timeout_or_recover<'a, T>(
    cv: &Condvar,
    guard: MutexGuard<'a, T>,
    dur: Duration,
) -> (MutexGuard<'a, T>, WaitTimeoutResult) {
    cv.wait_timeout(guard, dur)
        .unwrap_or_else(|e| e.into_inner())
}

/// Convert a runtime path/string to a NUL-terminated `CString` with contextual error.
#[inline]
pub(crate) fn to_cstr(value: &str, label: &str) -> Result<CString, String> {
    CString::new(value).map_err(|_| format!("{label} contains interior NUL byte"))
}

/// Bind a host-side container control socket (`sudo.sock` / `oci-ctl.sock`) with strict
/// `0:<lane_a_uid> 0o660` permissions (never transient `0o666`):
/// - Owner `UID 0` lets Lane B connect even without `CAP_DAC_OVERRIDE` AND prevents a
///   compromised Lane A process from `chmod`ing the socket back to `0o666`.
/// - Group `GID lane_a_uid` permits Lane A (`UID 60000+id`) while blocking other container UIDs.
/// - `chown` + `chmod` preserve the parent directory's `app_data_file` MCS SELinux xattr.
pub(crate) fn bind_container_unix_listener(
    path: &str,
    lane_a_uid: u32,
    label: &str,
) -> Result<UnixListener, String> {
    let _ = fs::remove_file(path);
    let listener = UnixListener::bind(path).map_err(|e| format!("bind {label} failed: {e}"))?;
    let c_path = to_cstr(path, label)?;
    if let Err(err) = chown_cstr(&c_path, 0, lane_a_uid as libc::gid_t) {
        let _ = fs::remove_file(path);
        return Err(format!("chown {label} (0:{lane_a_uid}) failed: {err}"));
    }
    if let Err(err) = fs::set_permissions(path, fs::Permissions::from_mode(0o660)) {
        let _ = fs::remove_file(path);
        return Err(format!("chmod {label} (0660) failed: {err}"));
    }
    let _ = listener.set_nonblocking(true);
    Ok(listener)
}
