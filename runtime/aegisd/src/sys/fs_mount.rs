//! Pure-`libc` filesystem, mount, ownership, and xattr primitives for `aegisd`.

use std::ffi::CStr;
use std::io;
use std::mem::MaybeUninit;
use std::ptr;

const MAX_XATTR_LEN: usize = 4096;

#[inline]
fn check_zero(rc: libc::c_int) -> io::Result<()> {
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

/// Mount a filesystem or execute a bind/remount/propagation operation.
#[allow(dead_code)]
pub(crate) fn mount(
    source: Option<&CStr>,
    target: &CStr,
    fstype: Option<&CStr>,
    flags: libc::c_ulong,
    data: Option<&CStr>,
) -> io::Result<()> {
    let src_ptr = source.map_or(ptr::null(), CStr::as_ptr);
    let fstype_ptr = fstype.map_or(ptr::null(), CStr::as_ptr);
    let data_ptr = data.map_or(ptr::null(), |d| d.as_ptr().cast::<libc::c_void>());
    // SAFETY: `target` is a valid NUL-terminated C string; `source`, `fstype`, and `data`
    // are either NULL or valid NUL-terminated C strings for the duration of the syscall.
    let rc = unsafe { libc::mount(src_ptr, target.as_ptr(), fstype_ptr, flags, data_ptr) };
    check_zero(rc)
}

/// Unmount `target` with `flags` (e.g. `MNT_DETACH`).
#[allow(dead_code)]
pub(crate) fn umount2(target: &CStr, flags: libc::c_int) -> io::Result<()> {
    // SAFETY: `target` is a valid NUL-terminated C string.
    let rc = unsafe { libc::umount2(target.as_ptr(), flags) };
    check_zero(rc)
}

/// Atomically pivot the current mount namespace's root filesystem to `new_root`,
/// placing the previous root mount at `put_old`.
#[allow(dead_code)]
pub(crate) fn pivot_root(new_root: &CStr, put_old: &CStr) -> io::Result<()> {
    // SAFETY: `SYS_pivot_root` expects two valid NUL-terminated C path pointers,
    // both guaranteed live for the duration of the syscall.
    let rc = unsafe { libc::syscall(libc::SYS_pivot_root, new_root.as_ptr(), put_old.as_ptr()) };
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

/// Change the process's current working directory to `path`.
#[allow(dead_code)]
pub(crate) fn chdir(path: &CStr) -> io::Result<()> {
    // SAFETY: `path` is a valid NUL-terminated C string.
    let rc = unsafe { libc::chdir(path.as_ptr()) };
    check_zero(rc)
}

/// Create a device node at `path` with full `mode` (file type bits + permissions)
/// and kernel device number `(major, minor)`.
#[allow(dead_code)]
pub(crate) fn mknod_dev(
    path: &CStr,
    mode: libc::mode_t,
    major: u32,
    minor: u32,
) -> io::Result<()> {
    let rdev = libc::makedev(major, minor);
    // SAFETY: `path` is a valid NUL-terminated C string and `rdev` is a valid device number.
    let rc = unsafe { libc::mknod(path.as_ptr(), mode, rdev) };
    check_zero(rc)
}

/// Change owner and group of `path` (following symlinks).
pub(crate) fn chown_cstr(path: &CStr, uid: libc::uid_t, gid: libc::gid_t) -> io::Result<()> {
    // SAFETY: `path` is a valid NUL-terminated C string.
    let rc = unsafe { libc::chown(path.as_ptr(), uid, gid) };
    check_zero(rc)
}

/// Change owner and group of `path` without following a trailing symlink.
#[allow(dead_code)]
pub(crate) fn lchown_cstr(path: &CStr, uid: libc::uid_t, gid: libc::gid_t) -> io::Result<()> {
    // SAFETY: `path` is a valid NUL-terminated C string.
    let rc = unsafe { libc::lchown(path.as_ptr(), uid, gid) };
    check_zero(rc)
}

/// Change permission mode bits of `path`.
#[allow(dead_code)]
pub(crate) fn chmod_cstr(path: &CStr, mode: libc::mode_t) -> io::Result<()> {
    // SAFETY: `path` is a valid NUL-terminated C string.
    let rc = unsafe { libc::chmod(path.as_ptr(), mode) };
    check_zero(rc)
}

/// Read extended attribute `name` on `path` (without following symlinks) via two-pass
/// size query + bounded read (`<= 4096` bytes).
#[allow(dead_code)]
pub(crate) fn lgetxattr(path: &CStr, name: &CStr) -> io::Result<Vec<u8>> {
    // SAFETY: Passing NULL value buffer with size 0 queries the required attribute length;
    // `path` and `name` are valid NUL-terminated C strings.
    let len = unsafe { libc::lgetxattr(path.as_ptr(), name.as_ptr(), ptr::null_mut(), 0) };
    if len < 0 {
        return Err(io::Error::last_os_error());
    }
    if len == 0 {
        return Ok(Vec::new());
    }
    let size = len as usize;
    if size > MAX_XATTR_LEN {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("xattr size {size} exceeds bound {MAX_XATTR_LEN}"),
        ));
    }
    let mut buf = vec![0u8; size];
    // SAFETY: `buf` provides `buf.len()` writable bytes; `path` and `name` are valid C strings.
    let n = unsafe {
        libc::lgetxattr(
            path.as_ptr(),
            name.as_ptr(),
            buf.as_mut_ptr().cast::<libc::c_void>(),
            buf.len(),
        )
    };
    if n < 0 {
        return Err(io::Error::last_os_error());
    }
    buf.truncate((n as usize).min(buf.len()));
    Ok(buf)
}

/// Set extended attribute `name` to `value` on `path` (without following symlinks).
#[allow(dead_code)]
pub(crate) fn lsetxattr(path: &CStr, name: &CStr, value: &[u8]) -> io::Result<()> {
    // SAFETY: `path` and `name` are valid NUL-terminated C strings and `value` points to
    // `value.len()` readable bytes for the duration of the syscall.
    let rc = unsafe {
        libc::lsetxattr(
            path.as_ptr(),
            name.as_ptr(),
            value.as_ptr().cast::<libc::c_void>(),
            value.len(),
            0,
        )
    };
    check_zero(rc)
}

/// Query filesystem statistics for `path`.
#[allow(dead_code)]
pub(crate) fn statvfs(path: &CStr) -> io::Result<libc::statvfs> {
    let mut sv = MaybeUninit::<libc::statvfs>::uninit();
    // SAFETY: `path` is a valid NUL-terminated C string and `sv` points to writable
    // `libc::statvfs` storage initialized by the kernel on success.
    let rc = unsafe { libc::statvfs(path.as_ptr(), sv.as_mut_ptr()) };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `libc::statvfs` returned 0, guaranteeing `sv` is fully initialized.
    Ok(unsafe { sv.assume_init() })
}

/// Create directory `path` with permission `mode`.
#[allow(dead_code)]
pub(crate) fn mkdir_cstr(path: &CStr, mode: libc::mode_t) -> io::Result<()> {
    // SAFETY: `path` is a valid NUL-terminated C string.
    let rc = unsafe { libc::mkdir(path.as_ptr(), mode) };
    check_zero(rc)
}
