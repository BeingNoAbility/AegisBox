//! Pure-`libc` file-descriptor, pipe/socketpair, `fcntl`, I/O, and integer `ioctl` primitives.

use std::ffi::CStr;
use std::io;
use std::mem::MaybeUninit;
use std::os::unix::io::{AsRawFd, BorrowedFd, FromRawFd, OwnedFd, RawFd};

#[inline]
fn check_zero(rc: libc::c_int) -> io::Result<()> {
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

/// Open `path` with `flags | O_CLOEXEC` and creation `mode`.
#[allow(dead_code)]
pub(crate) fn open_cloexec(
    path: &CStr,
    flags: libc::c_int,
    mode: libc::mode_t,
) -> io::Result<OwnedFd> {
    open_raw(path, flags | libc::O_CLOEXEC, mode)
}

/// Open `path` with caller-controlled `flags` (e.g. without `O_CLOEXEC` for inheritable FDs).
#[allow(dead_code)]
pub(crate) fn open_raw(
    path: &CStr,
    flags: libc::c_int,
    mode: libc::mode_t,
) -> io::Result<OwnedFd> {
    // SAFETY: `path` is a valid NUL-terminated C string; `mode` is promoted to `c_uint` for
    // the variadic `open` ABI and ignored by the kernel unless `O_CREAT`/`O_TMPFILE` is set.
    let fd = unsafe { libc::open(path.as_ptr(), flags, mode as libc::c_uint) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `libc::open` succeeded and returned a newly created, exclusively owned FD.
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}

/// Open `name` relative to `dirfd` with `flags | O_CLOEXEC` and creation `mode`.
#[allow(dead_code)]
pub(crate) fn openat_cloexec(
    dirfd: BorrowedFd<'_>,
    name: &CStr,
    flags: libc::c_int,
    mode: libc::mode_t,
) -> io::Result<OwnedFd> {
    // SAFETY: `dirfd` is a valid borrowed directory FD, `name` is a valid NUL-terminated C string,
    // and `mode` is promoted to `c_uint` for the variadic `openat` ABI.
    let fd = unsafe {
        libc::openat(
            dirfd.as_raw_fd(),
            name.as_ptr(),
            flags | libc::O_CLOEXEC,
            mode as libc::c_uint,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `libc::openat` succeeded and returned a newly created, exclusively owned FD.
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}

/// Query metadata (`struct stat`) of an open file descriptor.
#[allow(dead_code)]
pub(crate) fn fstat(fd: BorrowedFd<'_>) -> io::Result<libc::stat> {
    let mut st = MaybeUninit::<libc::stat>::uninit();
    // SAFETY: `fd` is a valid borrowed FD and `st` points to writable `libc::stat` storage.
    let rc = unsafe { libc::fstat(fd.as_raw_fd(), st.as_mut_ptr()) };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `libc::fstat` returned 0, guaranteeing `st` is fully initialized.
    Ok(unsafe { st.assume_init() })
}

/// Query metadata of `name` relative to `dirfd` with `AT_SYMLINK_NOFOLLOW`.
#[allow(dead_code)]
pub(crate) fn fstatat_nofollow(dirfd: BorrowedFd<'_>, name: &CStr) -> io::Result<libc::stat> {
    let mut st = MaybeUninit::<libc::stat>::uninit();
    // SAFETY: `dirfd` is a valid borrowed FD, `name` is a valid NUL-terminated C string,
    // and `st` points to writable `libc::stat` storage.
    let rc = unsafe {
        libc::fstatat(
            dirfd.as_raw_fd(),
            name.as_ptr(),
            st.as_mut_ptr(),
            libc::AT_SYMLINK_NOFOLLOW,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `libc::fstatat` returned 0, guaranteeing `st` is fully initialized.
    Ok(unsafe { st.assume_init() })
}

/// Change permission mode bits of an open file descriptor.
#[allow(dead_code)]
pub(crate) fn fchmod(fd: BorrowedFd<'_>, mode: libc::mode_t) -> io::Result<()> {
    // SAFETY: `fd` is a valid borrowed FD.
    let rc = unsafe { libc::fchmod(fd.as_raw_fd(), mode) };
    check_zero(rc)
}

/// Change owner and group of an open file descriptor.
#[allow(dead_code)]
pub(crate) fn fchown(
    fd: BorrowedFd<'_>,
    uid: libc::uid_t,
    gid: libc::gid_t,
) -> io::Result<()> {
    // SAFETY: `fd` is a valid borrowed FD.
    let rc = unsafe { libc::fchown(fd.as_raw_fd(), uid, gid) };
    check_zero(rc)
}

/// Create a `pipe2` pair `(read_end, write_end)` with `O_CLOEXEC` set atomically.
#[allow(dead_code)]
pub(crate) fn pipe2_cloexec() -> io::Result<(OwnedFd, OwnedFd)> {
    let mut fds = [-1 as libc::c_int; 2];
    // SAFETY: `fds` points to 2 writable `c_int` slots populated by the kernel on success.
    let rc = unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `pipe2` returned 0, so `fds[0]` and `fds[1]` are distinct, newly owned FDs.
    Ok(unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) })
}

/// Create an `AF_UNIX` socketpair with `sock_type | SOCK_CLOEXEC`.
#[allow(dead_code)]
pub(crate) fn socketpair_unix_cloexec(
    sock_type: libc::c_int,
) -> io::Result<(OwnedFd, OwnedFd)> {
    let mut fds = [-1 as libc::c_int; 2];
    // SAFETY: `fds` points to 2 writable `c_int` slots populated by the kernel on success.
    let rc = unsafe {
        libc::socketpair(
            libc::AF_UNIX,
            sock_type | libc::SOCK_CLOEXEC,
            0,
            fds.as_mut_ptr(),
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `socketpair` returned 0, so `fds[0]` and `fds[1]` are distinct, newly owned FDs.
    Ok(unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) })
}

/// Duplicate `oldfd` onto `newfd` (retrying `EINTR`), primarily for post-fork stdio setup.
#[allow(dead_code)]
pub(crate) fn dup2_raw(oldfd: RawFd, newfd: RawFd) -> io::Result<()> {
    loop {
        // SAFETY: `dup2` operates strictly on OS descriptor integers; invalid FDs yield `EBADF`.
        let rc = unsafe { libc::dup2(oldfd, newfd) };
        if rc >= 0 {
            return Ok(());
        }
        let err = io::Error::last_os_error();
        if err.kind() != io::ErrorKind::Interrupted {
            return Err(err);
        }
    }
}

/// Set `O_NONBLOCK` on `fd` via `F_GETFL` + `F_SETFL`.
#[allow(dead_code)]
pub(crate) fn fcntl_set_nonblocking(fd: BorrowedFd<'_>) -> io::Result<()> {
    // SAFETY: `fd` is a valid borrowed FD; `F_GETFL` takes no extra argument.
    let flags = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_GETFL) };
    if flags < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `fd` is a valid borrowed FD and `flags | O_NONBLOCK` is a valid `c_int` flag mask.
    let rc = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

/// Clear `FD_CLOEXEC` on `fd` via `F_GETFD` + `F_SETFD` so it survives `execve`.
#[allow(dead_code)]
pub(crate) fn fcntl_clear_cloexec(fd: BorrowedFd<'_>) -> io::Result<()> {
    // SAFETY: `fd` is a valid borrowed FD; `F_GETFD` takes no extra argument.
    let flags = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_GETFD) };
    if flags < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `fd` is a valid borrowed FD and `flags & !FD_CLOEXEC` is a valid `c_int` flag mask.
    let rc = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_SETFD, flags & !libc::FD_CLOEXEC) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

/// Perform a single `read(2)` from `fd` into `buf`.
#[allow(dead_code)]
pub(crate) fn read_fd(fd: BorrowedFd<'_>, buf: &mut [u8]) -> io::Result<usize> {
    // SAFETY: `fd` is a valid borrowed FD and `buf` provides `buf.len()` writable bytes.
    let n = unsafe {
        libc::read(
            fd.as_raw_fd(),
            buf.as_mut_ptr().cast::<libc::c_void>(),
            buf.len(),
        )
    };
    if n < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(n as usize)
    }
}

