//! aegis-sudo: Non-SUID sudo / su proxy for AegisBox Lane A -> Lane B elevation.
//! Connects to /run/aegis/sudo.sock, passes stdin/stdout/stderr FDs over SCM_RIGHTS,
//! and delegates execution to aegisd (which authenticates SO_PEERCRED == 60000+inst_id
//! and spawns a hardened Lane B UID 0 process with Landlock / 4-branch SECCOMP USER_NOTIF).

use std::path::Path;

#[derive(Debug, Clone, PartialEq, Eq)]
struct ParsedInvocation {
    argv: Vec<String>,
    interactive_root_shell: bool,
}

fn default_root_shell(has_bash: bool) -> String {
    if has_bash {
        "/bin/bash".into()
    } else {
        "/bin/sh".into()
    }
}

fn is_su_invocation(arg0: &str) -> bool {
    Path::new(arg0)
        .file_name()
        .and_then(|s| s.to_str())
        .map(|name| name == "su")
        .unwrap_or(false)
}

/// Parse `su` or `sudo` CLI invocations cleanly.
/// Hard security rule: `su` with any positional username != "root" is ALWAYS rejected with exit 1.
fn parse_invocation(
    arg0: &str,
    raw_args: &[String],
    has_bash: bool,
) -> Result<ParsedInvocation, (i32, String)> {
    if is_su_invocation(arg0) {
        return parse_su_args(raw_args, has_bash);
    }
    parse_sudo_args(raw_args, has_bash)
}

fn parse_su_args(raw_args: &[String], has_bash: bool) -> Result<ParsedInvocation, (i32, String)> {
    let mut target_user: Option<String> = None;
    let mut command: Option<String> = None;
    let mut custom_shell: Option<String> = None;
    let mut extra_args: Vec<String> = Vec::new();
    let mut end_of_opts = false;
    let mut i = 0usize;

    while i < raw_args.len() {
        let arg = &raw_args[i];
        if end_of_opts {
            if target_user.is_none() {
                target_user = Some(arg.clone());
            } else {
                extra_args.push(arg.clone());
            }
            i += 1;
            continue;
        }
        match arg.as_str() {
            "--" => {
                end_of_opts = true;
                i += 1;
            }
            "-" | "-l" | "--login" | "-p" | "-m" | "--preserve-environment" => {
                i += 1;
            }
            "-c" | "--command" => {
                let Some(val) = raw_args.get(i + 1) else {
                    return Err((2, "aegis-su: option '-c' requires a command argument".into()));
                };
                command = Some(val.clone());
                i += 2;
            }
            "-s" | "--shell" => {
                let Some(val) = raw_args.get(i + 1) else {
                    return Err((2, "aegis-su: option '-s' requires a shell argument".into()));
                };
                if val.is_empty() {
                    return Err((2, "aegis-su: shell path must not be empty".into()));
                }
                custom_shell = Some(val.clone());
                i += 2;
            }
            s if s.starts_with("--command=") => {
                command = Some(s["--command=".len()..].to_string());
                i += 1;
            }
            s if s.starts_with("--shell=") => {
                let val = &s["--shell=".len()..];
                if val.is_empty() {
                    return Err((2, "aegis-su: shell path must not be empty".into()));
                }
                custom_shell = Some(val.to_string());
                i += 1;
            }
            s if s.starts_with('-') && s.len() > 1 && !s.starts_with("--") => {
                // Support combined short flags (e.g. -lp, -mp, -lc <cmd>, -c<cmd>)
                let bytes = s.as_bytes();
                let mut j = 1usize;
                let mut consumed_next = false;
                while j < bytes.len() {
                    match bytes[j] {
                        b'l' | b'p' | b'm' => j += 1,
                        b'c' => {
                            let rest = &s[j + 1..];
                            if !rest.is_empty() {
                                command = Some(rest.to_string());
                            } else if let Some(val) = raw_args.get(i + 1) {
                                command = Some(val.clone());
                                consumed_next = true;
                            } else {
                                return Err((
                                    2,
                                    "aegis-su: option '-c' requires a command argument".into(),
                                ));
                            }
                            break;
                        }
                        b's' => {
                            let rest = &s[j + 1..];
                            if !rest.is_empty() {
                                custom_shell = Some(rest.to_string());
                            } else if let Some(val) = raw_args.get(i + 1) {
                                if val.is_empty() {
                                    return Err((2, "aegis-su: shell path must not be empty".into()));
                                }
                                custom_shell = Some(val.clone());
                                consumed_next = true;
                            } else {
                                return Err((
                                    2,
                                    "aegis-su: option '-s' requires a shell argument".into(),
                                ));
                            }
                            break;
                        }
                        _ => {
                            return Err((2, format!("aegis-su: unsupported option '{s}'")));
                        }
                    }
                }
                i += if consumed_next { 2 } else { 1 };
            }
            s if s.starts_with("--") => {
                return Err((2, format!("aegis-su: unsupported option '{s}'")));
            }
            _ => {
                if target_user.is_none() {
                    target_user = Some(arg.clone());
                } else {
                    extra_args.push(arg.clone());
                }
                i += 1;
            }
        }
    }

    // HARD SECURITY RULE: never silently escalate non-root usernames to root!
    if let Some(ref user) = target_user {
        if user != "root" {
            return Err((
                1,
                format!(
                    "aegis-su: switching to non-root user '{user}' is not supported; use 'su' or 'sudo' for root."
                ),
            ));
        }
    }
    if !extra_args.is_empty() && command.is_none() {
        return Err((
            2,
            format!(
                "aegis-su: unexpected argument '{}' (use -c '<command>' to run a command)",
                extra_args[0]
            ),
        ));
    }

    let shell = custom_shell.unwrap_or_else(|| default_root_shell(has_bash));
    if let Some(cmd) = command {
        Ok(ParsedInvocation {
            argv: vec![shell, "-c".into(), cmd],
            interactive_root_shell: false,
        })
    } else {
        Ok(ParsedInvocation {
            argv: vec![shell, "-l".into()],
            interactive_root_shell: true,
        })
    }
}

