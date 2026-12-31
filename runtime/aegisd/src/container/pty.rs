//! Interactive container PTY allocation inside private `devpts` and reverse-connected binary pump.

use aegis_proto::{PTY_MSG_DATA, PTY_MSG_EXIT, PTY_MSG_RESET_TTY, PTY_MSG_RESIZE};
use std::ffi::CString;
use std::fs;
use std::io::{Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;

use crate::sys::{
    fchmod, fchown, ioctl_u64, lock_or_recover, open_cloexec, pipe2_cloexec, read_fd,
    socketpair_unix_cloexec, to_cstr, waitpid_status, write_all_fd,
};
use crate::unix_util::{recv_2_fds, send_2_fds, verify_peer_uid};

use super::mounts::enter_ns;
use super::{ContainerRuntime, SpawnHandle};

impl ContainerRuntime {
    /// Open an interactive PTY inside container `id` and reverse-connect to App's `pty_socket_path`.
    pub fn open_pty(
        self: &Arc<Self>,
        id: u32,
        pty_socket_path: String,
        cols: u16,
        rows: u16,
        shell: Option<String>,
    ) -> Result<(), String> {
        let (leader_pid, lane_a_uid, is_oci, oci_target_uid) = {
            let guard = lock_or_recover(&self.instances);
            let inst = guard
                .get(&id)
                .ok_or_else(|| format!("instance {id} is not running"))?;
            (
                inst.leader_pid,
                inst.lane_a_uid,
                inst.is_oci,
                inst.oci_target_uid,
            )
        };

        let mut sock = UnixStream::connect(&pty_socket_path)
            .map_err(|e| format!("reverse-connect pty socket {pty_socket_path} failed: {e}"))?;
        verify_peer_uid(sock.as_raw_fd(), self.expected_app_uid)?;

        let pty_uid = if is_oci && oci_target_uid != 0 {
            oci_target_uid
        } else {
            lane_a_uid
        };
        let (master_raw, slave_raw) =
            allocate_container_pty(leader_pid, pty_uid, 0o620, cols, rows)?;
        // SAFETY: `allocate_container_pty` returns two distinct, freshly received, exclusively
        // owned PTY descriptors via `SCM_RIGHTS`.
        let (master_fd, slave_fd) =
            unsafe { (OwnedFd::from_raw_fd(master_raw), OwnedFd::from_raw_fd(slave_raw)) };

        let sh = shell
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| probe_default_shell(leader_pid, is_oci));
        let argv = if is_oci {
            vec![sh]
        } else {
            vec![sh, "-l".into()]
        };
        let env = vec!["TERM=xterm-256color".into(), "COLORTERM=truecolor".into()];

        let slave_raw_fd = slave_fd.as_raw_fd();
        let child_handle = self.spawn_in_container(
            id,
            false,
            &argv,
            if is_oci { "/" } else { "/home/aegis" },
            &env,
            [slave_raw_fd, slave_raw_fd, slave_raw_fd],
            true,
        )?;
        drop(slave_fd);

        let _ = thread::Builder::new()
            .name(format!("pty-ct-{id}"))
            .spawn(move || {
                pump_pty_session(master_fd, &mut sock, child_handle);
            });

        Ok(())
    }
}

