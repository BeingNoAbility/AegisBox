//! aegis-sudo: Non-SUID sudo proxy for AegisBox Lane A -> Lane B elevation.
//! Connects to /run/aegis/sudo.sock, passes stdin/stdout/stderr FDs over SCM_RIGHTS,
//! and delegates execution to aegisd (which authenticates SO_PEERCRED == 60000+inst_id
//! and spawns a hardened Lane B UID 0 process with Landlock / 4-branch SECCOMP USER_NOTIF).

#[cfg(unix)]
mod unix_impl {
    use aegis_proto::{SudoProxyRequest, SudoProxyResponse};
    use std::env;
    use std::io::{self, BufRead, BufReader, ErrorKind, Write};
    use std::os::unix::io::AsRawFd;
    use std::os::unix::net::UnixStream;

    const SUDO_SOCK_PATH: &str = "/run/aegis/sudo.sock";

    fn send_fds(sock_fd: i32, fds: &[i32; 3], payload: &[u8]) -> io::Result<()> {
        let mut iov = libc::iovec {
            iov_base: payload.as_ptr() as *mut libc::c_void,
            iov_len: payload.len(),
        };

        let cmsg_space = unsafe { libc::CMSG_SPACE(std::mem::size_of::<[i32; 3]>() as u32) } as usize;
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

    fn try_read_sudo_response(stream: &UnixStream) -> Result<SudoProxyResponse, String> {
        let mut reader = BufReader::new(stream);
        let mut resp_line = String::new();
        reader
            .read_line(&mut resp_line)
            .map_err(|e| format!("read response failed: {e}"))?;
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
                if let Ok(resp) = try_read_sudo_response(stream) {
                    return Ok(resp);
                }
            }
            return Err(format!("fd handoff failed: sendmsg failed: {e}"));
        }
        if let Err(e) = stream.write_all(req_line) {
            if matches!(e.kind(), ErrorKind::BrokenPipe | ErrorKind::ConnectionReset) {
                if let Ok(resp) = try_read_sudo_response(stream) {
                    return Ok(resp);
                }
            }
            return Err(format!("write request failed: {e}"));
        }
        try_read_sudo_response(stream)
    }

    pub fn run() -> i32 {
        let mut args: Vec<String> = env::args().skip(1).collect();
        // Strip common sudo flags (-E, -H, -i, -s, --) cleanly for MVP UX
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
                args.push("/bin/sh".into());
            } else {
                eprintln!("Usage: sudo <command> [args...]");
                return 2;
            }
        }

        let cwd = env::current_dir()
            .map(|p| p.to_string_lossy().into_owned())
            .unwrap_or_else(|_| "/".into());

        let safe_env: Vec<String> = env::vars()
            .filter(|(k, _)| {
                matches!(
                    k.as_str(),
                    "TERM" | "COLORTERM" | "LANG" | "LC_ALL" | "TZ" | "HTTP_PROXY" | "HTTPS_PROXY" | "http_proxy" | "https_proxy" | "NO_PROXY" | "no_proxy" | "DEBIAN_FRONTEND"
                )
            })
            .map(|(k, v)| format!("{k}={v}"))
            .collect();

        let req = SudoProxyRequest {
            argv: args,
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

        let mut stream = match UnixStream::connect(SUDO_SOCK_PATH) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("aegis-sudo: cannot connect to {SUDO_SOCK_PATH}: {e}");
                return 1;
            }
        };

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

fn main() {
    #[cfg(unix)]
    std::process::exit(unix_impl::run());
    #[cfg(not(unix))]
    {
        eprintln!("aegis-sudo is Linux-only");
        std::process::exit(1);
    }
}