fn parse_sudo_args(raw_args: &[String], has_bash: bool) -> Result<ParsedInvocation, (i32, String)> {
    let mut args = raw_args.to_vec();
    let mut interactive_shell = false;
    while let Some(first) = args.first() {
        match first.as_str() {
            "-i" | "-s" => {
                interactive_shell = true;
                args.remove(0);
            }
            "-E" | "-H" | "-n" => {
                args.remove(0);
            }
            "--" => {
                args.remove(0);
                break;
            }
            _ => break,
        }
    }
    if args.is_empty() {
        if interactive_shell {
            Ok(ParsedInvocation {
                argv: vec![default_root_shell(has_bash), "-l".into()],
                interactive_root_shell: true,
            })
        } else {
            Err((2, "Usage: sudo <command> [args...]".into()))
        }
    } else {
        Ok(ParsedInvocation {
            argv: args,
            interactive_root_shell: false,
        })
    }
}

#[cfg(unix)]
mod unix_impl {
    use super::parse_invocation;
    use aegis_proto::{SudoProxyRequest, SudoProxyResponse};
    use std::env;
    use std::io::{self, ErrorKind, Write};
    use std::os::unix::io::AsRawFd;
    use std::os::unix::net::UnixStream;
    use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};

    const SUDO_SOCK_PATH: &str = "/run/aegis/sudo.sock";
    const SIGINT_WIRE_BYTE: u8 = 0x03;

    static SIGINT_RECEIVED: AtomicBool = AtomicBool::new(false);
    static TERM_SIGNAL: AtomicI32 = AtomicI32::new(0);

    extern "C" fn on_sigint(_sig: libc::c_int) {
        SIGINT_RECEIVED.store(true, Ordering::Release);
    }

    extern "C" fn on_term_signal(sig: libc::c_int) {
        TERM_SIGNAL.store(sig, Ordering::Release);
    }

    fn install_signal_handlers() {
        SIGINT_RECEIVED.store(false, Ordering::Relaxed);
        TERM_SIGNAL.store(0, Ordering::Relaxed);
        unsafe {
            let mut sa_int: libc::sigaction = std::mem::zeroed();
            sa_int.sa_sigaction = on_sigint as *const () as usize;
            libc::sigemptyset(&mut sa_int.sa_mask);
            sa_int.sa_flags = 0; // Explicitly NO SA_RESTART so poll() wakes immediately!
            let _ = libc::sigaction(libc::SIGINT, &sa_int, std::ptr::null_mut());

            let mut sa_term: libc::sigaction = std::mem::zeroed();
            sa_term.sa_sigaction = on_term_signal as *const () as usize;
            libc::sigemptyset(&mut sa_term.sa_mask);
            sa_term.sa_flags = 0;
            let _ = libc::sigaction(libc::SIGTERM, &sa_term, std::ptr::null_mut());
            let _ = libc::sigaction(libc::SIGHUP, &sa_term, std::ptr::null_mut());
        }
    }

    /// RAII termios self-healing guard: restores original stdin termios on any return path.
    struct TermiosGuard {
        saved: Option<libc::termios>,
    }

    impl TermiosGuard {
        fn capture_stdin() -> Self {
            let saved = unsafe {
                if libc::isatty(0) == 1 {
                    let mut t: libc::termios = std::mem::zeroed();
                    if libc::tcgetattr(0, &mut t) == 0 {
                        Some(t)
                    } else {
                        None
                    }
                } else {
                    None
                }
            };
            Self { saved }
        }
    }

    impl Drop for TermiosGuard {
        fn drop(&mut self) {
            if let Some(ref t) = self.saved {
                unsafe {
                    let _ = libc::tcsetattr(0, libc::TCSANOW, t);
                }
            }
        }
    }

    fn send_fds(sock_fd: i32, fds: &[i32; 3], payload: &[u8]) -> io::Result<()> {
        let mut iov = libc::iovec {
            iov_base: payload.as_ptr() as *mut libc::c_void,
            iov_len: payload.len(),
        };

        let cmsg_space =
            unsafe { libc::CMSG_SPACE(std::mem::size_of::<[i32; 3]>() as u32) } as usize;
        let mut cmsg_buf = vec![0u8; cmsg_space];

        let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
        msg.msg_iov = &mut iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsg_buf.as_mut_ptr() as *mut libc::c_void;
        msg.msg_controllen = cmsg_space as _;

        unsafe {
            let cmsg = libc::CMSG_FIRSTHDR(&msg);
            if cmsg.is_null() {
                return Err(io::Error::new(
                    ErrorKind::Other,
                    "CMSG_FIRSTHDR returned null",
                ));
            }
            (*cmsg).cmsg_level = libc::SOL_SOCKET;
            (*cmsg).cmsg_type = libc::SCM_RIGHTS;
            (*cmsg).cmsg_len = libc::CMSG_LEN(std::mem::size_of::<[i32; 3]>() as u32) as _;
            std::ptr::copy_nonoverlapping(
                fds.as_ptr() as *const u8,
                libc::CMSG_DATA(cmsg),
                std::mem::size_of::<[i32; 3]>(),
            );

            let sent = libc::sendmsg(sock_fd, &msg, libc::MSG_NOSIGNAL);
            if sent < 0 {
                return Err(io::Error::last_os_error());
            }
        }
        Ok(())
    }

    fn wait_sudo_response(stream: &UnixStream) -> Result<SudoProxyResponse, String> {
        let fd = stream.as_raw_fd();
        let mut buf: Vec<u8> = Vec::with_capacity(256);
        let mut tmp = [0u8; 512];

        loop {
            if SIGINT_RECEIVED.swap(false, Ordering::AcqRel) {
                let sig_frame = [SIGINT_WIRE_BYTE];
                let _ = unsafe {
                    libc::send(
                        fd,
                        sig_frame.as_ptr() as *const libc::c_void,
                        sig_frame.len(),
                        libc::MSG_NOSIGNAL,
                    )
                };
            }
            let term = TERM_SIGNAL.load(Ordering::Acquire);
            if term != 0 {
                return Ok(SudoProxyResponse {
                    ok: true,
                    exit_code: 128 + term,
                    error: None,
                });
            }

            let mut pfd = libc::pollfd {
                fd,
                events: libc::POLLIN,
                revents: 0,
            };
            let rc = unsafe { libc::poll(&mut pfd, 1, 25) };
            if rc < 0 {
                let err = io::Error::last_os_error();
                if err.raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                return Err(format!("poll failed: {err}"));
            }
            if rc == 0 {
                continue;
            }
            if (pfd.revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                let n = unsafe {
                    libc::recv(
                        fd,
                        tmp.as_mut_ptr() as *mut libc::c_void,
                        tmp.len(),
                        libc::MSG_DONTWAIT,
                    )
                };
                if n < 0 {
                    let err = io::Error::last_os_error();
                    if err.raw_os_error() == Some(libc::EINTR)
                        || err.raw_os_error() == Some(libc::EAGAIN)
                        || err.raw_os_error() == Some(libc::EWOULDBLOCK)
                    {
                        continue;
                    }
                    return Err(format!("read response failed: {err}"));
                }
                if n == 0 {
                    break;
                }
                buf.extend_from_slice(&tmp[..n as usize]);
                if buf.contains(&b'\n') || buf.len() >= 16384 {
                    break;
                }
            }
        }

        let resp_line = String::from_utf8_lossy(&buf);
        let trimmed = resp_line.trim();
        if trimmed.is_empty() {
            return Err("empty response from daemon".into());
        }
        serde_json::from_str::<SudoProxyResponse>(trimmed)
            .map_err(|e| format!("invalid response: {e}"))
    }

    pub(crate) fn perform_sudo_exchange(
        stream: &mut UnixStream,
        fds: &[i32; 3],
        req_line: &[u8],
    ) -> Result<SudoProxyResponse, String> {
        if let Err(e) = send_fds(stream.as_raw_fd(), fds, b"S") {
            if matches!(e.kind(), ErrorKind::BrokenPipe | ErrorKind::ConnectionReset) {
                if let Ok(resp) = wait_sudo_response(stream) {
                    return Ok(resp);
                }
            }
            return Err(format!("fd handoff failed: sendmsg failed: {e}"));
        }
        if let Err(e) = stream.write_all(req_line) {
            if matches!(e.kind(), ErrorKind::BrokenPipe | ErrorKind::ConnectionReset) {
                if let Ok(resp) = wait_sudo_response(stream) {
                    return Ok(resp);
                }
            }
            return Err(format!("write request failed: {e}"));
        }
        wait_sudo_response(stream)
    }

    pub fn run() -> i32 {
        let mut all_args = env::args();
        let arg0 = all_args.next().unwrap_or_else(|| "sudo".into());
        let raw_args: Vec<String> = all_args.collect();
        let has_bash = unsafe {
            libc::access(b"/bin/bash\0".as_ptr() as *const libc::c_char, libc::X_OK) == 0
        };

        let parsed = match parse_invocation(&arg0, &raw_args, has_bash) {
            Ok(p) => p,
            Err((code, msg)) => {
                eprintln!("{msg}");
                return code;
            }
        };

        let cwd = env::current_dir()
            .map(|p| p.to_string_lossy().into_owned())
            .unwrap_or_else(|_| "/".into());

        let safe_env: Vec<String> = env::vars()
            .filter(|(k, _)| {
                matches!(
                    k.as_str(),
                    "TERM"
                        | "COLORTERM"
                        | "LANG"
                        | "LC_ALL"
                        | "TZ"
                        | "HTTP_PROXY"
                        | "HTTPS_PROXY"
                        | "http_proxy"
                        | "https_proxy"
                        | "NO_PROXY"
                        | "no_proxy"
                        | "DEBIAN_FRONTEND"
                )
            })
            .map(|(k, v)| format!("{k}={v}"))
            .collect();

        let req = SudoProxyRequest {
            argv: parsed.argv,
            cwd,
            env: safe_env,
            token: env::var("AEGIS_SUDO_TOKEN").ok().filter(|t| !t.is_empty()),
        };
        let mut line = match serde_json::to_string(&req) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("aegis-sudo: encode error: {e}");
                return 1;
            }
        };
        line.push('\n');

        // Capture stdin termios BEFORE connecting so RAII Drop heals TTY on every exit path!
        let _termios_guard = TermiosGuard::capture_stdin();

        if parsed.interactive_root_shell && unsafe { libc::isatty(2) == 1 } {
            eprintln!("[aegis] Root shell via hardened sudo (no password needed; type 'exit' to return)");
        }

        let mut stream = match UnixStream::connect(SUDO_SOCK_PATH) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("aegis-sudo: cannot connect to {SUDO_SOCK_PATH}: {e}");
                return 1;
            }
        };

        install_signal_handlers();

        // Pass stdin/stdout/stderr over SCM_RIGHTS alongside 1-byte header, then send JSON line.
        // If daemon rejected early (e.g. SudoPolicy::Disabled) and closed the write half, still read
        // the structured SudoProxyResponse so the user sees the clean policy message instead of EPIPE.
        match perform_sudo_exchange(&mut stream, &[0, 1, 2], line.as_bytes()) {
            Ok(resp) => {
                if let Some(err) = resp.error {
                    eprintln!("aegis-sudo: {err}");
                }
                resp.exit_code
            }
            Err(e) => {
                eprintln!("aegis-sudo: {e}");
                1
            }
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        use std::net::Shutdown;

        #[test]
        fn graceful_error_response_survives_early_server_close() {
            let (mut client, mut server) = UnixStream::pair().unwrap();
            let resp = SudoProxyResponse {
                ok: false,
                exit_code: 1,
                error: Some("sudo elevation disabled by instance policy".into()),
            };
            let mut raw = serde_json::to_string(&resp).unwrap();
            raw.push('\n');
            server.write_all(raw.as_bytes()).unwrap();
            let _ = server.shutdown(Shutdown::Both);
            drop(server);

            let got = perform_sudo_exchange(&mut client, &[0, 1, 2], b"{}\n").unwrap();
            assert!(!got.ok);
            assert_eq!(got.exit_code, 1);
            assert_eq!(
                got.error.as_deref(),
                Some("sudo elevation disabled by instance policy")
            );
        }
    }
}

