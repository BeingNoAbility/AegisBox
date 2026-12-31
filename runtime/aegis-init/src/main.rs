//! aegis-init: Minimal static 16KB Bionic supervisor/reaper for AegisBox containers.
//!
//! Two operating modes:
//! 1. **Desktop Subreaper Mode** (zero arguments):
//!    - Runs as UID `60000+inst_id` inside the isolated container Mount NS.
//!    - Sets `PR_SET_CHILD_SUBREAPER`, writes `/run/aegis/init.ready`, and reaps orphaned
//!      child processes with zero idle polling (`sigsuspend` + `WNOHANG`) until `SIGTERM`/`SIGINT`.
//! 2. **OCI Supervisor Mode** (`--oci-log <path> [--workdir <dir>] -- <cmd> [args...]`):
//!    - Sets `PR_SET_CHILD_SUBREAPER`, spawns `<cmd> [args...]` in its own process group (`setpgid(0,0)`),
//!      opens pre-created `<path>` strictly with `O_NOFOLLOW | O_APPEND` + `fstat(S_ISREG)` and rotates
//!      at 2 MiB strictly via in-place `ftruncate(0)` (preserving the App-owned `app_data_file` MCS inode
//!      so `untrusted_app` never hits SELinux `mlsconstrain` AVC denials -> `M4-P1-2`!).
//!    - Uses a `SIGCHLD` self-pipe for 0 idle wakeups/sec while waiting on stdout + child exit,
//!      forwards `SIGTERM`/`SIGINT` to the workload process group, reaps all zombies, and exits
//!      with the primary workload's exact exit code!

#![cfg_attr(not(test), deny(clippy::unwrap_used, clippy::expect_used, clippy::undocumented_unsafe_blocks))]

//! 3. **On-Demand Audio Bridge Mode** (`--audio-bridge <fifo_path>`):
//!    - Runs inside the desktop `setsid()` PGID as Lane A (`UID 60000+id`) with `PR_SET_DUMPABLE=0`,
//!      forwarding PulseAudio `module-pipe-sink` PCM on-demand to `/run/aegis/host/pulse.sock`.

mod audio_bridge;

