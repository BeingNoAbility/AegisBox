//! aegis-init: Minimal static 16KB Bionic supervisor/reaper for AegisBox containers.
//!
//! Two operating modes:
//! 1. **Desktop Subreaper Mode** (zero arguments):
//!    - Runs as UID `60000+inst_id` inside the isolated container Mount NS.
//!    - Sets `PR_SET_CHILD_SUBREAPER`, writes `/run/aegis/init.ready`, and reaps orphaned
//!      child processes with zero idle polling (`sigsuspend` + `WNOHANG`) until `SIGTERM`/`SIGINT`.
//! 2. **OCI Supervisor Mode** (`--oci-log <path> [--workdir <dir>] -- <cmd> [args...]`):
//!    - Sets `PR_SET_CHILD_SUBREAPER`, spawns `<cmd> [args...]` in its own process group (`setpgid(0,0)`),
//!      streams combined `stdout`+`stderr` into a size-capped log file (2 MiB rotation to `<path>.1`),
//!      forwards `SIGTERM`/`SIGINT` to the workload process group, reaps all zombies, and exits
//!      with the primary workload's exact exit code!

#[cfg(unix)]
mod unix_impl {
    use std::env;
    use std::ffi::CString;
    use std::fs::{self, File, OpenOptions};
    use std::io::Write;
    use std::os::unix::ffi::OsStrExt;
    use std::path::Path;
    use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};

    const OCI_LOG_MAX_BYTES: u64 = 2 * 1024 * 1024; // 2 MiB cap per log file

    static SHUTDOWN: AtomicBool = AtomicBool::new(false);
    static FORWARD_SIG: AtomicI32 = AtomicI32::new(0);
    static CHILD_PGID: AtomicI32 = AtomicI32::new(0);

    extern "C" fn handle_shutdown(sig: libc::c_int) {
        SHUTDOWN.store(true, Ordering::SeqCst);
        FORWARD_SIG.store(sig, Ordering::SeqCst);
        let pg = CHILD_PGID.load(Ordering::SeqCst);
        if pg > 0 {
            unsafe {
                let _ = libc::kill(-pg, sig);
            }
        }
    }

    extern "C" fn handle_sigchld(_sig: libc::c_int) {
        // Wakes sigsuspend() or poll() cleanly when a child exits.
    }

    fn install_handler(sig: libc::c_int, handler: extern "C" fn(libc::c_int)) {
        unsafe {
            let mut sa: libc::sigaction = std::mem::zeroed();
            sa.sa_sigaction = handler as *const () as libc::sighandler_t;
            libc::sigemptyset(&mut sa.sa_mask);
            sa.sa_flags = 0;
            let _ = libc::sigaction(sig, &sa, std::ptr::null_mut());
        }
    }

    fn run_desktop_subreaper() -> i32 {
        unsafe {
            // Become subreaper so orphaned container processes reparent here even without PID_NS.
            let _ = libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
        }
        install_handler(libc::SIGTERM, handle_shutdown);
        install_handler(libc::SIGINT, handle_shutdown);
        install_handler(libc::SIGCHLD, handle_sigchld);

        // Write sentinel ready file in /run/aegis/init.ready (pre-owned by lane_a_uid).
        let _ = fs::write("/run/aegis/init.ready", format!("{}\n", std::process::id()));

        // Block SIGTERM/SIGINT/SIGCHLD and use atomic sigsuspend() so no signal can be lost between check & sleep!
        let mut block_mask: libc::sigset_t = unsafe { std::mem::zeroed() };
        let mut empty_mask: libc::sigset_t = unsafe { std::mem::zeroed() };
        unsafe {
            libc::sigemptyset(&mut block_mask);
            libc::sigemptyset(&mut empty_mask);
            libc::sigaddset(&mut block_mask, libc::SIGTERM);
            libc::sigaddset(&mut block_mask, libc::SIGINT);
            libc::sigaddset(&mut block_mask, libc::SIGCHLD);
            let _ = libc::sigprocmask(libc::SIG_BLOCK, &block_mask, std::ptr::null_mut());
        }

        // Zero-wakeup race-free reap loop until SIGTERM/SIGINT.
        while !SHUTDOWN.load(Ordering::SeqCst) {
            loop {
                let mut status: libc::c_int = 0;
                let pid = unsafe { libc::waitpid(-1, &mut status, libc::WNOHANG) };
                if pid <= 0 {
                    break;
                }
            }
            if SHUTDOWN.load(Ordering::SeqCst) {
                break;
            }
            unsafe {
                // Atomically unblocks SIGTERM/SIGINT/SIGCHLD and sleeps with 0 wakeups until one arrives
                let _ = libc::sigsuspend(&empty_mask);
            }
        }

        // Forward SIGTERM to our own process group on shutdown (safe: Lane A is setsid + UID 60000+id).
        unsafe {
            let _ = libc::kill(0, libc::SIGTERM);
        }
        0
    }

    fn open_oci_log(path: &str) -> Option<(File, u64)> {
        let f = OpenOptions::new()
            .create(true)
            .append(true)
            .open(path)
            .ok()?;
        let size = f.metadata().map(|m| m.len()).unwrap_or(0);
        Some((f, size))
    }

    fn write_rotated_log(log_path: &str, log_opt: &mut Option<(File, u64)>, data: &[u8]) {
        if data.is_empty() {
            return;
        }
        if let Some((ref mut file, ref mut written)) = log_opt {
            if *written + (data.len() as u64) > OCI_LOG_MAX_BYTES {
                let _ = file.flush();
                let backup = format!("{log_path}.1");
                if fs::rename(log_path, &backup).is_ok() {
                    *log_opt = open_oci_log(log_path);
                } else {
                    // Non-root OCI user inside 0755 App-owned host_socket_dir: truncate in-place cleanly!
                    let _ = file.set_len(0);
                    *written = 0;
                }
            }
        }
        if let Some((ref mut file, ref mut written)) = log_opt {
            if file.write_all(data).is_ok() {
                *written = written.saturating_add(data.len() as u64);
            }
        }
    }

    fn resolve_exec_candidates(cmd: &str) -> Vec<CString> {
        if cmd.contains('/') {
            return CString::new(cmd).into_iter().collect();
        }
        let path_env = env::var("PATH")
            .unwrap_or_else(|_| "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".into());
        let mut out = Vec::new();
        for dir in path_env.split(':').filter(|d| !d.is_empty()) {
            let full = format!("{}/{}", dir.trim_end_matches('/'), cmd);
            if let Ok(c) = CString::new(full) {
                out.push(c);
            }
        }
        if let Ok(c) = CString::new(cmd) {
            out.push(c);
        }
        out
    }

    fn run_oci_supervisor(log_path: &str, workdir: Option<&str>, cmd_argv: &[String]) -> i32 {
        if cmd_argv.is_empty() || cmd_argv[0].is_empty() {
            let _ = fs::write(log_path, b"[aegis-init] error: empty OCI command\n");
            return 126;
        }

        unsafe {
            let _ = libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
        }
        install_handler(libc::SIGTERM, handle_shutdown);
        install_handler(libc::SIGINT, handle_shutdown);
        install_handler(libc::SIGCHLD, handle_sigchld);

        let _ = fs::write("/run/aegis/init.ready", format!("{}\n", std::process::id()));

        let mut pipe_fds = [0i32; 2];
        if unsafe { libc::pipe2(pipe_fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            let _ = fs::write(log_path, b"[aegis-init] error: pipe2 failed\n");
            return 1;
        }

        let candidates = resolve_exec_candidates(&cmd_argv[0]);
        let c_args: Vec<CString> = cmd_argv
            .iter()
            .map(|s| CString::new(s.as_str()).unwrap_or_else(|_| CString::new("").unwrap()))
            .collect();
        let c_workdir = workdir
            .filter(|w| !w.is_empty())
            .and_then(|w| CString::new(w).ok());

        let child = unsafe { libc::fork() };
        if child < 0 {
            unsafe {
                libc::close(pipe_fds[0]);
                libc::close(pipe_fds[1]);
            }
            let _ = fs::write(log_path, b"[aegis-init] error: fork OCI workload failed\n");
            return 1;
        }

        if child == 0 {
            unsafe {
                // Place OCI workload in its own process group so SIGTERM/SIGINT forward cleanly to all workers!
                let _ = libc::setpgid(0, 0);
                libc::close(pipe_fds[0]);
                let devnull = libc::open(b"/dev/null\0".as_ptr() as *const libc::c_char, libc::O_RDONLY);
                if devnull >= 0 {
                    let _ = libc::dup2(devnull, 0);
                    if devnull > 2 {
                        libc::close(devnull);
                    }
                }
                let _ = libc::dup2(pipe_fds[1], 1);
                let _ = libc::dup2(pipe_fds[1], 2);
                if pipe_fds[1] > 2 {
                    libc::close(pipe_fds[1]);
                }
                if let Some(ref wd) = c_workdir {
                    let _ = libc::chdir(wd.as_ptr());
                }
            }
            let mut ptrs: Vec<*const libc::c_char> = c_args.iter().map(|s| s.as_ptr()).collect();
            ptrs.push(std::ptr::null());

            for cand in &candidates {
                unsafe {
                    if libc::access(cand.as_ptr(), libc::X_OK) == 0 {
                        libc::execv(cand.as_ptr(), ptrs.as_ptr());
                    }
                }
            }
            for cand in &candidates {
                unsafe {
                    libc::execv(cand.as_ptr(), ptrs.as_ptr());
                }
            }
            let msg = format!(
                "[aegis-init] exec '{}' failed: {}\n",
                cmd_argv[0],
                std::io::Error::last_os_error()
            );
            unsafe {
                let _ = libc::write(2, msg.as_ptr() as *const libc::c_void, msg.len());
                libc::_exit(127);
            }
        }

        // Parent supervisor
        CHILD_PGID.store(child, Ordering::SeqCst);
        unsafe {
            let _ = libc::setpgid(child, child);
            libc::close(pipe_fds[1]);
            // Set read end non-blocking so poll() drives both log reading and zombie reaping!
            let flags = libc::fcntl(pipe_fds[0], libc::F_GETFL);
            if flags >= 0 {
                let _ = libc::fcntl(pipe_fds[0], libc::F_SETFL, flags | libc::O_NONBLOCK);
            }
        }

        // If shutdown signal arrived right before CHILD_PGID was stored, forward it immediately
        if SHUTDOWN.load(Ordering::SeqCst) {
            let sig = FORWARD_SIG.load(Ordering::SeqCst);
            if sig > 0 {
                unsafe { let _ = libc::kill(-child, sig); }
            }
        }

        // Ensure parent directory of log exists
        if let Some(parent) = Path::new(log_path).parent() {
            let _ = fs::create_dir_all(parent);
        }
        let mut log_opt = open_oci_log(log_path);
        let start_banner = format!(
            "[aegis-init] started pid={child} cmd={}\n",
            cmd_argv.join(" ")
        );
        write_rotated_log(log_path, &mut log_opt, start_banner.as_bytes());

        let mut primary_exit_code: Option<i32> = None;
        let mut pipe_open = true;
        let mut buf = [0u8; 8192];

        loop {
            // Reap any exited children (both primary workload & reparented orphans!)
            loop {
                let mut st: libc::c_int = 0;
                let w = unsafe { libc::waitpid(-1, &mut st, libc::WNOHANG) };
                if w <= 0 {
                    break;
                }
                if w == child {
                    let code = if libc::WIFEXITED(st) {
                        libc::WEXITSTATUS(st)
                    } else if libc::WIFSIGNALED(st) {
                        128 + libc::WTERMSIG(st)
                    } else {
                        1
                    };
                    primary_exit_code = Some(code);
                }
            }

            // Drain available log bytes
            if pipe_open {
                loop {
                    let n = unsafe {
                        libc::read(
                            pipe_fds[0],
                            buf.as_mut_ptr() as *mut libc::c_void,
                            buf.len(),
                        )
                    };
                    if n > 0 {
                        write_rotated_log(log_path, &mut log_opt, &buf[..n as usize]);
                    } else if n == 0 {
                        pipe_open = false;
                        break;
                    } else {
                        let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                        if err == libc::EAGAIN || err == libc::EWOULDBLOCK || err == libc::EINTR {
                            break;
                        }
                        pipe_open = false;
                        break;
                    }
                }
            }

            if primary_exit_code.is_some() && !pipe_open {
                break;
            }

            if pipe_open {
                let mut pfd = libc::pollfd {
                    fd: pipe_fds[0],
                    events: libc::POLLIN,
                    revents: 0,
                };
                // 250ms timeout guarantees fast exit once primary exits even if a background grandchild holds stdout open!
                let timeout_ms = if primary_exit_code.is_some() { 50 } else { 250 };
                let _ = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
                if primary_exit_code.is_some() && (pfd.revents & libc::POLLIN) == 0 {
                    break;
                }
            } else {
                // Pipe closed before waitpid saw child exit; sleep briefly until SIGCHLD
                unsafe { libc::usleep(20_000); }
            }
        }

        unsafe {
            libc::close(pipe_fds[0]);
        }

        let code = primary_exit_code.unwrap_or(0);
        let end_banner = format!("[aegis-init] exited code={code}\n");
        write_rotated_log(log_path, &mut log_opt, end_banner.as_bytes());
        if let Some((ref mut f, _)) = log_opt {
            let _ = f.flush();
        }
        // Clean up any remaining sibling workers in workload process group
        let _ = Path::new(log_path).as_os_str().as_bytes();
        unsafe {
            let _ = libc::kill(-child, libc::SIGTERM);
        }
        code
    }

    pub fn run() -> i32 {
        let args: Vec<String> = env::args().collect();
        if args.len() <= 1 {
            return run_desktop_subreaper();
        }

        let mut oci_log: Option<String> = None;
        let mut workdir: Option<String> = None;
        let mut cmd_start: Option<usize> = None;
        let mut i = 1;
        while i < args.len() {
            match args[i].as_str() {
                "--oci-log" if i + 1 < args.len() => {
                    oci_log = Some(args[i + 1].clone());
                    i += 2;
                }
                "--workdir" if i + 1 < args.len() => {
                    workdir = Some(args[i + 1].clone());
                    i += 2;
                }
                "--" => {
                    cmd_start = Some(i + 1);
                    break;
                }
                _ => i += 1,
            }
        }

        if let (Some(log_path), Some(start)) = (oci_log, cmd_start) {
            return run_oci_supervisor(&log_path, workdir.as_deref(), &args[start..]);
        }
        run_desktop_subreaper()
    }
}

fn main() {
    #[cfg(unix)]
    std::process::exit(unix_impl::run());
    #[cfg(not(unix))]
    {
        eprintln!("aegis-init is Linux-only");
        std::process::exit(1);
    }
}