/// Allocate a PTY pair inside container's private devpts via short-lived helper fork.
pub(super) fn allocate_container_pty(
    leader_pid: i32,
    pty_uid: u32,
    slave_mode: libc::mode_t,
    cols: u16,
    rows: u16,
) -> Result<(RawFd, RawFd), String> {
    let (sp_parent, sp_child) =
        socketpair_unix_cloexec(libc::SOCK_STREAM).map_err(|_| "socketpair pty failed".to_string())?;

    // SAFETY: Helper child enters container Mount NS, opens `/dev/ptmx` + slave PTY, sends both
    // FDs over `sp_child`, explicitly drops its `OwnedFd`s (never calling `close_fds_from`), and
    // terminates immediately via `libc::_exit`.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err("fork pty helper failed".into());
    }
    if pid == 0 {
        drop(sp_parent);
        let res = (|| -> Result<(), String> {
            enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
            let master = open_cloexec(c"/dev/ptmx", libc::O_RDWR | libc::O_NOCTTY, 0)
                .map_err(|e| format!("open /dev/ptmx failed: {e}"))?;
            let mut unlock: libc::c_int = 0;
            let mut pty_num: libc::c_int = 0;
            const TIOCSPTLCK: libc::c_ulong = 0x4004_5431;
            const TIOCGPTN: libc::c_ulong = 0x8004_5430;
            // SAFETY: `master` is a valid `/dev/ptmx` FD; `unlock` and `pty_num` are valid aligned
            // stack `c_int` targets matching the `TIOCSPTLCK` and `TIOCGPTN` kernel ioctl ABIs.
            unsafe {
                if libc::ioctl(master.as_raw_fd(), TIOCSPTLCK as _, &mut unlock) != 0 {
                    return Err("TIOCSPTLCK failed".into());
                }
                if libc::ioctl(master.as_raw_fd(), TIOCGPTN as _, &mut pty_num) != 0 {
                    return Err("TIOCGPTN failed".into());
                }
            }
            let slave_path = to_cstr(&format!("/dev/pts/{pty_num}"), "pty slave path")?;
            let slave = open_cloexec(&slave_path, libc::O_RDWR | libc::O_NOCTTY, 0)
                .map_err(|e| format!("open /dev/pts/{pty_num} failed: {e}"))?;
            let _ = fchown(slave.as_fd(), pty_uid, pty_uid);
            let _ = fchmod(slave.as_fd(), slave_mode);
            let ws = libc::winsize {
                ws_row: rows.clamp(4, 500),
                ws_col: cols.clamp(10, 1000),
                ws_xpixel: 0,
                ws_ypixel: 0,
            };
            // SAFETY: `master` is a valid PTY master FD and `ws` is a valid stack `libc::winsize`.
            unsafe {
                let _ = libc::ioctl(master.as_raw_fd(), libc::TIOCSWINSZ as _, &ws);
            }
            send_2_fds(sp_child.as_raw_fd(), [master.as_raw_fd(), slave.as_raw_fd()])?;
            Ok(())
        })();
        drop(sp_child);
        // SAFETY: Helper child exits without running parent destructors or stdio flushes.
        unsafe {
            libc::_exit(if res.is_ok() { 0 } else { 1 });
        }
    }

    drop(sp_child);
    let pair = recv_2_fds(sp_parent.as_raw_fd());
    drop(sp_parent);
    let _ = waitpid_status(pid, 0);
    pair
}

fn pump_pty_session(master_fd: OwnedFd, sock: &mut UnixStream, child_handle: SpawnHandle) {
    let shell_pid = child_handle.pid;
    let Ok(sock_reader) = sock.try_clone() else {
        return;
    };
    let master = Arc::new(master_fd);
    let master_in = Arc::clone(&master);
    let done = Arc::new(AtomicBool::new(false));
    let done_r = Arc::clone(&done);

    let t_in = thread::spawn(move || {
        let mut sr = sock_reader;
        let mut hdr = [0u8; 1];
        while !done_r.load(Ordering::Relaxed) {
            if sr.read_exact(&mut hdr).is_err() {
                break;
            }
            match hdr[0] {
                PTY_MSG_DATA => {
                    let mut lb = [0u8; 4];
                    if sr.read_exact(&mut lb).is_err() {
                        break;
                    }
                    let len = u32::from_be_bytes(lb) as usize;
                    if len > 1024 * 1024 {
                        break;
                    }
                    let mut buf = vec![0u8; len];
                    if sr.read_exact(&mut buf).is_err() {
                        break;
                    }
                    let _ = write_all_fd(master_in.as_fd(), &buf);
                }
                PTY_MSG_RESIZE => {
                    let mut rb = [0u8; 4];
                    if sr.read_exact(&mut rb).is_err() {
                        break;
                    }
                    let cols = u16::from_be_bytes([rb[0], rb[1]]);
                    let rows = u16::from_be_bytes([rb[2], rb[3]]);
                    let ws = libc::winsize {
                        ws_row: rows.max(4),
                        ws_col: cols.max(10),
                        ws_xpixel: 0,
                        ws_ypixel: 0,
                    };
                    // SAFETY: `master_in` is a live `Arc<OwnedFd>` PTY master and `ws` is a valid
                    // stack `libc::winsize`.
                    unsafe {
                        let _ = libc::ioctl(master_in.as_raw_fd(), libc::TIOCSWINSZ as _, &ws);
                    }
                }
                PTY_MSG_RESET_TTY => {
                    reset_pty_termios(master_in.as_fd(), shell_pid);
                }
                _ => break,
            }
        }
        done_r.store(true, Ordering::SeqCst);
    });

    let mut buf = [0u8; 4096];
    while !done.load(Ordering::Relaxed) {
        let n = match read_fd(master.as_fd(), &mut buf) {
            Ok(0) => break,
            Ok(n) => n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        };
        let mut frame = Vec::with_capacity(5 + n);
        frame.push(PTY_MSG_DATA);
        frame.extend_from_slice(&(n as u32).to_be_bytes());
        frame.extend_from_slice(&buf[..n]);
        if sock.write_all(&frame).is_err() {
            break;
        }
    }

    done.store(true, Ordering::SeqCst);
    let code = child_handle.wait_exit_code();
    let mut exit_frame = [0u8; 5];
    exit_frame[0] = PTY_MSG_EXIT;
    exit_frame[1..5].copy_from_slice(&code.to_be_bytes());
    let _ = sock.write_all(&exit_frame);
    let _ = sock.shutdown(std::net::Shutdown::Both);
    let _ = t_in.join();
}

