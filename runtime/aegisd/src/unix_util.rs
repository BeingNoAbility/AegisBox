//! Shared POSIX / Linux Unix-domain IPC, constant-time auth, volatile zeroize, wake-pipe,
//! and bounded process lifecycle helpers reused across `aegisd`.

use std::fs::{self, File};
use std::io::Write;
use std::os::unix::io::{FromRawFd, RawFd};
use std::path::Path;
use std::sync::atomic::Ordering;
use std::thread;
use std::time::Duration;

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
    let mut cred: libc::ucred = unsafe { std::mem::zeroed() };
    let mut len: libc::socklen_t = std::mem::size_of::<libc::ucred>() as _;
    let rc = unsafe {
        libc::getsockopt(
            sock_fd,
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            &mut cred as *mut libc::ucred as *mut libc::c_void,
            &mut len,
        )
    };
    if rc != 0 {
        return Err(format!(
            "getsockopt(SO_PEERCRED) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(cred)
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
    let cmsg_space = unsafe { libc::CMSG_SPACE(fds_bytes as u32) } as usize;
    let mut cmsg_buf = vec![0u8; cmsg_space];

    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf.as_mut_ptr() as *mut libc::c_void;
    msg.msg_controllen = cmsg_space as _;

    unsafe {
        let cmsg = libc::CMSG_FIRSTHDR(&msg);
        if cmsg.is_null() {
            return Err("CMSG_FIRSTHDR null".into());
        }
        (*cmsg).cmsg_level = libc::SOL_SOCKET;
        (*cmsg).cmsg_type = libc::SCM_RIGHTS;
        (*cmsg).cmsg_len = libc::CMSG_LEN(fds_bytes as u32) as _;
        std::ptr::copy_nonoverlapping(fds.as_ptr() as *const u8, libc::CMSG_DATA(cmsg), fds_bytes);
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
        iov_base: byte.as_mut_ptr() as *mut libc::c_void,
        iov_len: 1,
    };
    let fds_bytes = expected * std::mem::size_of::<RawFd>();
    let cmsg_space = unsafe { libc::CMSG_SPACE(fds_bytes as u32) } as usize;
    let mut cmsg_buf = vec![0u8; cmsg_space];

    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf.as_mut_ptr() as *mut libc::c_void;
    msg.msg_controllen = cmsg_space as _;

    let n = unsafe { libc::recvmsg(sock_fd, &mut msg, libc::MSG_CMSG_CLOEXEC) };
    if n <= 0 {
        return Err("recvmsg EOF or error".into());
    }

    // Collect EVERY FD delivered across all SCM_RIGHTS control messages so we never leak on error
    let mut collected: Vec<RawFd> = Vec::new();
    let base_hdr_len = unsafe { libc::CMSG_LEN(0) } as usize;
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
                            &mut fd as *mut RawFd as *mut u8,
                            std::mem::size_of::<RawFd>(),
                        );
                        collected.push(fd);
                    }
                }
            }
            cmsg = libc::CMSG_NXTHDR(&msg, cmsg);
        }
    }

    if (msg.msg_flags & libc::MSG_CTRUNC) != 0 {
        for fd in collected {
            if fd >= 0 {
                unsafe {
                    libc::close(fd);
                }
            }
        }
        return Err("SCM_RIGHTS control message truncated (MSG_CTRUNC)".into());
    }

    if collected.len() != expected || collected.iter().any(|&fd| fd < 0) {
        let got = collected.len();
        for fd in collected {
            if fd >= 0 {
                unsafe {
                    libc::close(fd);
                }
            }
        }
        return Err(format!(
            "SCM_RIGHTS fd count mismatch: expected {expected}, received {got}"
        ));
    }

    Ok(collected)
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
    let mut off = 0;
    while off < data.len() {
        let n = unsafe {
            libc::write(
                fd,
                data[off..].as_ptr() as *const libc::c_void,
                data.len() - off,
            )
        };
        if n < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return Err("write_all_fd failed".into());
        }
        if n == 0 {
            return Err("write_all_fd EOF".into());
        }
        off += n as usize;
    }
    Ok(())
}

