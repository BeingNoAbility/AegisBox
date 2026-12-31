//! aegis-sudo: Non-SUID sudo / su proxy for AegisBox Lane A -> Lane B elevation.
//! Connects to /run/aegis/sudo.sock, passes stdin/stdout/stderr FDs over SCM_RIGHTS,
//! and delegates execution to aegisd (which authenticates SO_PEERCRED == 60000+inst_id
//! and spawns a hardened Lane B UID 0 process with Landlock / 4-branch SECCOMP USER_NOTIF).

#![cfg_attr(not(test), deny(clippy::unwrap_used, clippy::expect_used, clippy::undocumented_unsafe_blocks))]

mod cli;

#[cfg(unix)]
mod unix_impl {
    use super::cli::{parse_invocation, should_use_nested_pty};
    use aegis_proto::{SudoProxyRequest, SudoProxyResponse};
    use std::env;
    use std::io::{self, ErrorKind, Write};
    use std::os::unix::io::AsRawFd;
    use std::os::unix::net::UnixStream;
    use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};

    const SUDO_SOCK_PATH: &str = "/run/aegis/sudo.sock";
    const SIGINT_WIRE_BYTE: u8 = 0x03;
    const SUDO_PTY_ACK: u8 = 0x06;
    const SUDO_PTY_RESIZE_TAG: u8 = 0x02;

    static SIGINT_RECEIVED: AtomicBool = AtomicBool::new(false);
    static SIGWINCH_RECEIVED: AtomicBool = AtomicBool::new(false);
    static TERM_SIGNAL: AtomicI32 = AtomicI32::new(0);

    extern "C" fn on_sigint(_sig: libc::c_int) {
        SIGINT_RECEIVED.store(true, Ordering::Release);
    }

    extern "C" fn on_sigwinch(_sig: libc::c_int) {
        SIGWINCH_RECEIVED.store(true, Ordering::Release);
    }

    extern "C" fn on_term_signal(sig: libc::c_int) {
        TERM_SIGNAL.store(sig, Ordering::Release);
    }

    fn install_signal_handlers(pty_mode: bool) {
        SIGINT_RECEIVED.store(false, Ordering::Relaxed);
        SIGWINCH_RECEIVED.store(false, Ordering::Relaxed);
        TERM_SIGNAL.store(0, Ordering::Relaxed);
        // SAFETY: `SIG_IGN` is valid for `SIGPIPE`/`SIGINT`; `on_sigint`, `on_sigwinch`, and
        // `on_term_signal` are `extern "C" fn(c_int)` handlers performing only async-signal-safe
        // atomic stores. Each `libc::sigaction` is a POD C struct zero-initialized with its mask
        // cleared via `sigemptyset` before installation with a null `oldact` pointer.
        unsafe {
            libc::signal(libc::SIGPIPE, libc::SIG_IGN);
            if !pty_mode {
                let mut sa_int: libc::sigaction = std::mem::zeroed();
                sa_int.sa_sigaction = on_sigint as *const () as usize;
                libc::sigemptyset(&mut sa_int.sa_mask);
                sa_int.sa_flags = 0; // Explicitly NO SA_RESTART so poll() wakes immediately!
                let _ = libc::sigaction(libc::SIGINT, &sa_int, std::ptr::null_mut());
            } else {
                // In nested PTY raw mode, Ctrl+C (0x03) flows via outer_stdin -> inner master_fd.
                // Ignoring SIGINT on the bridge process prevents raw-mode termios corruption on stray SIGINT.
                libc::signal(libc::SIGINT, libc::SIG_IGN);
                let mut sa_winch: libc::sigaction = std::mem::zeroed();
                sa_winch.sa_sigaction = on_sigwinch as *const () as usize;
                libc::sigemptyset(&mut sa_winch.sa_mask);
                sa_winch.sa_flags = 0;
                let _ = libc::sigaction(libc::SIGWINCH, &sa_winch, std::ptr::null_mut());
            }

            let mut sa_term: libc::sigaction = std::mem::zeroed();
            sa_term.sa_sigaction = on_term_signal as *const () as usize;
            libc::sigemptyset(&mut sa_term.sa_mask);
            sa_term.sa_flags = 0;
            let _ = libc::sigaction(libc::SIGTERM, &sa_term, std::ptr::null_mut());
            let _ = libc::sigaction(libc::SIGHUP, &sa_term, std::ptr::null_mut());
        }
    }

    fn get_tty_winsize(fd: i32) -> (u16, u16) {
        // SAFETY: `libc::winsize` is a POD C struct valid when zero-initialized; `TIOCGWINSZ`
        // writes a `winsize` struct to `&mut ws` and returns `-1` if `fd` is not a TTY.
        let (rc, ws) = unsafe {
            let mut ws: libc::winsize = std::mem::zeroed();
            let rc = libc::ioctl(fd, libc::TIOCGWINSZ, &mut ws);
            (rc, ws)
        };
        if rc == 0 && ws.ws_col > 0 && ws.ws_row > 0 {
            (ws.ws_col.clamp(10, 1000), ws.ws_row.clamp(4, 500))
        } else {
            (80, 24)
        }
    }

    /// RAII termios self-healing guard: captures ONLY when running in the foreground process group
    /// (`tcgetpgrp(0) == getpgrp()`), and restores ONLY when activated and still in foreground,
    /// guaranteeing background jobs (`sudo cmd &`) NEVER trigger `SIGTTOU` or corrupt foreground TUIs.
    struct TermiosGuard {
        saved: Option<libc::termios>,
        active: bool,
    }

    impl TermiosGuard {
        fn capture_stdin(activate_immediately: bool) -> Self {
            // SAFETY: `isatty`, `tcgetpgrp`, `getpgrp`, and `tcgetattr` operate on stdin (fd 0);
            // `libc::termios` is a POD C struct valid when zero-initialized and `&mut t` is a
            // valid writable out-parameter for `tcgetattr`.
            let saved = unsafe {
                if libc::isatty(0) == 1 && libc::tcgetpgrp(0) == libc::getpgrp() {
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
            let active = saved.is_some() && activate_immediately;
            Self { saved, active }
        }

        fn enter_raw_mode(&mut self) {
            if let Some(saved) = self.saved {
                let mut raw = saved;
                // SAFETY: `raw` is a valid initialized `libc::termios` copied from `tcgetattr(0)`;
                // `cfmakeraw` mutates only `raw`, and `tcsetattr` applies it to stdin only while
                // we remain in the foreground process group.
                unsafe {
                    if libc::tcgetpgrp(0) == libc::getpgrp() {
                        libc::cfmakeraw(&mut raw);
                        // TCSANOW (never TCSAFLUSH) so queued keystrokes are preserved cleanly!
                        if libc::tcsetattr(0, libc::TCSANOW, &raw) == 0 {
                            self.active = true;
                        }
                    }
                }
            }
        }
    }

    impl Drop for TermiosGuard {
        fn drop(&mut self) {
            if self.active {
                if let Some(ref t) = self.saved {
                    // SAFETY: `t` holds the previously captured `libc::termios` from `tcgetattr(0)`
                    // and is restored to stdin only while we remain in the foreground process group.
                    unsafe {
                        if libc::tcgetpgrp(0) == libc::getpgrp() {
                            let _ = libc::tcsetattr(0, libc::TCSANOW, t);
                        }
                    }
                }
            }
        }
    }

    fn send_nosignal(fd: i32, data: &[u8]) -> isize {
        // SAFETY: `fd` is an open socket descriptor borrowed from the caller's `UnixStream` and
        // `data` is a valid readable byte slice for the duration of `send`.
        unsafe {
            libc::send(
                fd,
                data.as_ptr() as *const libc::c_void,
                data.len(),
                libc::MSG_NOSIGNAL,
            )
        }
    }

    fn poll_readable(fd: i32, timeout_ms: libc::c_int) -> (libc::c_int, libc::c_short) {
        let mut pfd = libc::pollfd {
            fd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `&mut pfd` points to a valid initialized `libc::pollfd` of length 1.
        let rc = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
        (rc, pfd.revents)
    }

    fn recv_nonblock(fd: i32, buf: &mut [u8]) -> isize {
        // SAFETY: `fd` is an open socket descriptor borrowed from the caller's `UnixStream` and
        // `buf` is a valid writable byte buffer of length `buf.len()`.
        unsafe {
            libc::recv(
                fd,
                buf.as_mut_ptr() as *mut libc::c_void,
                buf.len(),
                libc::MSG_DONTWAIT,
            )
        }
    }

    fn send_fds(sock_fd: i32, fds: &[i32; 3], payload: &[u8]) -> io::Result<()> {
        let mut iov = libc::iovec {
            iov_base: payload.as_ptr() as *mut libc::c_void,
            iov_len: payload.len(),
        };

        let fds_bytes = std::mem::size_of::<[i32; 3]>();
        // SAFETY: `CMSG_SPACE` performs a pure control-buffer size calculation; `fds_bytes` (12)
        // fits safely in `u32`.
        let cmsg_space = unsafe { libc::CMSG_SPACE(fds_bytes as u32) } as usize;
        let cmsg_slots = cmsg_space.div_ceil(std::mem::size_of::<libc::cmsghdr>());
        // SAFETY: `libc::cmsghdr` is a POD C struct valid when zero-initialized; allocating
        // `Vec<libc::cmsghdr>` guarantees `align_of::<libc::cmsghdr>()` alignment and at least
        // `cmsg_space` bytes of storage for `msg_control`.
        let zero_cmsg: libc::cmsghdr = unsafe { std::mem::zeroed() };
        let mut cmsg_buf = vec![zero_cmsg; cmsg_slots];

        // SAFETY: `libc::msghdr` is a POD C struct valid when zero-initialized. `iov` points to
        // `payload` (read-only by `sendmsg`), `cmsg_buf` is `cmsghdr`-aligned with at least
        // `cmsg_space` bytes, `cmsg` is checked non-null before writing header fields,
        // `CMSG_DATA(cmsg)` has room for `fds_bytes` non-overlapping bytes copied from `fds`,
        // and all backing buffers remain live across `sendmsg` on the open `sock_fd`.
        unsafe {
            let mut msg: libc::msghdr = std::mem::zeroed();
            msg.msg_iov = &mut iov;
            msg.msg_iovlen = 1;
            msg.msg_control = cmsg_buf.as_mut_ptr().cast::<libc::c_void>();
            msg.msg_controllen = cmsg_space as _;

            let cmsg = libc::CMSG_FIRSTHDR(&msg);
            if cmsg.is_null() {
                return Err(io::Error::other("CMSG_FIRSTHDR returned null"));
            }
            (*cmsg).cmsg_level = libc::SOL_SOCKET;
            (*cmsg).cmsg_type = libc::SCM_RIGHTS;
            (*cmsg).cmsg_len = libc::CMSG_LEN(fds_bytes as u32) as _;
            std::ptr::copy_nonoverlapping(
                fds.as_ptr().cast::<u8>(),
                libc::CMSG_DATA(cmsg),
                fds_bytes,
            );

            let sent = libc::sendmsg(sock_fd, &msg, libc::MSG_NOSIGNAL);
            if sent < 0 {
                return Err(io::Error::last_os_error());
            }
        }
        Ok(())
    }

    fn wait_sudo_response_from_buf(
        stream: &UnixStream,
        pty_mode: bool,
        mut buf: Vec<u8>,
    ) -> Result<SudoProxyResponse, String> {
        let fd = stream.as_raw_fd();
        let mut tmp = [0u8; 512];

        loop {
            if !pty_mode && SIGINT_RECEIVED.swap(false, Ordering::AcqRel) {
                let sig_frame = [SIGINT_WIRE_BYTE];
                let _ = send_nosignal(fd, &sig_frame);
            }
            if pty_mode && SIGWINCH_RECEIVED.swap(false, Ordering::AcqRel) {
                let (cols, rows) = get_tty_winsize(0);
                let cb = cols.to_be_bytes();
                let rb = rows.to_be_bytes();
                let frame = [SUDO_PTY_RESIZE_TAG, cb[0], cb[1], rb[0], rb[1]];
                let _ = send_nosignal(fd, &frame);
            }
            let term = TERM_SIGNAL.load(Ordering::Acquire);
            if term != 0 {
                return Ok(SudoProxyResponse {
                    ok: true,
                    exit_code: 128 + term,
                    error: None,
                });
            }
            if buf.contains(&b'\n') || buf.len() >= 16384 {
                break;
            }

            let (rc, revents) = poll_readable(fd, 25);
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
            if (revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                let n = recv_nonblock(fd, &mut tmp);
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
                if let Ok(resp) = wait_sudo_response_from_buf(stream, false, Vec::new()) {
                    return Ok(resp);
                }
            }
            return Err(format!("fd handoff failed: sendmsg failed: {e}"));
        }
        if let Err(e) = stream.write_all(req_line) {
            if matches!(e.kind(), ErrorKind::BrokenPipe | ErrorKind::ConnectionReset) {
                if let Ok(resp) = wait_sudo_response_from_buf(stream, false, Vec::new()) {
                    return Ok(resp);
                }
            }
            return Err(format!("write request failed: {e}"));
        }
        wait_sudo_response_from_buf(stream, false, Vec::new())
    }

    /// Execute the 2-step `0x06` nested-PTY handshake barrier:
    /// - If server replies `0x06`, runs `on_pty_ready()` (print banner in cooked mode + enter raw mode),
    ///   sends `0x06` back to server, and waits for `SudoProxyResponse` while forwarding `SIGWINCH`.
    /// - If server replies `'{'` (early policy/argv error JSON), never enters raw mode and decodes directly!
    pub(crate) fn perform_sudo_pty_exchange<F>(
        stream: &mut UnixStream,
        fds: &[i32; 3],
        req_line: &[u8],
        on_pty_ready: F,
    ) -> Result<SudoProxyResponse, String>
    where
        F: FnOnce(),
    {
        if let Err(e) = send_fds(stream.as_raw_fd(), fds, b"S") {
            if matches!(e.kind(), ErrorKind::BrokenPipe | ErrorKind::ConnectionReset) {
                if let Ok(resp) = wait_sudo_response_from_buf(stream, false, Vec::new()) {
                    return Ok(resp);
                }
            }
            return Err(format!("fd handoff failed: sendmsg failed: {e}"));
        }
        if let Err(e) = stream.write_all(req_line) {
            if matches!(e.kind(), ErrorKind::BrokenPipe | ErrorKind::ConnectionReset) {
                if let Ok(resp) = wait_sudo_response_from_buf(stream, false, Vec::new()) {
                    return Ok(resp);
                }
            }
            return Err(format!("write request failed: {e}"));
        }

        // Wait for 1st byte from daemon: 0x06 (PTY ready) vs '{' (early JSON error response)
        let fd = stream.as_raw_fd();
        let mut first = [0u8; 64];
        let n = loop {
            if TERM_SIGNAL.load(Ordering::Acquire) != 0 {
                return Ok(SudoProxyResponse {
                    ok: true,
                    exit_code: 128 + TERM_SIGNAL.load(Ordering::Acquire),
                    error: None,
                });
            }
            let (rc, _) = poll_readable(fd, 50);
            if rc < 0 {
                if io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                return Err(format!("poll handshake failed: {}", io::Error::last_os_error()));
            }
            if rc == 0 {
                continue;
            }
            let r = recv_nonblock(fd, &mut first);
            if r < 0 {
                let err = io::Error::last_os_error().raw_os_error().unwrap_or(0);
                if err == libc::EINTR || err == libc::EAGAIN || err == libc::EWOULDBLOCK {
                    continue;
                }
                return Err(format!("handshake recv failed: {}", io::Error::last_os_error()));
            }
            break r as usize;
        };
        if n == 0 {
            return Err("empty response from daemon".into());
        }

        if first[0] == SUDO_PTY_ACK {
            on_pty_ready();
            let ack = [SUDO_PTY_ACK];
            if stream.write_all(&ack).is_err() {
                return Err("failed to send PTY ready ack".into());
            }
            let rest = first[1..n].to_vec();
            wait_sudo_response_from_buf(stream, true, rest)
        } else {
            // Early JSON error response (e.g., SudoPolicy::Disabled) — stay in cooked mode!
            wait_sudo_response_from_buf(stream, false, first[..n].to_vec())
        }
    }

    pub fn run() -> i32 {
        let mut all_args = env::args();
        let arg0 = all_args.next().unwrap_or_else(|| "sudo".into());
        let raw_args: Vec<String> = all_args.collect();
        // SAFETY: `c"/bin/bash"` is a valid static NUL-terminated C string read by `access`.
        let has_bash = unsafe { libc::access(c"/bin/bash".as_ptr(), libc::X_OK) == 0 };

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
                        | "LANGUAGE"
                        | "LC_ALL"
                        | "TZ"
                        | "HTTP_PROXY"
                        | "HTTPS_PROXY"
                        | "ALL_PROXY"
                        | "http_proxy"
                        | "https_proxy"
                        | "all_proxy"
                        | "NO_PROXY"
                        | "no_proxy"
                        | "DEBIAN_FRONTEND"
                )
            })
            .map(|(k, v)| format!("{k}={v}"))
            .collect();

        // Foreground interactive TTY check: require all 3 stdio FDs on a TTY AND foreground process group
        // so background jobs (`sudo cmd &`) never trigger SIGTTOU or steal outer shell stdin!
        // SAFETY: `isatty`, `tcgetpgrp`, and `getpgrp` take integer stdio descriptors (0, 1, 2)
        // and dereference no pointers.
        let is_fg_tty = unsafe {
            libc::isatty(0) == 1
                && libc::isatty(1) == 1
                && libc::isatty(2) == 1
                && libc::tcgetpgrp(0) == libc::getpgrp()
        };
        // Only allocate a nested PTY for interactive shells, fullscreen TUIs, or explicit
        // `AEGIS_SUDO_PTY` opt-in; regular commands use direct FD passthrough (`use_pty = false`)
        // so multi-line terminal pastes never have subsequent commands drained from outer stdin.
        let pty_override = env::var("AEGIS_SUDO_PTY").ok();
        let use_pty = is_fg_tty && should_use_nested_pty(&parsed, pty_override.as_deref());
        let (cols, rows) = if use_pty { get_tty_winsize(0) } else { (0, 0) };

        let req = SudoProxyRequest {
            argv: parsed.argv,
            cwd,
            env: safe_env,
            token: env::var("AEGIS_SUDO_TOKEN").ok().filter(|t| !t.is_empty()),
            use_pty,
            cols,
            rows,
        };
        let mut line = match serde_json::to_string(&req) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("aegis-sudo: encode error: {e}");
                return 1;
            }
        };
        line.push('\n');

        // Capture stdin termios ONLY when in foreground pgrp! In PTY mode, defer `active = true`
        // until `enter_raw_mode()` succeeds so policy denials never perform redundant `tcsetattr()`.
        let mut termios_guard = TermiosGuard::capture_stdin(!use_pty);

        if !use_pty && parsed.interactive_root_shell {
            // SAFETY: `isatty(2)` queries stderr's descriptor status and dereferences no pointers.
            if unsafe { libc::isatty(2) == 1 } {
                eprintln!("[aegis] Root shell via hardened sudo (no password needed; type 'exit' to return)");
            }
        }

        let mut stream = match UnixStream::connect(SUDO_SOCK_PATH) {
            Ok(s) => s,
            Err(e) => {
                drop(termios_guard);
                eprintln!("aegis-sudo: cannot connect to {SUDO_SOCK_PATH}: {e}");
                return 1;
            }
        };

        install_signal_handlers(use_pty);

        // Pass stdin/stdout/stderr over SCM_RIGHTS alongside 1-byte header, then send JSON line.
        let exchange_res = if use_pty {
            perform_sudo_pty_exchange(&mut stream, &[0, 1, 2], line.as_bytes(), || {
                if parsed.interactive_root_shell {
                    eprintln!(
                        "[aegis] Root shell via hardened sudo (no password needed; type 'exit' to return)"
                    );
                }
                termios_guard.enter_raw_mode();
            })
        } else {
            perform_sudo_exchange(&mut stream, &[0, 1, 2], line.as_bytes())
        };

        // Explicitly restore cooked outer TTY BEFORE printing any error message!
        drop(termios_guard);

        match exchange_res {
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

        #[test]
        fn pty_exchange_skips_raw_mode_on_policy_denial_and_completes_two_step_ack() {
            use std::io::Read;

            // Case 1: Server replies JSON error directly ('{') -> on_pty_ready MUST NOT be called!
            let (mut c1, mut s1) = UnixStream::pair().unwrap();
            let denied = SudoProxyResponse {
                ok: false,
                exit_code: 1,
                error: Some("denied".into()),
            };
            let mut raw = serde_json::to_string(&denied).unwrap();
            raw.push('\n');
            s1.write_all(raw.as_bytes()).unwrap();
            let _ = s1.shutdown(Shutdown::Both);
            let mut entered_raw = false;
            let got1 = perform_sudo_pty_exchange(&mut c1, &[0, 1, 2], b"{}\n", || {
                entered_raw = true;
            })
            .unwrap();
            assert!(!entered_raw);
            assert!(!got1.ok);
            assert_eq!(got1.error.as_deref(), Some("denied"));

            // Case 2: Server replies 0x06 -> client calls on_pty_ready, replies 0x06 -> receives OK JSON!
            let (mut c2, mut s2) = UnixStream::pair().unwrap();
            let srv_t = std::thread::spawn(move || {
                // Consume 1-byte SCM_RIGHTS boundary ('S') and 3-byte request line ("{}\n")
                let mut hdr = [0u8; 1];
                s2.read_exact(&mut hdr).unwrap();
                let mut req_bytes = [0u8; 3];
                s2.read_exact(&mut req_bytes).unwrap();
                s2.write_all(&[SUDO_PTY_ACK]).unwrap();
                let mut client_ack = [0u8; 1];
                s2.read_exact(&mut client_ack).unwrap();
                assert_eq!(client_ack[0], SUDO_PTY_ACK);
                let ok_resp = SudoProxyResponse {
                    ok: true,
                    exit_code: 0,
                    error: None,
                };
                let mut line = serde_json::to_string(&ok_resp).unwrap();
                line.push('\n');
                s2.write_all(line.as_bytes()).unwrap();
            });
            let mut entered_raw_2 = false;
            let got2 = perform_sudo_pty_exchange(&mut c2, &[0, 1, 2], b"{}\n", || {
                entered_raw_2 = true;
            })
            .unwrap();
            srv_t.join().unwrap();
            assert!(entered_raw_2);
            assert!(got2.ok);
            assert_eq!(got2.exit_code, 0);
        }

        #[test]
        fn termios_guard_stays_inactive_when_deferred_or_non_tty() {
            let deferred = TermiosGuard::capture_stdin(false);
            assert!(!deferred.active);
            drop(deferred);
        }

        #[test]
        fn non_pty_exchange_preserves_unread_stdin_bytes() {
            use std::io::Read;

            let mut pipe_fds = [-1i32; 2];
            assert_eq!(unsafe { libc::pipe(pipe_fds.as_mut_ptr()) }, 0);
            let pasted = b"echo LINE2\nsudo whoami\necho LINE4\n";
            let written = unsafe {
                libc::write(
                    pipe_fds[1],
                    pasted.as_ptr() as *const libc::c_void,
                    pasted.len(),
                )
            };
            assert_eq!(written, pasted.len() as isize);

            let (mut client, mut server) = UnixStream::pair().unwrap();
            let srv_t = std::thread::spawn(move || {
                let mut hdr = [0u8; 1];
                server.read_exact(&mut hdr).unwrap();
                let mut req_bytes = [0u8; 3];
                server.read_exact(&mut req_bytes).unwrap();
                let ok_resp = SudoProxyResponse {
                    ok: true,
                    exit_code: 0,
                    error: None,
                };
                let mut line = serde_json::to_string(&ok_resp).unwrap();
                line.push('\n');
                server.write_all(line.as_bytes()).unwrap();
            });

            let resp =
                perform_sudo_exchange(&mut client, &[pipe_fds[0], 1, 2], b"{}\n").unwrap();
            srv_t.join().unwrap();
            assert!(resp.ok);
            assert_eq!(resp.exit_code, 0);

            let mut remaining = vec![0u8; pasted.len()];
            let n = unsafe {
                libc::read(
                    pipe_fds[0],
                    remaining.as_mut_ptr() as *mut libc::c_void,
                    remaining.len(),
                )
            };
            unsafe {
                libc::close(pipe_fds[0]);
                libc::close(pipe_fds[1]);
            }
            assert_eq!(n, pasted.len() as isize);
            assert_eq!(remaining.as_slice(), pasted);
        }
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
