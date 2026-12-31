//! Shared POSIX / Linux Unix-domain IPC, constant-time auth, volatile zeroize, wake-pipe,
//! and bounded process lifecycle helpers reused across `aegisd`.

use std::fs::{self, File};
use std::io::Write;
use std::mem::MaybeUninit;
use std::os::unix::io::{AsFd, BorrowedFd, FromRawFd, IntoRawFd, OwnedFd, RawFd};
use std::path::Path;
use std::sync::atomic::Ordering;
use std::thread;
use std::time::Duration;

// Guarantee `Vec<usize>` backing storage satisfies `libc::cmsghdr` alignment on all targets.
const _: () = assert!(std::mem::align_of::<usize>() >= std::mem::align_of::<libc::cmsghdr>());

/// Constant-time byte slice comparison (prevents timing side-channels on 256-bit tokens).
pub fn constant_time_eq_bytes(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Constant-time UTF-8 string comparison.
pub fn constant_time_eq(a: &str, b: &str) -> bool {
    constant_time_eq_bytes(a.as_bytes(), b.as_bytes())
}

/// Volatile-overwrite a byte slice in RAM before drop (`PR_SET_DUMPABLE=0` defense-in-depth).
pub fn volatile_zeroize_bytes(buf: &mut [u8]) {
    for b in buf.iter_mut() {
        // SAFETY: `b` is an exclusive `&mut u8` reference to valid writable memory inside `buf`.
        unsafe {
            std::ptr::write_volatile(b, 0u8);
        }
    }
    std::sync::atomic::compiler_fence(Ordering::SeqCst);
}

/// Volatile-overwrite every byte of a secret `String` in RAM and clear it.
pub fn zeroize_string(s: &mut String) {
    // SAFETY: Overwriting UTF-8 bytes with 0x00 leaves valid UTF-8 (all NULs) before clear().
    let bytes = unsafe { s.as_bytes_mut() };
    volatile_zeroize_bytes(bytes);
    s.clear();
}

/// Query `SO_PEERCRED` credentials `(pid, uid, gid)` on a connected `AF_UNIX` socket FD.
pub fn get_peer_cred(sock_fd: RawFd) -> Result<libc::ucred, String> {
    let mut cred = MaybeUninit::<libc::ucred>::zeroed();
    let mut len: libc::socklen_t = std::mem::size_of::<libc::ucred>() as _;
    // SAFETY: `cred` points to writable `libc::ucred` storage of size `len`; `getsockopt(SO_PEERCRED)`
    // populates it when returning 0 (invalid `sock_fd` yields `-EBADF`).
    let rc = unsafe {
        libc::getsockopt(
            sock_fd,
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            cred.as_mut_ptr().cast::<libc::c_void>(),
            &mut len,
        )
    };
    if rc != 0 {
        return Err(format!(
            "getsockopt(SO_PEERCRED) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: `cred` was zero-initialized before the call and populated by `getsockopt` on success.
    Ok(unsafe { cred.assume_init() })
}

/// Verify `SO_PEERCRED.uid == expected_uid` on a connected `AF_UNIX` socket FD.
pub fn verify_peer_uid(sock_fd: RawFd, expected_uid: u32) -> Result<(), String> {
    let cred = get_peer_cred(sock_fd)?;
    if cred.uid != expected_uid {
        return Err(format!(
            "peer uid {} != expected uid {}",
            cred.uid, expected_uid
        ));
    }
    Ok(())
}

/// Send `fds` over an `AF_UNIX` stream socket via `SCM_RIGHTS` with a short non-empty `payload`.
pub fn send_fds_raw(sock_fd: RawFd, fds: &[RawFd], payload: &[u8]) -> Result<(), String> {
    let mut iov = libc::iovec {
        iov_base: payload.as_ptr() as *mut libc::c_void,
        iov_len: payload.len(),
    };
    let fds_bytes = std::mem::size_of_val(fds);
    let fds_bytes_u32 =
        u32::try_from(fds_bytes).map_err(|_| "SCM_RIGHTS payload too large".to_string())?;
    // SAFETY: `CMSG_SPACE` is a pure size calculation for a control message of `fds_bytes_u32` bytes.
    let cmsg_space = unsafe { libc::CMSG_SPACE(fds_bytes_u32) } as usize;
    let mut cmsg_buf = vec![0usize; cmsg_space.div_ceil(std::mem::size_of::<usize>())];

    // SAFETY: `libc::msghdr` is a plain C struct of pointers/integers where all-zeroes is valid.
    let mut msg: libc::msghdr = unsafe { MaybeUninit::zeroed().assume_init() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf.as_mut_ptr().cast::<libc::c_void>();
    msg.msg_controllen = cmsg_space as _;

    // SAFETY: `cmsg_buf` is `Vec<usize>` (statically proven >= `align_of::<libc::cmsghdr>()`)
    // with byte capacity >= `cmsg_space`, so `CMSG_FIRSTHDR` returns a properly aligned header
    // inside `cmsg_buf`, `CMSG_DATA` provides `fds_bytes` writable bytes disjoint from `fds`,
    // and `msg`/`iov`/`cmsg_buf`/`payload` remain live for the duration of `sendmsg`.
    unsafe {
        let cmsg = libc::CMSG_FIRSTHDR(&msg);
        if cmsg.is_null() {
            return Err("CMSG_FIRSTHDR null".into());
        }
        (*cmsg).cmsg_level = libc::SOL_SOCKET;
        (*cmsg).cmsg_type = libc::SCM_RIGHTS;
        (*cmsg).cmsg_len = libc::CMSG_LEN(fds_bytes_u32) as _;
        if fds_bytes > 0 {
            std::ptr::copy_nonoverlapping(
                fds.as_ptr().cast::<u8>(),
                libc::CMSG_DATA(cmsg),
                fds_bytes,
            );
        }
        if libc::sendmsg(sock_fd, &msg, 0) < 0 {
            return Err(format!(
                "sendmsg failed: {}",
                std::io::Error::last_os_error()
            ));
        }
    }
    Ok(())
}

pub fn send_single_fd(sock_fd: RawFd, fd: RawFd) -> Result<(), String> {
    send_fds_raw(sock_fd, &[fd], b"F")
}

pub fn send_2_fds(sock_fd: RawFd, fds: [RawFd; 2]) -> Result<(), String> {
    send_fds_raw(sock_fd, &fds, b"P")
}

/// Receive exactly `expected` FDs over an `AF_UNIX` stream socket via `SCM_RIGHTS` (`MSG_CMSG_CLOEXEC`).
/// Closes all received FDs on count mismatch or `MSG_CTRUNC` so FDs never leak.
pub fn recv_fds_raw(sock_fd: RawFd, expected: usize) -> Result<Vec<RawFd>, String> {
    let mut byte = [0u8; 1];
    let mut iov = libc::iovec {
        iov_base: byte.as_mut_ptr().cast::<libc::c_void>(),
        iov_len: 1,
    };
    let fds_bytes = expected
        .checked_mul(std::mem::size_of::<RawFd>())
        .and_then(|n| u32::try_from(n).ok())
        .ok_or_else(|| "SCM_RIGHTS expected count overflow".to_string())?;
    // SAFETY: `CMSG_SPACE` is a pure size calculation for a control message of `fds_bytes` bytes.
    let cmsg_space = unsafe { libc::CMSG_SPACE(fds_bytes) } as usize;
    let mut cmsg_buf = vec![0usize; cmsg_space.div_ceil(std::mem::size_of::<usize>())];

    // SAFETY: `libc::msghdr` is a plain C struct of pointers/integers where all-zeroes is valid.
    let mut msg: libc::msghdr = unsafe { MaybeUninit::zeroed().assume_init() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf.as_mut_ptr().cast::<libc::c_void>();
    msg.msg_controllen = cmsg_space as _;

    // SAFETY: `msg` points to live writable `byte` and `cmsg_buf` buffers of matching lengths.
    let n = unsafe { libc::recvmsg(sock_fd, &mut msg, libc::MSG_CMSG_CLOEXEC) };
    if n <= 0 {
        return Err("recvmsg EOF or error".into());
    }

    // Collect EVERY FD delivered across all SCM_RIGHTS control messages as `OwnedFd` so any
    // early error (`MSG_CTRUNC` or count mismatch) closes every descriptor automatically.
    let mut collected: Vec<OwnedFd> = Vec::new();
    let mut has_invalid_fd = false;
    // SAFETY: `CMSG_LEN(0)` is a pure header-size calculation.
    let base_hdr_len = unsafe { libc::CMSG_LEN(0) } as usize;
    // SAFETY: `cmsg_buf` is `Vec<usize>` (aligned >= `align_of::<libc::cmsghdr>()`), and the
    // kernel bounded `msg.msg_controllen <= cmsg_space`. Each `CMSG_FIRSTHDR`/`CMSG_NXTHDR`
    // step stays within the received control buffer; `copy_nonoverlapping` safely reads each
    // kernel-supplied `RawFd` without alignment assumptions.
    unsafe {
        let mut cmsg = libc::CMSG_FIRSTHDR(&msg);
        while !cmsg.is_null() {
            if (*cmsg).cmsg_level == libc::SOL_SOCKET && (*cmsg).cmsg_type == libc::SCM_RIGHTS {
                let clen = (*cmsg).cmsg_len as usize;
                if clen >= base_hdr_len {
                    let data_bytes = clen - base_hdr_len;
                    let count = data_bytes / std::mem::size_of::<RawFd>();
                    let data_ptr = libc::CMSG_DATA(cmsg);
                    for i in 0..count {
                        let mut fd: RawFd = -1;
                        std::ptr::copy_nonoverlapping(
                            data_ptr.add(i * std::mem::size_of::<RawFd>()),
                            (&mut fd as *mut RawFd).cast::<u8>(),
                            std::mem::size_of::<RawFd>(),
                        );
                        if fd >= 0 {
                            // Newly received from the kernel via SCM_RIGHTS; exclusively owned here.
                            collected.push(OwnedFd::from_raw_fd(fd));
                        } else {
                            has_invalid_fd = true;
                        }
                    }
                }
            }
            cmsg = libc::CMSG_NXTHDR(&msg, cmsg);
        }
    }

    if (msg.msg_flags & libc::MSG_CTRUNC) != 0 {
        return Err("SCM_RIGHTS control message truncated (MSG_CTRUNC)".into());
    }

    if has_invalid_fd || collected.len() != expected {
        return Err(format!(
            "SCM_RIGHTS fd count mismatch: expected {expected}, received {}",
            collected.len()
        ));
    }

    Ok(collected.into_iter().map(IntoRawFd::into_raw_fd).collect())
}

pub fn recv_single_fd(sock_fd: RawFd) -> Result<RawFd, String> {
    Ok(recv_fds_raw(sock_fd, 1)?[0])
}

pub fn recv_2_fds(sock_fd: RawFd) -> Result<(RawFd, RawFd), String> {
    let v = recv_fds_raw(sock_fd, 2)?;
    Ok((v[0], v[1]))
}

pub fn recv_3_fds(sock_fd: RawFd) -> Result<[RawFd; 3], String> {
    let v = recv_fds_raw(sock_fd, 3)?;
    Ok([v[0], v[1], v[2]])
}

/// Write an entire slice to a raw FD (retrying `EINTR`).
pub fn write_all_fd(fd: RawFd, data: &[u8]) -> Result<(), String> {
    if fd < 0 {
        return Err("write_all_fd failed".into());
    }
    // SAFETY: Caller passes a valid open descriptor for the duration of this write.
    let bfd = unsafe { BorrowedFd::borrow_raw(fd) };
    crate::sys::write_all_fd(bfd, data).map_err(|err| {
        if err.kind() == std::io::ErrorKind::WriteZero {
            "write_all_fd EOF".into()
        } else {
            "write_all_fd failed".into()
        }
    })
}

/// Read a single `\n`-terminated line (capped at 64 KiB) from a raw FD.
pub fn read_line_fd(fd: RawFd) -> Result<String, String> {
    if fd < 0 {
        return Err("read_line_fd error".into());
    }
    // SAFETY: Caller passes a valid open descriptor for the duration of this read.
    let bfd = unsafe { BorrowedFd::borrow_raw(fd) };
    let mut out = Vec::new();
    let mut b = [0u8; 1];
    loop {
        match crate::sys::read_fd(bfd, &mut b) {
            Ok(0) => return Err("read_line_fd EOF".into()),
            Ok(_) => {
                out.push(b[0]);
                if b[0] == b'\n' || out.len() > 65536 {
                    break;
                }
            }
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return Err("read_line_fd error".into()),
        }
    }
    Ok(String::from_utf8_lossy(&out).into_owned())
}

/// Non-blocking `O_CLOEXEC` pipe pair used to wake blocking `poll(-1)` loops cleanly with zero idle wakeups.
pub struct WakePipe {
    rd: File,
    wr: File,
}

impl WakePipe {
    pub fn new() -> Result<Self, String> {
        let (rd, wr) =
            crate::sys::pipe2_cloexec().map_err(|e| format!("pipe2 for WakePipe failed: {e}"))?;
        crate::sys::fcntl_set_nonblocking(rd.as_fd())
            .map_err(|e| format!("set WakePipe rd nonblocking failed: {e}"))?;
        crate::sys::fcntl_set_nonblocking(wr.as_fd())
            .map_err(|e| format!("set WakePipe wr nonblocking failed: {e}"))?;
        Ok(Self {
            rd: File::from(rd),
            wr: File::from(wr),
        })
    }

    pub fn into_parts(self) -> (File, File) {
        (self.rd, self.wr)
    }

    /// Write a wake byte and drop the write end so every `poll()` watching the read end wakes immediately.
    pub fn signal_and_close(wr_slot: &mut Option<File>) {
        if let Some(mut wr) = wr_slot.take() {
            let _ = wr.write_all(b"S");
            drop(wr);
        }
    }
}

/// Drain all pending bytes from a non-blocking pipe read FD.
pub fn drain_pipe(fd: RawFd) {
    if fd < 0 {
        return;
    }
    // SAFETY: Caller passes a valid open non-blocking pipe read descriptor.
    let bfd = unsafe { BorrowedFd::borrow_raw(fd) };
    let mut b = [0u8; 64];
    while matches!(crate::sys::read_fd(bfd, &mut b), Ok(n) if n > 0) {}
}

/// Send `SIGTERM`, wait up to `wait_ms` for exit/reap, then escalate to `SIGKILL` and reap boundedly.
pub fn terminate_pid_bounded(pid: i32, wait_ms: u64) {
    if pid <= 1 {
        return;
    }
    let _ = crate::sys::kill(pid, libc::SIGTERM);
    let steps = (wait_ms / 20).max(1);
    for _ in 0..steps {
        if matches!(crate::sys::waitpid_status(pid, libc::WNOHANG), Ok((wp, _)) if wp == pid) {
            return;
        }
        if matches!(crate::sys::kill(pid, 0), Err(e) if e.raw_os_error() == Some(libc::ESRCH)) {
            return;
        }
        thread::sleep(Duration::from_millis(20));
    }
    let _ = crate::sys::kill(pid, libc::SIGKILL);
    for _ in 0..10 {
        if matches!(crate::sys::waitpid_status(pid, libc::WNOHANG), Ok((wp, _)) if wp == pid) {
            return;
        }
        if matches!(crate::sys::kill(pid, 0), Err(e) if e.raw_os_error() == Some(libc::ESRCH)) {
            return;
        }
        thread::sleep(Duration::from_millis(20));
    }
}

/// Blocking `waitpid(pid, 0)` retrying `EINTR`.
pub fn reap_pid_blocking(pid: i32) {
    if pid <= 1 {
        return;
    }
    loop {
        match crate::sys::waitpid_status(pid, 0) {
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            _ => break,
        }
    }
}

/// Terminate an entire process group (`SIGTERM` -> 80ms -> `SIGKILL`) and non-blocking reap leader.
pub fn kill_process_group(pgid: i32) {
    if pgid <= 1 {
        return;
    }
    let _ = crate::sys::kill(-pgid, libc::SIGTERM);
    thread::sleep(Duration::from_millis(80));
    let _ = crate::sys::kill(-pgid, libc::SIGKILL);
    let _ = crate::sys::waitpid_status(pgid, libc::WNOHANG);
}

/// Remove a child entry under `parent_dir` without following symlinks (unlinks symlink itself if symlink).
pub fn remove_non_symlink_subdir(parent_dir: &str, name: &str) {
    if parent_dir.is_empty() || name.is_empty() || name.contains('/') || name == "." || name == ".."
    {
        return;
    }
    let path = Path::new(parent_dir).join(name);
    if let Ok(meta) = fs::symlink_metadata(&path) {
        if meta.file_type().is_symlink() {
            let _ = fs::remove_file(&path);
        } else if meta.is_dir() {
            let _ = fs::remove_dir_all(&path);
        } else {
            let _ = fs::remove_file(&path);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;
    use std::os::unix::io::AsRawFd;

    #[test]
    fn constant_time_eq_and_volatile_zeroize_work_correctly() {
        assert!(constant_time_eq("abc123", "abc123"));
        assert!(!constant_time_eq("abc123", "abc124"));
        assert!(!constant_time_eq("abc123", "abc12"));
        assert!(constant_time_eq("", ""));
        assert!(constant_time_eq_bytes(b"\x00\xff", b"\x00\xff"));
        assert!(!constant_time_eq_bytes(b"\x00\xff", b"\x00\xfe"));

        let mut raw = *b"TOP_SECRET_KEY_MATERIAL";
        volatile_zeroize_bytes(&mut raw);
        assert_eq!(raw, [0u8; 23]);

        let mut s = String::from("Bearer supersecret");
        zeroize_string(&mut s);
        assert!(s.is_empty());
    }

    #[test]
    fn wake_pipe_signals_and_drains_cleanly() {
        let wp = WakePipe::new().unwrap();
        let (rd, mut wr) = wp.into_parts();
        wr.write_all(b"XYZ").unwrap();

        let mut pfd = libc::pollfd {
            fd: rd.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid stack `pollfd` referencing live `rd`.
        let rc = unsafe { libc::poll(&mut pfd, 1, 0) };
        assert_eq!(rc, 1);
        assert_ne!(pfd.revents & libc::POLLIN, 0);

        drain_pipe(rd.as_raw_fd());
        pfd.revents = 0;
        // SAFETY: `pfd` is a valid stack `pollfd` referencing live `rd`.
        let rc2 = unsafe { libc::poll(&mut pfd, 1, 0) };
        assert_eq!(rc2, 0);

        let mut opt_wr = Some(wr);
        WakePipe::signal_and_close(&mut opt_wr);
        assert!(opt_wr.is_none());
        pfd.revents = 0;
        // SAFETY: `pfd` is a valid stack `pollfd` referencing live `rd`.
        let rc3 = unsafe { libc::poll(&mut pfd, 1, 0) };
        assert_eq!(rc3, 1);
        assert_ne!(pfd.revents & (libc::POLLIN | libc::POLLHUP), 0);
    }

    #[test]
    fn scm_rights_roundtrip_and_peer_cred_over_socketpair() {
        let (sp0, sp1) = crate::sys::socketpair_unix_cloexec(libc::SOCK_STREAM).unwrap();
        // SAFETY: `geteuid(2)` takes no arguments and always succeeds.
        let my_uid = unsafe { libc::geteuid() };
        assert!(verify_peer_uid(sp0.as_raw_fd(), my_uid).is_ok());
        assert!(verify_peer_uid(sp0.as_raw_fd(), my_uid.wrapping_add(1)).is_err());

        // Pass two pipe FDs over SCM_RIGHTS and verify payload arrives cleanly
        let (p_rd, mut p_wr) = WakePipe::new().unwrap().into_parts();
        p_wr.write_all(b"hello_scm").unwrap();
        send_2_fds(sp0.as_raw_fd(), [p_rd.as_raw_fd(), p_wr.as_raw_fd()]).unwrap();
        let (r0, r1) = recv_2_fds(sp1.as_raw_fd()).unwrap();
        // SAFETY: `r0` and `r1` are newly received owned FDs returned by `recv_2_fds`.
        let mut r0_file = unsafe { File::from_raw_fd(r0) };
        // SAFETY: `r1` is a distinct newly received owned FD returned by `recv_2_fds`.
        let r1_file = unsafe { File::from_raw_fd(r1) };
        let mut buf = [0u8; 9];
        r0_file.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, b"hello_scm");
        drop(r0_file);
        drop(r1_file);

        // Single FD send/recv
        send_single_fd(sp0.as_raw_fd(), p_rd.as_raw_fd()).unwrap();
        let single = recv_single_fd(sp1.as_raw_fd()).unwrap();
        assert!(single >= 0);
        // SAFETY: `single` is a newly received owned FD returned by `recv_single_fd`.
        let _single_owned = unsafe { OwnedFd::from_raw_fd(single) };
    }

    #[test]
    fn write_all_fd_and_read_line_fd_roundtrip() {
        let (p_rd, p_wr) = crate::sys::pipe2_cloexec().unwrap();
        write_all_fd(p_wr.as_raw_fd(), b"first line\nsecond line\n").unwrap();
        assert_eq!(read_line_fd(p_rd.as_raw_fd()).unwrap(), "first line\n");
        assert_eq!(read_line_fd(p_rd.as_raw_fd()).unwrap(), "second line\n");
    }

    #[test]
    fn remove_non_symlink_subdir_does_not_follow_symlinks() {
        let base = std::env::temp_dir().join(format!("aegis_rm_sub_{}", std::process::id()));
        let victim = base.join("victim");
        let work = base.join("work");
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&victim).unwrap();
        fs::create_dir_all(&work).unwrap();
        fs::write(victim.join("keep.txt"), b"safe").unwrap();
        std::os::unix::fs::symlink(&victim, work.join("linkdir")).unwrap();

        remove_non_symlink_subdir(&work.to_string_lossy(), "linkdir");
        assert!(!work.join("linkdir").exists());
        assert!(victim.join("keep.txt").exists(), "symlink target must remain intact!");

        // Rejects traversal names cleanly
        remove_non_symlink_subdir(&work.to_string_lossy(), "../victim");
        assert!(victim.join("keep.txt").exists());
        let _ = fs::remove_dir_all(&base);
    }
}