#[cfg(test)]
mod parse_tests {
    use super::*;

    fn vec_s(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn su_root_and_login_forms_work_with_bash_and_sh_fallback() {
        for args in [
            vec_s(&[]),
            vec_s(&["-"]),
            vec_s(&["-l"]),
            vec_s(&["--login"]),
            vec_s(&["root"]),
            vec_s(&["-", "root"]),
            vec_s(&["-l", "root"]),
            vec_s(&["--login", "root"]),
            vec_s(&["-p", "-m", "--preserve-environment", "-", "root"]),
            vec_s(&["-lp", "root"]),
        ] {
            let with_bash = parse_invocation("/usr/local/bin/su", &args, true).unwrap();
            assert_eq!(with_bash.argv, vec_s(&["/bin/bash", "-l"]));
            assert!(with_bash.interactive_root_shell);

            let no_bash = parse_invocation("su", &args, false).unwrap();
            assert_eq!(no_bash.argv, vec_s(&["/bin/sh", "-l"]));
            assert!(no_bash.interactive_root_shell);
        }
    }

    #[test]
    fn su_command_and_custom_shell_forms() {
        let r1 = parse_invocation("su", &vec_s(&["-c", "id"]), true).unwrap();
        assert_eq!(r1.argv, vec_s(&["/bin/bash", "-c", "id"]));
        assert!(!r1.interactive_root_shell);

        let r2 = parse_invocation("su", &vec_s(&["-", "root", "-c", "whoami"]), false).unwrap();
        assert_eq!(r2.argv, vec_s(&["/bin/sh", "-c", "whoami"]));
        assert!(!r2.interactive_root_shell);

        let r3 = parse_invocation("su", &vec_s(&["-s", "/bin/ash", "root"]), true).unwrap();
        assert_eq!(r3.argv, vec_s(&["/bin/ash", "-l"]));
        assert!(r3.interactive_root_shell);

        let r4 = parse_invocation("su", &vec_s(&["-s", "/bin/ash", "-c", "id"]), true).unwrap();
        assert_eq!(r4.argv, vec_s(&["/bin/ash", "-c", "id"]));
        assert!(!r4.interactive_root_shell);
    }

    #[test]
    fn su_refuses_non_root_usernames_hard() {
        for (args, bad_user) in [
            (vec_s(&["nobody"]), "nobody"),
            (vec_s(&["www-data"]), "www-data"),
            (vec_s(&["-", "nobody"]), "nobody"),
            (vec_s(&["-", "www-data", "-c", "id"]), "www-data"),
            (vec_s(&["-c", "id", "postgres"]), "postgres"),
            (vec_s(&["--", "aegis"]), "aegis"),
        ] {
            let err = parse_invocation("/usr/local/bin/su", &args, true).unwrap_err();
            assert_eq!(err.0, 1);
            assert_eq!(
                err.1,
                format!(
                    "aegis-su: switching to non-root user '{bad_user}' is not supported; use 'su' or 'sudo' for root."
                )
            );
        }
    }

    #[test]
    fn sudo_interactive_and_command_forms() {
        let i_bash = parse_invocation("sudo", &vec_s(&["-i"]), true).unwrap();
        assert_eq!(i_bash.argv, vec_s(&["/bin/bash", "-l"]));
        assert!(i_bash.interactive_root_shell);

        let s_sh = parse_invocation("/run/aegis/bin/aegis-sudo", &vec_s(&["-s"]), false).unwrap();
        assert_eq!(s_sh.argv, vec_s(&["/bin/sh", "-l"]));
        assert!(s_sh.interactive_root_shell);

        let cmd = parse_invocation("sudo", &vec_s(&["-E", "apt", "update"]), true).unwrap();
        assert_eq!(cmd.argv, vec_s(&["apt", "update"]));
        assert!(!cmd.interactive_root_shell);

        assert_eq!(parse_invocation("sudo", &vec_s(&[]), true).unwrap_err().0, 2);
    }
}

fn main() {
    #[cfg(unix)]
    std::process::exit(unix_impl::run());
    #[cfg(not(unix))]
    {
        eprintln!("aegis-sudo is Linux-only");
        std::process::exit(1);
    }
}