/// Extract the login shell (field 7) for `username` from `/etc/passwd` content,
/// ignoring non-absolute or nologin/false placeholders.
fn parse_passwd_shell(passwd_content: &str, username: &str) -> Option<String> {
    for line in passwd_content.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let mut fields = trimmed.split(':');
        let Some(name) = fields.next() else {
            continue;
        };
        if name != username {
            continue;
        }
        let shell = fields.nth(5)?.trim();
        if shell.starts_with('/')
            && !shell.contains('\0')
            && !shell.ends_with("/nologin")
            && !shell.ends_with("/false")
        {
            return Some(shell.to_string());
        }
    }
    None
}

fn is_executable_regular_file(path: &str) -> bool {
    if !path.starts_with('/') || path.contains('\0') {
        return false;
    }
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() || (meta.permissions().mode() & 0o111) == 0 {
        return false;
    }
    let Ok(c_path) = CString::new(path) else {
        return false;
    };
    // SAFETY: `c_path` is a valid NUL-terminated C string; `access(X_OK)` only queries metadata.
    unsafe { libc::access(c_path.as_ptr(), libc::X_OK) == 0 }
}

/// Probe the container's default interactive login shell strictly inside its Mount NS
/// so both relative and absolute symlinks resolve against the container rootfs.
fn probe_default_shell(leader_pid: i32, is_oci: bool) -> String {
    let Ok((p_rd, p_wr)) = pipe2_cloexec() else {
        return "/bin/sh".into();
    };
    // SAFETY: Short-lived child enters container Mount NS, writes the resolved shell path to
    // `p_wr`, explicitly drops its `OwnedFd`s (never calling `close_fds_from`), and exits via `_exit`.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return "/bin/sh".into();
    }
    if pid == 0 {
        drop(p_rd);
        let chosen = (|| -> String {
            if enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS).is_err() {
                return "/bin/sh".into();
            }
            if !is_oci {
                if let Ok(passwd) = fs::read_to_string("/etc/passwd") {
                    if let Some(sh) = parse_passwd_shell(&passwd, "aegis") {
                        if is_executable_regular_file(&sh) {
                            return sh;
                        }
                    }
                }
                for cand in ["/bin/bash", "/usr/bin/bash", "/bin/ash", "/bin/sh"] {
                    if is_executable_regular_file(cand) {
                        return cand.to_string();
                    }
                }
            } else {
                for cand in ["/bin/bash", "/bin/ash", "/bin/sh"] {
                    if is_executable_regular_file(cand) {
                        return cand.to_string();
                    }
                }
            }
            "/bin/sh".into()
        })();
        let _ = write_all_fd(p_wr.as_fd(), chosen.as_bytes());
        drop(p_wr);
        // SAFETY: Helper child exits immediately without running parent destructors.
        unsafe {
            libc::_exit(0);
        }
    }

    drop(p_wr);
    let mut buf = [0u8; 256];
    let n = read_fd(p_rd.as_fd(), &mut buf).unwrap_or(0);
    drop(p_rd);
    let _ = waitpid_status(pid, 0);
    if n > 0 {
        let s = String::from_utf8_lossy(&buf[..n]).trim().to_string();
        if s.starts_with('/') && !s.contains('\0') {
            return s;
        }
    }
    "/bin/sh".into()
}