/// Read a single `\n`-terminated line (capped at 64 KiB) from a raw FD.
pub fn read_line_fd(fd: RawFd) -> Result<String, String> {
    let mut out = Vec::new();
    let mut b = [0u8; 1];
    loop {
        let n = unsafe { libc::read(fd, b.as_mut_ptr() as *mut libc::c_void, 1) };
        if n < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return Err("read_line_fd error".into());
        }
        if n == 0 {
            return Err("read_line_fd EOF".into());
        }
        out.push(b[0]);
        if b[0] == b'\n' || out.len() > 65536 {
            break;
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
        let mut fds = [-1i32; 2];
        if unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
            return Err(format!(
                "pipe2 for WakePipe failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        Ok(Self {
            rd: unsafe { File::from_raw_fd(fds[0]) },
            wr: unsafe { File::from_raw_fd(fds[1]) },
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
    let mut b = [0u8; 64];
    loop {
        let n = unsafe { libc::read(fd, b.as_mut_ptr() as *mut libc::c_void, b.len()) };
        if n <= 0 {
            break;
        }
    }
}

/// Send `SIGTERM`, wait up to `wait_ms` for exit/reap, then escalate to `SIGKILL` and reap boundedly.
pub fn terminate_pid_bounded(pid: i32, wait_ms: u64) {
    if pid <= 1 {
        return;
    }
    unsafe {
        let _ = libc::kill(pid, libc::SIGTERM);
    }
    let steps = (wait_ms / 20).max(1);
    for _ in 0..steps {
        let mut st: libc::c_int = 0;
        let wr = unsafe { libc::waitpid(pid, &mut st, libc::WNOHANG) };
        if wr == pid {
            return;
        }
        if unsafe { libc::kill(pid, 0) } != 0
            && std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
        {
            return;
        }
        thread::sleep(Duration::from_millis(20));
    }
    unsafe {
        let _ = libc::kill(pid, libc::SIGKILL);
    }
    for _ in 0..10 {
        let mut st: libc::c_int = 0;
        let wr = unsafe { libc::waitpid(pid, &mut st, libc::WNOHANG) };
        if wr == pid {
            return;
        }
        if unsafe { libc::kill(pid, 0) } != 0
            && std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
        {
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
    let mut st: libc::c_int = 0;
    loop {
        let w = unsafe { libc::waitpid(pid, &mut st, 0) };
        if w < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
            continue;
        }
        break;
    }
}

/// Terminate an entire process group (`SIGTERM` -> 80ms -> `SIGKILL`) and non-blocking reap leader.
pub fn kill_process_group(pgid: i32) {
    if pgid <= 1 {
        return;
    }
    unsafe {
        let _ = libc::kill(-pgid, libc::SIGTERM);
    }
    thread::sleep(Duration::from_millis(80));
    unsafe {
        let _ = libc::kill(-pgid, libc::SIGKILL);
        let mut st: libc::c_int = 0;
        let _ = libc::waitpid(pgid, &mut st, libc::WNOHANG);
    }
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
        let rc = unsafe { libc::poll(&mut pfd, 1, 0) };
        assert_eq!(rc, 1);
        assert_ne!(pfd.revents & libc::POLLIN, 0);

        drain_pipe(rd.as_raw_fd());
        pfd.revents = 0;
        let rc2 = unsafe { libc::poll(&mut pfd, 1, 0) };
        assert_eq!(rc2, 0);

        let mut opt_wr = Some(wr);
        WakePipe::signal_and_close(&mut opt_wr);
        assert!(opt_wr.is_none());
        pfd.revents = 0;
        let rc3 = unsafe { libc::poll(&mut pfd, 1, 0) };
        assert_eq!(rc3, 1);
        assert_ne!(pfd.revents & (libc::POLLIN | libc::POLLHUP), 0);
    }

    #[test]
    fn scm_rights_roundtrip_and_peer_cred_over_socketpair() {
        let mut sp = [-1i32; 2];
        assert_eq!(
            unsafe {
                libc::socketpair(
                    libc::AF_UNIX,
                    libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
                    0,
                    sp.as_mut_ptr(),
                )
            },
            0
        );
        let my_uid = unsafe { libc::geteuid() };
        assert!(verify_peer_uid(sp[0], my_uid).is_ok());
        assert!(verify_peer_uid(sp[0], my_uid.wrapping_add(1)).is_err());

        // Pass two pipe FDs over SCM_RIGHTS and verify payload arrives cleanly
        let (p_rd, mut p_wr) = WakePipe::new().unwrap().into_parts();
        p_wr.write_all(b"hello_scm").unwrap();
        send_2_fds(sp[0], [p_rd.as_raw_fd(), p_wr.as_raw_fd()]).unwrap();
        let (r0, r1) = recv_2_fds(sp[1]).unwrap();
        let mut r0_file = unsafe { File::from_raw_fd(r0) };
        let r1_file = unsafe { File::from_raw_fd(r1) };
        let mut buf = [0u8; 9];
        r0_file.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, b"hello_scm");
        drop(r0_file);
        drop(r1_file);

        // Single FD send/recv
        send_single_fd(sp[0], p_rd.as_raw_fd()).unwrap();
        let single = recv_single_fd(sp[1]).unwrap();
        assert!(single >= 0);
        unsafe {
            libc::close(single);
            libc::close(sp[0]);
            libc::close(sp[1]);
        }
    }

    #[test]
    fn write_all_fd_and_read_line_fd_roundtrip() {
        let mut p = [-1i32; 2];
        assert_eq!(unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) }, 0);
        write_all_fd(p[1], b"first line\nsecond line\n").unwrap();
        assert_eq!(read_line_fd(p[0]).unwrap(), "first line\n");
        assert_eq!(read_line_fd(p[0]).unwrap(), "second line\n");
        unsafe {
            libc::close(p[1]);
            libc::close(p[0]);
        }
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