#[cfg(unix)]
mod unix_impl {
    use std::env;
    use std::ffi::CString;
    use std::fs::{self, File};
    use std::io::Write;
    use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};
    use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
    use std::time::Duration;

    const OCI_LOG_MAX_BYTES: u64 = 2 * 1024 * 1024; // 2 MiB cap per log file

    static SHUTDOWN: AtomicBool = AtomicBool::new(false);
    static FORWARD_SIG: AtomicI32 = AtomicI32::new(0);
    static CHILD_PGID: AtomicI32 = AtomicI32::new(0);
    static SIGCHLD_WAKE_FD: AtomicI32 = AtomicI32::new(-1);

    extern "C" fn handle_shutdown(sig: libc::c_int) {
        SHUTDOWN.store(true, Ordering::SeqCst);
        FORWARD_SIG.store(sig, Ordering::SeqCst);
        let pg = CHILD_PGID.load(Ordering::SeqCst);
        if pg > 0 {
            // SAFETY: `libc::kill` is async-signal-safe (POSIX.1-2008); `pg > 0` negates without
            // overflow and targets only the OCI workload's dedicated process group (`setpgid(0,0)`).
            unsafe {
                let _ = libc::kill(-pg, sig);
            }
        }
    }

    extern "C" fn handle_sigchld(_sig: libc::c_int) {
        let fd = SIGCHLD_WAKE_FD.load(Ordering::Relaxed);
        if fd >= 0 {
            let b = [1u8];
            // SAFETY: `libc::write` is async-signal-safe (POSIX.1-2008); `b` is a valid 1-byte
            // stack buffer and `SIGCHLD_WAKE_FD` is cleared to `-1` in `SigChldSelfPipe::drop`
            // before closing the self-pipe write descriptor.
            unsafe {
                let _ = libc::write(fd, b.as_ptr() as *const libc::c_void, 1);
            }
        }
    }

    fn install_handler(sig: libc::c_int, handler: extern "C" fn(libc::c_int)) {
        // SAFETY: `libc::sigaction` is a POD C struct valid when zero-initialized; `handler` is
        // an `extern "C" fn(c_int)` performing only async-signal-safe operations, `sa_mask` is
        // cleared via `sigemptyset`, and `oldact` is null.
        unsafe {
            let mut sa: libc::sigaction = std::mem::zeroed();
            sa.sa_sigaction = handler as *const () as libc::sighandler_t;
            libc::sigemptyset(&mut sa.sa_mask);
            sa.sa_flags = libc::SA_RESTART;
            let _ = libc::sigaction(sig, &sa, std::ptr::null_mut());
        }
    }

    struct SigChldSelfPipe {
        read_end: OwnedFd,
        _write_end: OwnedFd,
    }

    impl SigChldSelfPipe {
        fn new() -> Option<Self> {
            let mut fds = [-1i32; 2];
            // SAFETY: `fds` is a valid writable 2-element `c_int` array for `pipe2`.
            let rc = unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) };
            if rc != 0 {
                return None;
            }
            // SAFETY: `pipe2` succeeded, returning two newly created, distinct open descriptors
            // with no other owner; wrapping both in `OwnedFd` guarantees closing on drop.
            let (read_end, write_end) =
                unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) };
            SIGCHLD_WAKE_FD.store(write_end.as_raw_fd(), Ordering::SeqCst);
            Some(Self {
                read_end,
                _write_end: write_end,
            })
        }

        fn read_raw_fd(&self) -> libc::c_int {
            self.read_end.as_raw_fd()
        }
    }

    impl Drop for SigChldSelfPipe {
        fn drop(&mut self) {
            // Clear the atomic wake fd BEFORE Rust drops `_write_end` and `read_end` so
            // `handle_sigchld` can never write to a closed or reused descriptor.
            SIGCHLD_WAKE_FD.store(-1, Ordering::SeqCst);
        }
    }

    fn run_desktop_subreaper() -> i32 {
        // SAFETY: `PR_SET_CHILD_SUBREAPER` takes only scalar integer arguments (`1`) and
        // dereferences no pointers.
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
        // SAFETY: `libc::sigset_t` is a POD C struct valid when zero-initialized; both masks are
        // initialized via `sigemptyset`/`sigaddset` before passing `&block_mask` to `sigprocmask`
        // with a null `oldset` pointer.
        let empty_mask = unsafe {
            let mut block_mask: libc::sigset_t = std::mem::zeroed();
            let mut empty_mask: libc::sigset_t = std::mem::zeroed();
            libc::sigemptyset(&mut block_mask);
            libc::sigemptyset(&mut empty_mask);
            libc::sigaddset(&mut block_mask, libc::SIGTERM);
            libc::sigaddset(&mut block_mask, libc::SIGINT);
            libc::sigaddset(&mut block_mask, libc::SIGCHLD);
            let _ = libc::sigprocmask(libc::SIG_BLOCK, &block_mask, std::ptr::null_mut());
            empty_mask
        };

        // Zero-wakeup race-free reap loop until SIGTERM/SIGINT.
        while !SHUTDOWN.load(Ordering::SeqCst) {
            loop {
                let mut status: libc::c_int = 0;
                // SAFETY: `&mut status` is a valid, aligned writable `c_int` out-parameter.
                let pid = unsafe { libc::waitpid(-1, &mut status, libc::WNOHANG) };
                if pid <= 0 {
                    break;
                }
            }
            if SHUTDOWN.load(Ordering::SeqCst) {
                break;
            }
            // SAFETY: `empty_mask` was initialized via `sigemptyset` above and points to a valid
            // `sigset_t` that atomically unblocks signals while sleeping.
            unsafe {
                // Atomically unblocks SIGTERM/SIGINT/SIGCHLD and sleeps with 0 wakeups until one arrives
                let _ = libc::sigsuspend(&empty_mask);
            }
        }

        // Forward SIGTERM to our own process group on shutdown (safe: Lane A is setsid + UID 60000+id).
        // SAFETY: `kill(0, SIGTERM)` signals only our own container process group (Lane A runs in
        // a dedicated `setsid()` session as UID 60000+id).
        unsafe {
            let _ = libc::kill(0, libc::SIGTERM);
        }
        0
    }

    /// Open the pre-created App-owned + MCS-labeled `oci.log` strictly with `O_NOFOLLOW | O_APPEND`
    /// and verify `fstat(S_ISREG)`. Never creates a fresh root-owned inode without MCS if the file
    /// already exists (and never follows a container-planted symlink!).
    fn open_oci_log_nofollow(path: &str) -> Option<(File, u64)> {
        let cpath = CString::new(path).ok()?;
        // SAFETY: `cpath` is a valid NUL-terminated path string; `open` without `O_CREAT` takes
        // no variadic mode argument and returns either a newly owned fd (`>= 0`) or `-1`.
        let mut fd = unsafe {
            libc::open(
                cpath.as_ptr(),
                libc::O_WRONLY | libc::O_APPEND | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            )
        };
        if fd < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::ENOENT) {
            // SAFETY: `cpath` is a valid NUL-terminated path string; `O_CREAT` requires a variadic
            // mode argument promoted to `c_uint` (`0o644`).
            fd = unsafe {
                libc::open(
                    cpath.as_ptr(),
                    libc::O_WRONLY
                        | libc::O_CREAT
                        | libc::O_APPEND
                        | libc::O_NOFOLLOW
                        | libc::O_CLOEXEC,
                    0o644 as libc::c_uint,
                )
            };
        }
        if fd < 0 {
            return None;
        }
        // SAFETY: `fd >= 0` was just returned by `libc::open` with no other owner; transferring it
        // to `File` ensures automatic closing on drop.
        let f = unsafe { File::from_raw_fd(fd) };
        let meta = f.metadata().ok()?;
        if !meta.is_file() {
            return None;
        }
        Some((f, meta.len()))
    }

    /// Write log data with in-place 2 MiB truncation rotation (`ftruncate(0)`).
    /// Because the file is opened with `O_APPEND`, the kernel automatically writes at offset 0 after
    /// `set_len(0)` with zero sparse holes AND preserves the original App UID + MCS SELinux inode!
    fn write_rotated_log(log_opt: &mut Option<(File, u64)>, data: &[u8]) {
        if data.is_empty() {
            return;
        }
        if let Some((ref mut file, ref mut written)) = log_opt {
            if *written + (data.len() as u64) > OCI_LOG_MAX_BYTES {
                let _ = file.flush();
                if file.set_len(0).is_ok() {
                    *written = 0;
                    let marker = b"[aegis-init] log rotated in-place (2 MiB cap)\n";
                    if file.write_all(marker).is_ok() {
                        *written = marker.len() as u64;
                    }
                }
            }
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
        let mut log_opt = open_oci_log_nofollow(log_path);
        if cmd_argv.is_empty() || cmd_argv[0].is_empty() {
            write_rotated_log(&mut log_opt, b"[aegis-init] error: empty OCI command\n");
            return 126;
        }

        // Self-pipe for SIGCHLD wakeup -> 0 idle wakeups/sec while workload runs!
        let sig_pipe = SigChldSelfPipe::new();

        // SAFETY: `PR_SET_CHILD_SUBREAPER` takes only scalar integer arguments (`1`) and
        // dereferences no pointers.
        unsafe {
            let _ = libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
        }
        install_handler(libc::SIGTERM, handle_shutdown);
        install_handler(libc::SIGINT, handle_shutdown);
        install_handler(libc::SIGCHLD, handle_sigchld);

        let _ = fs::write("/run/aegis/init.ready", format!("{}\n", std::process::id()));

        let mut pipe_fds = [0i32; 2];
        // SAFETY: `pipe_fds` is a valid writable 2-element `c_int` array for `pipe2`.
        let pipe_rc = unsafe { libc::pipe2(pipe_fds.as_mut_ptr(), libc::O_CLOEXEC) };
        if pipe_rc != 0 {
            write_rotated_log(&mut log_opt, b"[aegis-init] error: pipe2 failed\n");
            return 1;
        }

        let candidates = resolve_exec_candidates(&cmd_argv[0]);
        let c_args: Vec<CString> = cmd_argv
            .iter()
            .map(|s| CString::new(s.as_str()).unwrap_or_default())
            .collect();
        let mut ptrs: Vec<*const libc::c_char> = c_args.iter().map(|s| s.as_ptr()).collect();
        ptrs.push(std::ptr::null());
        let c_workdir = workdir
            .filter(|w| !w.is_empty())
            .and_then(|w| CString::new(w).ok());

        // SAFETY: `aegis-init` is strictly single-threaded, so `fork()` cannot inherit locked
        // allocator or stdio mutexes; the child branch invokes only async-signal-safe syscalls on
        // the happy path before `execv` or `_exit(127)`.
        let child = unsafe { libc::fork() };
        if child < 0 {
            // SAFETY: `pipe_fds[0]` and `pipe_fds[1]` were created by `pipe2` above and `fork()`
            // failed, so this parent is their sole owner.
            unsafe {
                libc::close(pipe_fds[0]);
                libc::close(pipe_fds[1]);
            }
            write_rotated_log(&mut log_opt, b"[aegis-init] error: fork OCI workload failed\n");
            return 1;
        }

        if child == 0 {
            // SAFETY: Post-`fork()` child in a single-threaded process; all calls (`setpgid`,
            // `close`, `open` on static `c"/dev/null"`, `dup2`, `chdir` on valid NUL-terminated
            // `CString`) are async-signal-safe and never double-close `pipe_fds`.
            unsafe {
                // Place OCI workload in its own process group so SIGTERM/SIGINT forward cleanly to all workers!
                let _ = libc::setpgid(0, 0);
                libc::close(pipe_fds[0]);
                let devnull = libc::open(c"/dev/null".as_ptr(), libc::O_RDONLY);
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

            for cand in &candidates {
                // SAFETY: `cand` is a valid NUL-terminated `CString`, and `ptrs` is a
                // NUL-terminated argv array whose `CString` buffers remain alive in `c_args`.
                unsafe {
                    if libc::access(cand.as_ptr(), libc::X_OK) == 0 {
                        libc::execv(cand.as_ptr(), ptrs.as_ptr());
                    }
                }
            }
            for cand in &candidates {
                // SAFETY: `cand` is a valid NUL-terminated `CString`, and `ptrs` is a
                // NUL-terminated argv array whose `CString` buffers remain alive in `c_args`.
                unsafe {
                    libc::execv(cand.as_ptr(), ptrs.as_ptr());
                }
            }
            let msg = format!(
                "[aegis-init] exec '{}' failed: {}\n",
                cmd_argv[0],
                std::io::Error::last_os_error()
            );
            // SAFETY: `msg` is a valid readable buffer for `write(2, ...)`; `_exit(127)`
            // terminates the child immediately without running parent `Drop` handlers or stdio flush.
            unsafe {
                let _ = libc::write(2, msg.as_ptr() as *const libc::c_void, msg.len());
                libc::_exit(127);
            }
        }

        // Parent supervisor
        CHILD_PGID.store(child, Ordering::SeqCst);
        // SAFETY: `pipe_fds[0]` and `pipe_fds[1]` were created by `pipe2` above and are uniquely
        // owned in this parent after `fork()`. Closing `pipe_fds[1]` ensures EOF on child exit;
        // wrapping `pipe_fds[0]` in `OwnedFd` guarantees closing once on drop; `setpgid` and
        // `fcntl` operate on the valid child PID and open read descriptor.
        let pipe_read = unsafe {
            let _ = libc::setpgid(child, child);
            libc::close(pipe_fds[1]);
            let read_fd = OwnedFd::from_raw_fd(pipe_fds[0]);
            let flags = libc::fcntl(read_fd.as_raw_fd(), libc::F_GETFL);
            if flags >= 0 {
                let _ = libc::fcntl(
                    read_fd.as_raw_fd(),
                    libc::F_SETFL,
                    flags | libc::O_NONBLOCK,
                );
            }
            read_fd
        };

        if SHUTDOWN.load(Ordering::SeqCst) {
            let sig = FORWARD_SIG.load(Ordering::SeqCst);
            if sig > 0 {
                // SAFETY: `child > 0` targets only the OCI workload's dedicated process group.
                unsafe {
                    let _ = libc::kill(-child, sig);
                }
            }
        }

        let start_banner = format!(
            "[aegis-init] started pid={child} cmd={}\n",
            cmd_argv.join(" ")
        );
        write_rotated_log(&mut log_opt, start_banner.as_bytes());

        let mut primary_exit_code: Option<i32> = None;
        let mut pipe_open = true;
        let mut buf = [0u8; 8192];
        let mut sig_drain = [0u8; 64];
        let sig_read_fd = sig_pipe.as_ref().map(SigChldSelfPipe::read_raw_fd);

        loop {
            // Drain SIGCHLD self-pipe tokens
            if let Some(sfd) = sig_read_fd {
                loop {
                    // SAFETY: `sfd` is borrowed from the live `sig_pipe` and `sig_drain` is a
                    // valid writable 64-byte stack buffer.
                    let drained = unsafe {
                        libc::read(
                            sfd,
                            sig_drain.as_mut_ptr() as *mut libc::c_void,
                            sig_drain.len(),
                        )
                    };
                    if drained <= 0 {
                        break;
                    }
                }
            }

            // Reap any exited children (both primary workload & reparented orphans!)
            loop {
                let mut st: libc::c_int = 0;
                // SAFETY: `&mut st` is a valid, aligned writable `c_int` out-parameter.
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
                    // SAFETY: `pipe_read` is an open owned descriptor and `buf` is a valid
                    // writable 8192-byte stack buffer.
                    let n = unsafe {
                        libc::read(
                            pipe_read.as_raw_fd(),
                            buf.as_mut_ptr() as *mut libc::c_void,
                            buf.len(),
                        )
                    };
                    if n > 0 {
                        write_rotated_log(&mut log_opt, &buf[..n as usize]);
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

            // Event-driven poll (timeout = -1 while alive -> 0 idle wakeups/sec; 50ms drain after primary exits!)
            let timeout_ms = if primary_exit_code.is_some() {
                50
            } else if sig_read_fd.is_some() {
                -1
            } else {
                250
            };
            let mut pfds = [
                libc::pollfd {
                    fd: -1,
                    events: 0,
                    revents: 0,
                },
                libc::pollfd {
                    fd: -1,
                    events: 0,
                    revents: 0,
                },
            ];
            let mut nfds = 0usize;
            if pipe_open {
                pfds[nfds] = libc::pollfd {
                    fd: pipe_read.as_raw_fd(),
                    events: libc::POLLIN,
                    revents: 0,
                };
                nfds += 1;
            }
            if let Some(sfd) = sig_read_fd {
                pfds[nfds] = libc::pollfd {
                    fd: sfd,
                    events: libc::POLLIN,
                    revents: 0,
                };
                nfds += 1;
            }
            if nfds > 0 {
                // SAFETY: `pfds` holds `nfds` (`1..=2`) initialized `libc::pollfd` entries
                // referencing open descriptors (`pipe_read` and/or `sig_pipe`).
                let _ = unsafe { libc::poll(pfds.as_mut_ptr(), nfds as libc::nfds_t, timeout_ms) };
                if pipe_open && primary_exit_code.is_some() && (pfds[0].revents & libc::POLLIN) == 0
                {
                    break;
                }
            } else {
                std::thread::sleep(Duration::from_millis(20));
            }
        }

        drop(sig_pipe);
        drop(pipe_read);

        let code = primary_exit_code.unwrap_or(0);
        let end_banner = format!("[aegis-init] exited code={code}\n");
        write_rotated_log(&mut log_opt, end_banner.as_bytes());
        if let Some((ref mut f, _)) = log_opt {
            let _ = f.flush();
        }
        // SAFETY: `child > 0` targets only the OCI workload's dedicated process group on teardown.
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
        let mut audio_fifo: Option<String> = None;
        let mut i = 1;
        while i < args.len() {
            match args[i].as_str() {
                "--audio-bridge" if i + 1 < args.len() => {
                    audio_fifo = Some(args[i + 1].clone());
                    i += 2;
                }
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

        if let Some(fifo_path) = audio_fifo {
            return crate::audio_bridge::unix_bridge::run_audio_bridge(&fifo_path);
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