fn restore_sane_termios_fd(fd: BorrowedFd<'_>) {
    // SAFETY: `fd` is a valid borrowed TTY descriptor and `t` is valid stack `libc::termios`
    // storage populated by `tcgetattr` before passing to `tcsetattr`.
    unsafe {
        let mut t: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fd.as_raw_fd(), &mut t) == 0 {
            t.c_lflag |= libc::ECHO
                | libc::ECHOE
                | libc::ECHOK
                | libc::ICANON
                | libc::ISIG
                | libc::IEXTEN;
            t.c_iflag |= libc::ICRNL;
            t.c_iflag &= !(libc::IGNCR | libc::INLCR);
            t.c_oflag |= libc::OPOST | libc::ONLCR;
            let _ = libc::tcsetattr(fd.as_raw_fd(), libc::TCSANOW, &t);
        }
    }
}

/// Kernel-level PTY termios self-healing.
/// Always restores canonical + echo flags on the slave peer via `TIOCGPTPEER` (closed immediately so
/// EOF detection is never disturbed) and on `master_fd`.
/// Additionally, when the foreground process group is strictly the idle login readline shell itself
/// (`fg_pgid == shell_pid` and `/proc/<shell_pid>/comm` is `bash`/`zsh` — never `vim`/`nano`/`python`/
/// `su`/`ssh`), emits `\x15 stty sane\n` so GNU Readline / ZLE refreshes its cached `otio` permanently.
fn reset_pty_termios(master_fd: BorrowedFd<'_>, shell_pid: i32) {
    const TIOCGPTPEER: libc::c_int = 0x5441;
    if let Ok(peer_raw) = ioctl_u64(
        master_fd,
        TIOCGPTPEER,
        (libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC) as libc::c_ulong,
    ) {
        if peer_raw >= 0 {
            // SAFETY: `TIOCGPTPEER` succeeded and returned a newly created, exclusively owned
            // slave PTY FD that closes immediately at the end of this block.
            let peer = unsafe { OwnedFd::from_raw_fd(peer_raw) };
            restore_sane_termios_fd(peer.as_fd());
        }
    }
    restore_sane_termios_fd(master_fd);

    if shell_pid > 0 {
        // SAFETY: `master_fd` is a valid borrowed PTY master descriptor.
        let fg_pgid = unsafe { libc::tcgetpgrp(master_fd.as_raw_fd()) };
        if fg_pgid == shell_pid {
            let comm = fs::read_to_string(format!("/proc/{shell_pid}/comm"))
                .unwrap_or_default()
                .trim()
                .to_string();
            if comm == "bash" || comm == "zsh" {
                let _ = write_all_fd(master_fd, b"\x15 stty sane\n");
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::parse_passwd_shell;

    #[test]
    fn parse_passwd_shell_finds_aegis_and_skips_nologin() {
        let passwd = "root:x:0:0:root:/root:/bin/bash\n\
                      nobody:x:65534:65534:nobody:/:/sbin/nologin\n\
                      aegis:x:60001:60001::/home/aegis:/bin/bash\n";
        assert_eq!(parse_passwd_shell(passwd, "aegis").as_deref(), Some("/bin/bash"));
        assert_eq!(parse_passwd_shell(passwd, "nobody"), None);
        assert_eq!(parse_passwd_shell(passwd, "missing"), None);

        let false_shell = "aegis:x:60001:60001::/home/aegis:/bin/false\n";
        assert_eq!(parse_passwd_shell(false_shell, "aegis"), None);
    }
}
