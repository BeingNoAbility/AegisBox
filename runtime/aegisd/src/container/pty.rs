//! Interactive container PTY allocation inside private `devpts` and reverse-connected binary pump.

use aegis_proto::{PTY_MSG_DATA, PTY_MSG_EXIT, PTY_MSG_RESET_TTY, PTY_MSG_RESIZE};
use std::ffi::CString;
use std::fs;
use std::io::{Read, Write};
use std::os::unix::io::{AsRawFd, RawFd};
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;

use crate::unix_util::{recv_2_fds, send_2_fds, verify_peer_uid, write_all_fd};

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
            let guard = self.instances.lock().unwrap();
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
        let (master_fd, slave_fd) = allocate_container_pty(leader_pid, pty_uid, 0o620, cols, rows)?;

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

        let child_handle = match self.spawn_in_container(
            id,
            false,
            &argv,
            if is_oci { "/" } else { "/home/aegis" },
            &env,
            [slave_fd, slave_fd, slave_fd],
            true,
        ) {
            Ok(h) => h,
            Err(e) => {
                unsafe {
                    libc::close(master_fd);
                    libc::close(slave_fd);
                }
                return Err(e);
            }
        };
        unsafe {
            libc::close(slave_fd);
        }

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
    let mut sp = [0i32; 2];
    if unsafe {
        libc::socketpair(
            libc::AF_UNIX,
            libc::SOCK_STREAM | libc::SOCK_CLOEXEC,
            0,
            sp.as_mut_ptr(),
        )
    } != 0
    {
        return Err("socketpair pty failed".into());
    }

    let pid = unsafe { libc::fork() };
    if pid == 0 {
        unsafe {
            libc::close(sp[0]);
        }
        let res = (|| -> Result<(), String> {
            enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
            let ptmx_c = CString::new("/dev/ptmx").unwrap();
            let master = unsafe {
                libc::open(
                    ptmx_c.as_ptr(),
                    libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC,
                )
            };
            if master < 0 {
                return Err(format!(
                    "open /dev/ptmx failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            let mut unlock: libc::c_int = 0;
            let mut pty_num: libc::c_int = 0;
            const TIOCSPTLCK: libc::c_ulong = 0x4004_5431;
            const TIOCGPTN: libc::c_ulong = 0x8004_5430;
            unsafe {
                if libc::ioctl(master, TIOCSPTLCK as _, &mut unlock) != 0 {
                    libc::close(master);
                    return Err("TIOCSPTLCK failed".into());
                }
                if libc::ioctl(master, TIOCGPTN as _, &mut pty_num) != 0 {
                    libc::close(master);
                    return Err("TIOCGPTN failed".into());
                }
            }
            let slave_path = CString::new(format!("/dev/pts/{pty_num}")).unwrap();
            let slave = unsafe {
                libc::open(
                    slave_path.as_ptr(),
                    libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC,
                )
            };
            if slave < 0 {
                unsafe {
                    libc::close(master);
                }
                return Err(format!(
                    "open /dev/pts/{pty_num} failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            unsafe {
                let _ = libc::fchown(slave, pty_uid, pty_uid);
                let _ = libc::fchmod(slave, slave_mode);
            }
            let ws = libc::winsize {
                ws_row: rows.clamp(4, 500),
                ws_col: cols.clamp(10, 1000),
                ws_xpixel: 0,
                ws_ypixel: 0,
            };
            unsafe {
                let _ = libc::ioctl(master, libc::TIOCSWINSZ as _, &ws);
            }
            send_2_fds(sp[1], [master, slave])?;
            unsafe {
                libc::close(master);
                libc::close(slave);
            }
            Ok(())
        })();
        unsafe {
            libc::close(sp[1]);
            libc::_exit(if res.is_ok() { 0 } else { 1 });
        }
    }

    unsafe {
        libc::close(sp[1]);
    }
    let pair = recv_2_fds(sp[0]);
    unsafe {
        libc::close(sp[0]);
        let mut st: libc::c_int = 0;
        let _ = libc::waitpid(pid, &mut st, 0);
    }
    pair
}

fn pump_pty_session(master_fd: RawFd, sock: &mut UnixStream, child_handle: SpawnHandle) {
    let shell_pid = child_handle.pid;
    let sock_reader = match sock.try_clone() {
        Ok(s) => s,
        Err(_) => {
            unsafe {
                libc::close(master_fd);
            }
            return;
        }
    };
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
                    let _ = write_all_fd(master_fd, &buf);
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
                    unsafe {
                        let _ = libc::ioctl(master_fd, libc::TIOCSWINSZ as _, &ws);
                    }
                }
                PTY_MSG_RESET_TTY => {
                    reset_pty_termios(master_fd, shell_pid);
                }
                _ => break,
            }
        }
        done_r.store(true, Ordering::SeqCst);
    });

    let mut buf = [0u8; 4096];
    while !done.load(Ordering::Relaxed) {
        let n = unsafe { libc::read(master_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
        if n <= 0 {
            break;
        }
        let mut frame = Vec::with_capacity(5 + n as usize);
        frame.push(PTY_MSG_DATA);
        frame.extend_from_slice(&(n as u32).to_be_bytes());
        frame.extend_from_slice(&buf[..n as usize]);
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
    unsafe {
        libc::close(master_fd);
    }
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
    let Ok(c_path) = CString::new(path) else {
        return false;
    };
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    if unsafe { libc::stat(c_path.as_ptr(), &mut st) } != 0 {
        return false;
    }
    (st.st_mode & libc::S_IFMT) == libc::S_IFREG
        && (st.st_mode & 0o111) != 0
        && unsafe { libc::access(c_path.as_ptr(), libc::X_OK) == 0 }
}

/// Probe the container's default interactive login shell strictly inside its Mount NS
/// so both relative and absolute symlinks resolve against the container rootfs.
fn probe_default_shell(leader_pid: i32, is_oci: bool) -> String {
    let mut p = [0i32; 2];
    if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return "/bin/sh".into();
    }
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(p[0]);
            libc::close(p[1]);
        }
        return "/bin/sh".into();
    }
    if pid == 0 {
        unsafe {
            libc::close(p[0]);
        }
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
        unsafe {
            let _ = libc::write(p[1], chosen.as_ptr() as *const libc::c_void, chosen.len());
            libc::close(p[1]);
            libc::_exit(0);
        }
    }

    unsafe {
        libc::close(p[1]);
    }
    let mut buf = [0u8; 256];
    let n = unsafe { libc::read(p[0], buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
    unsafe {
        libc::close(p[0]);
        let mut st: libc::c_int = 0;
        let _ = libc::waitpid(pid, &mut st, 0);
    }
    if n > 0 {
        let s = String::from_utf8_lossy(&buf[..n as usize]).trim().to_string();
        if s.starts_with('/') && !s.contains('\0') {
            return s;
        }
    }
    "/bin/sh".into()
}

fn restore_sane_termios_fd(fd: RawFd) {
    unsafe {
        let mut t: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fd, &mut t) == 0 {
            t.c_lflag |= libc::ECHO
                | libc::ECHOE
                | libc::ECHOK
                | libc::ICANON
                | libc::ISIG
                | libc::IEXTEN;
            t.c_iflag |= libc::ICRNL;
            t.c_iflag &= !(libc::IGNCR | libc::INLCR);
            t.c_oflag |= libc::OPOST | libc::ONLCR;
            let _ = libc::tcsetattr(fd, libc::TCSANOW, &t);
        }
    }
}

/// Kernel-level PTY termios self-healing.
/// Always restores canonical + echo flags on the slave peer via `TIOCGPTPEER` (closed immediately so
/// EOF detection is never disturbed) and on `master_fd`.
/// Additionally, when the foreground process group is strictly the idle login readline shell itself
/// (`fg_pgid == shell_pid` and `/proc/<shell_pid>/comm` is `bash`/`zsh` — never `vim`/`nano`/`python`/
/// `su`/`ssh`), emits `\x15 stty sane\n` so GNU Readline / ZLE refreshes its cached `otio` permanently.
fn reset_pty_termios(master_fd: RawFd, shell_pid: i32) {
    const TIOCGPTPEER: libc::c_ulong = 0x5441;
    let peer_fd = unsafe {
        libc::ioctl(
            master_fd,
            TIOCGPTPEER as _,
            libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC,
        )
    };
    if peer_fd >= 0 {
        restore_sane_termios_fd(peer_fd);
        unsafe {
            libc::close(peer_fd);
        }
    }
    restore_sane_termios_fd(master_fd);

    if shell_pid > 0 {
        let fg_pgid = unsafe { libc::tcgetpgrp(master_fd) };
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