/// Perform a single `write(2)` of `buf` to `fd`.
#[allow(dead_code)]
pub(crate) fn write_fd(fd: BorrowedFd<'_>, buf: &[u8]) -> io::Result<usize> {
    // SAFETY: `fd` is a valid borrowed FD and `buf` provides `buf.len()` readable bytes.
    let n = unsafe {
        libc::write(
            fd.as_raw_fd(),
            buf.as_ptr().cast::<libc::c_void>(),
            buf.len(),
        )
    };
    if n < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(n as usize)
    }
}

/// Write all bytes in `buf` to `fd`, retrying `EINTR` and handling short writes.
#[allow(dead_code)]
pub(crate) fn write_all_fd(fd: BorrowedFd<'_>, mut buf: &[u8]) -> io::Result<()> {
    while !buf.is_empty() {
        match write_fd(fd, buf) {
            Ok(0) => return Err(io::Error::from(io::ErrorKind::WriteZero)),
            Ok(n) => buf = &buf[n..],
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(err),
        }
    }
    Ok(())
}

/// Execute an integer/no-arg `ioctl(2)` (e.g. `LOOP_CTL_GET_FREE`, `LOOP_SET_FD`, `TIOCSCTTY`).
/// Android Bionic defines `ioctl`'s request parameter as `libc::c_int`.
#[allow(dead_code)]
pub(crate) fn ioctl_u64(
    fd: BorrowedFd<'_>,
    req: libc::c_int,
    arg: libc::c_ulong,
) -> io::Result<libc::c_int> {
    // SAFETY: `fd` is a valid borrowed FD; callers only invoke this helper with integer-value or
    // no-argument `req` codes (never pointer-dereferencing ioctls).
    let rc = unsafe { libc::ioctl(fd.as_raw_fd(), req, arg) };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(rc)
    }
}
