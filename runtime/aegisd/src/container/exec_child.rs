//! Post-fork child execution inside container namespaces (`exec_child_in_container`)
//! and strictly single-threaded, async-signal-safe L3 Landlock ABI v6 shared-domain `aegis-anchor`.

use aegis_proto::{ProbeReport, SecurityTier};
use std::collections::HashMap;
use std::os::unix::io::{AsFd, AsRawFd, FromRawFd, IntoRawFd, OwnedFd, RawFd};
use std::sync::atomic::{AtomicI32, Ordering};

use crate::caps::{
    close_fds_from, drop_to_lane_a, drop_to_lane_a_async_safe, drop_to_lane_b,
    drop_to_lane_b_async_safe, drop_to_lane_b_oci, max_cap, set_non_dumpable,
};
use crate::landlock::apply_container_landlock;
use crate::seccomp::{install_seccomp, CompiledSeccompFilter, SeccompProfile};
use crate::sys::{
    chdir, dup2_raw, mount, pipe2_cloexec, prctl, setsid, unshare, waitpid_status,
    write_all_fd as sys_write_all_fd,
};
use crate::unix_util::{
    drain_pipe, read_line_fd, recv_3_fds, recv_single_fd, send_fds_raw, send_single_fd,
    write_all_fd,
};

use super::exec::{do_execve_prepared, prepare_exec, PreparedExec};
use super::mounts::{enter_ns, mask_host_uid0_proc_dirs, mount_hardened_proc};
use super::{wait_status_to_exit_code, SpawnHandle, RLIMIT_NPROC_DEFAULT};

static ANCHOR_SIGCHLD_WR: AtomicI32 = AtomicI32::new(-1);

extern "C" fn anchor_sigchld_handler(_sig: libc::c_int) {
    let fd = ANCHOR_SIGCHLD_WR.load(Ordering::Relaxed);
    if fd >= 0 {
        // SAFETY: `libc::write` is POSIX async-signal-safe; `b"C"` is static, `fd` is non-blocking,
        // and `AnchorSigChldPipe::drop` clears `ANCHOR_SIGCHLD_WR` to `-1` before closing `fd`.
        unsafe {
            let _ = libc::write(fd, b"C".as_ptr().cast::<libc::c_void>(), 1);
        }
    }
}

struct AnchorSigChldPipe {
    rd: OwnedFd,
    _wr: OwnedFd,
}

impl AnchorSigChldPipe {
    fn install() -> std::io::Result<Self> {
        let mut fds = [-1 as libc::c_int; 2];
        // SAFETY: `fds` points to 2 writable `c_int` slots populated by `pipe2`.
        if unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_NONBLOCK | libc::O_CLOEXEC) } != 0 {
            return Err(std::io::Error::last_os_error());
        }
        // SAFETY: `pipe2` succeeded and returned two newly created, distinct owned FDs.
        let (rd, wr) = unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) };
        ANCHOR_SIGCHLD_WR.store(wr.as_raw_fd(), Ordering::SeqCst);
        // SAFETY: `libc::sigaction` is a POD C struct valid when zeroed; `anchor_sigchld_handler`
        // is an `extern "C"` async-signal-safe handler with empty `sa_mask` and null `oldact`.
        unsafe {
            let mut sa: libc::sigaction = std::mem::zeroed();
            sa.sa_sigaction = anchor_sigchld_handler as *const () as libc::sighandler_t;
            libc::sigemptyset(&mut sa.sa_mask);
            sa.sa_flags = libc::SA_RESTART | libc::SA_NOCLDSTOP;
            if libc::sigaction(libc::SIGCHLD, &sa, std::ptr::null_mut()) != 0 {
                let err = std::io::Error::last_os_error();
                ANCHOR_SIGCHLD_WR.store(-1, Ordering::SeqCst);
                return Err(err);
            }
        }
        Ok(Self { rd, _wr: wr })
    }
}

impl Drop for AnchorSigChldPipe {
    fn drop(&mut self) {
        ANCHOR_SIGCHLD_WR.store(-1, Ordering::SeqCst);
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
struct AnchorSpawnReq {
    lane_b: bool,
    argv: Vec<String>,
    cwd: String,
    env: Vec<String>,
    set_ctty: bool,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct AnchorSpawnResp {
    pid: i32,
    error: Option<String>,
}

struct AnchorLoopCtx {
    ctrl_fd: RawFd,
    lane_a_uid: u32,
    last_cap: u32,
    lane_a_seccomp: Result<CompiledSeccompFilter, String>,
    lane_b_seccomp: Result<CompiledSeccompFilter, String>,
}

struct AnchorChildArgs<'a> {
    stdio_fds: [RawFd; 3],
    set_ctty: bool,
    lane_b: bool,
    lane_a_uid: u32,
    last_cap: u32,
    seccomp_filter: &'a CompiledSeccompFilter,
    prepared: &'a PreparedExec,
    ptr_args: &'a [*const libc::c_char],
    ptr_envs: &'a [*const libc::c_char],
}

fn anchor_child_fail(msg: &[u8]) -> ! {
    // SAFETY: Post-fork child writes a static error to FD 2 and terminates via `_exit(126)`.
    unsafe {
        let _ = libc::write(2, msg.as_ptr().cast::<libc::c_void>(), msg.len());
        libc::_exit(126);
    }
}

fn exec_anchor_child(args: AnchorChildArgs<'_>) -> ! {
    // SAFETY: Single-threaded post-`fork()` child resets `SIGCHLD`, relocates stdio via
    // `F_DUPFD_CLOEXEC >= 10` before `dup2` onto 0/1/2 (preventing FD overlap), optionally sets
    // controlling TTY, and closes all FDs `>= 3` with zero heap allocations.
    unsafe {
        libc::signal(libc::SIGCHLD, libc::SIG_DFL);
        let _ = setsid();
        let s0 = libc::fcntl(args.stdio_fds[0], libc::F_DUPFD_CLOEXEC, 10);
        let s1 = libc::fcntl(args.stdio_fds[1], libc::F_DUPFD_CLOEXEC, 10);
        let s2 = libc::fcntl(args.stdio_fds[2], libc::F_DUPFD_CLOEXEC, 10);
        let _ = dup2_raw(if s0 >= 0 { s0 } else { args.stdio_fds[0] }, 0);
        let _ = dup2_raw(if s1 >= 0 { s1 } else { args.stdio_fds[1] }, 1);
        let _ = dup2_raw(if s2 >= 0 { s2 } else { args.stdio_fds[2] }, 2);
        if args.set_ctty {
            let _ = libc::ioctl(0, libc::TIOCSCTTY as _, 0);
        }
    }
    close_fds_from(3);

    if args.lane_b {
        // Drop CAP_SETPCAP retained by aegis-anchor before running Lane B guest code!
        if drop_to_lane_b_async_safe(args.last_cap).is_err() {
            anchor_child_fail(b"aegis-anchor: drop_to_lane_b failed\n");
        }
    } else if drop_to_lane_a_async_safe(args.lane_a_uid, &[args.lane_a_uid, 3003], args.last_cap)
        .is_err()
    {
        anchor_child_fail(b"aegis-anchor: drop_to_lane_a failed\n");
    }
    if args.seccomp_filter.install_raw() < 0 {
        anchor_child_fail(b"aegis-anchor: seccomp install failed\n");
    }

    if chdir(&args.prepared.cwd_c).is_err() {
        let _ = chdir(c"/");
    }
    for prog_c in &args.prepared.candidates {
        // SAFETY: `prog_c`, `ptr_args`, and `ptr_envs` are pre-built NUL-terminated pointers
        // backed by `args.prepared` (alive for the entire child lifetime).
        unsafe {
            if libc::access(prog_c.as_ptr(), libc::X_OK) == 0 {
                libc::execve(prog_c.as_ptr(), args.ptr_args.as_ptr(), args.ptr_envs.as_ptr());
            }
        }
    }
    for prog_c in &args.prepared.candidates {
        // SAFETY: Same pre-built NUL-terminated pointer invariants as above.
        unsafe {
            libc::execve(prog_c.as_ptr(), args.ptr_args.as_ptr(), args.ptr_envs.as_ptr());
        }
    }
    anchor_child_fail(b"aegis-anchor: command not found or execve failed\n");
}

fn send_anchor_resp(ctrl_fd: RawFd, wait_rd: Option<OwnedFd>, pid: i32, error: Option<String>) {
    // Always deliver an FD (closed dummy pipe or FD 0 fallback under EMFILE) so
    // `spawn_via_l3_anchor`'s `recv_single_fd` never blocks indefinitely.
    if let Some(fd) = wait_rd {
        let _ = send_single_fd(ctrl_fd, fd.as_raw_fd());
    } else if let Ok((d_rd, d_wr)) = pipe2_cloexec() {
        drop(d_wr);
        let _ = send_single_fd(ctrl_fd, d_rd.as_raw_fd());
    } else {
        let _ = send_single_fd(ctrl_fd, 0);
    }
    let resp = AnchorSpawnResp { pid, error };
    if let Ok(mut s) = serde_json::to_string(&resp) {
        s.push('\n');
        let _ = write_all_fd(ctrl_fd, s.as_bytes());
    }
}

fn reap_pending_children(pending: &mut HashMap<i32, OwnedFd>) {
    loop {
        match waitpid_status(-1, libc::WNOHANG) {
            Ok((pid, status)) if pid > 0 => {
                if let Some(wait_wr) = pending.remove(&pid) {
                    let code = wait_status_to_exit_code(status);
                    let _ = sys_write_all_fd(wait_wr.as_fd(), &code.to_ne_bytes());
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            _ => break,
        }
    }
}

fn handle_anchor_spawn_request(ctx: &AnchorLoopCtx, pending: &mut HashMap<i32, OwnedFd>) -> bool {
    let Ok(raw_fds) = recv_3_fds(ctx.ctrl_fd) else { return false };
    // SAFETY: `recv_3_fds` returns 3 distinct, freshly received, exclusively owned FDs.
    let fds = unsafe { raw_fds.map(|fd| OwnedFd::from_raw_fd(fd)) };
    let Ok(line) = read_line_fd(ctx.ctrl_fd) else { return false };

    let pre = (|| -> Result<_, String> {
        let req: AnchorSpawnReq = serde_json::from_str(line.trim()).map_err(|e| e.to_string())?;
        let prepared = prepare_exec(&req.argv, &req.cwd, &req.env, req.lane_b, ctx.lane_a_uid)?;
        let seccomp_res = if req.lane_b { &ctx.lane_b_seccomp } else { &ctx.lane_a_seccomp };
        let seccomp_filter = seccomp_res.as_ref().map_err(Clone::clone)?;
        let (wait_rd, wait_wr) = pipe2_cloexec().map_err(|e| format!("pipe2 failed: {e}"))?;
        Ok((req, prepared, seccomp_filter, wait_rd, wait_wr))
    })();
    let (req, prepared, seccomp_filter, wait_rd, wait_wr) = match pre {
        Ok(v) => v,
        Err(e) => {
            drop(fds);
            send_anchor_resp(ctx.ctrl_fd, None, -1, Some(e));
            return true;
        }
    };

    // Pre-build `execve` argv/envp pointer tables strictly BEFORE `fork()` (zero child allocs).
    let mut ptr_args: Vec<*const libc::c_char> = prepared.c_args.iter().map(|s| s.as_ptr()).collect();
    ptr_args.push(std::ptr::null());
    let mut ptr_envs: Vec<*const libc::c_char> = prepared.c_envs.iter().map(|s| s.as_ptr()).collect();
    ptr_envs.push(std::ptr::null());

    // SAFETY: `aegis-anchor` is strictly single-threaded (`SIGCHLD` reaps via self-pipe + `poll`),
    // all exec/seccomp/cap data are pre-built before `fork()`, and the child branch immediately
    // diverges into `exec_anchor_child` (`execve`/`_exit(126)`) without touching parent destructors.
    let child = unsafe { libc::fork() };
    if child == 0 {
        let raw_stdio = fds.map(IntoRawFd::into_raw_fd);
        let _ = wait_rd.into_raw_fd();
        let _ = wait_wr.into_raw_fd();
        exec_anchor_child(AnchorChildArgs {
            stdio_fds: raw_stdio,
            set_ctty: req.set_ctty,
            lane_b: req.lane_b,
            lane_a_uid: ctx.lane_a_uid,
            last_cap: ctx.last_cap,
            seccomp_filter,
            prepared: &prepared,
            ptr_args: &ptr_args,
            ptr_envs: &ptr_envs,
        });
    }

    drop(fds);
    if child > 0 {
        pending.insert(child, wait_wr);
        send_anchor_resp(ctx.ctrl_fd, Some(wait_rd), child, None);
    } else {
        let err = format!("fork failed: {}", std::io::Error::last_os_error());
        drop(wait_wr);
        send_anchor_resp(ctx.ctrl_fd, Some(wait_rd), -1, Some(err));
    }
    true
}

pub(super) fn spawn_via_l3_anchor(
    ctrl_fd: RawFd,
    lane_b: bool,
    argv: &[String],
    cwd: &str,
    extra_env: &[String],
    stdio_fds: [RawFd; 3],
    set_ctty: bool,
) -> Result<SpawnHandle, String> {
    let req = AnchorSpawnReq {
        lane_b,
        argv: argv.to_vec(),
        cwd: cwd.to_string(),
        env: extra_env.to_vec(),
        set_ctty,
    };
    let mut line = serde_json::to_string(&req).map_err(|e| e.to_string())?;
    line.push('\n');
    send_fds_raw(ctrl_fd, &stdio_fds, b"A")?;
    write_all_fd(ctrl_fd, line.as_bytes())?;

    let wait_fd = recv_single_fd(ctrl_fd)?;
    let resp_line = read_line_fd(ctrl_fd)?;
    let resp: AnchorSpawnResp =
        serde_json::from_str(resp_line.trim()).map_err(|e| format!("anchor resp decode: {e}"))?;
    if let Some(e) = resp.error {
        // SAFETY: `wait_fd` was freshly received via `SCM_RIGHTS` and is not handed out on error.
        unsafe { libc::close(wait_fd); }
        Err(e)
    } else {
        Ok(SpawnHandle { pid: resp.pid, wait_fd: Some(wait_fd) })
    }
}

pub(super) fn run_l3_anchor_loop(ctrl_fd: RawFd, lane_a_uid: u32) {
    // SAFETY: Ignoring `SIGPIPE` ensures writing exit codes to a closed `wait_wr` returns `EPIPE`.
    unsafe { libc::signal(libc::SIGPIPE, libc::SIG_IGN); }

    let sig_pipe = AnchorSigChldPipe::install().ok();
    let ctx = AnchorLoopCtx {
        ctrl_fd,
        lane_a_uid,
        last_cap: max_cap(),
        lane_a_seccomp: CompiledSeccompFilter::compile(SeccompProfile::LaneA),
        lane_b_seccomp: CompiledSeccompFilter::compile(SeccompProfile::LaneBL3Static),
    };
    let mut pending: HashMap<i32, OwnedFd> = HashMap::new();
    reap_pending_children(&mut pending);

    let (sigchld_rd, poll_timeout) = sig_pipe
        .as_ref()
        .map_or((-1, 250), |sp| (sp.rd.as_raw_fd(), -1));

    loop {
        let mut pfds = [
            libc::pollfd { fd: ctrl_fd, events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: sigchld_rd, events: libc::POLLIN, revents: 0 },
        ];
        // SAFETY: `pfds` holds 2 initialized `pollfd` entries (`ctrl_fd` live; `sigchld_rd` live or `-1`).
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, poll_timeout) };
        if rc < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            break;
        }
        if sigchld_rd >= 0 && (pfds[1].revents & libc::POLLIN) != 0 {
            drain_pipe(sigchld_rd);
            reap_pending_children(&mut pending);
        } else if sigchld_rd < 0 {
            reap_pending_children(&mut pending);
        }
        if (pfds[0].revents & libc::POLLIN) != 0 {
            if !handle_anchor_spawn_request(&ctx, &mut pending) {
                break;
            }
        } else if (pfds[0].revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
            break;
        }
    }
    drop(sig_pipe);
}

/// Pre-`fork()` immutable execution parameters for `exec_child_in_container`.
/// Constructed strictly before `fork()` so the post-fork child performs zero extra heap
/// allocations while assembling its namespace/exec context.
pub(super) struct ExecChildPlan<'a> {
    pub(super) probe: &'a ProbeReport,
    pub(super) leader_pid: i32,
    pub(super) exec_uid: u32,
    pub(super) exec_gid: u32,
    pub(super) lane_b: bool,
    pub(super) pid_ns_active: bool,
    pub(super) oci_uid_range: Option<(u32, u32)>,
    pub(super) oci_net_isolated: bool,
    pub(super) prepared: &'a PreparedExec,
    pub(super) set_ctty: bool,
    pub(super) host_root_pids: &'a [i32],
}

/// Named child-side file descriptors transferred across `fork()` to `exec_child_in_container`,
/// preventing positional `RawFd` mix-ups at compile time.
#[derive(Clone, Copy)]
pub(super) struct ExecChildFds {
    pub(super) stdin_fd: RawFd,
    pub(super) stdout_fd: RawFd,
    pub(super) stderr_fd: RawFd,
    pub(super) notif_send_fd: Option<RawFd>,
}

pub(super) fn exec_child_in_container(plan: ExecChildPlan<'_>, fds: ExecChildFds) -> ! {
    let err = match exec_child_in_container_inner(&plan, fds) {
        Ok(()) => "unexpected return from execve".into(),
        Err(e) => e,
    };
    let msg = format!("aegisd exec error: {err}\n");
    // SAFETY: Post-fork child writes any exec failure to FD 2 and terminates via `_exit(126)`
    // so parent destructors never run.
    unsafe {
        let _ = libc::write(2, msg.as_ptr().cast::<libc::c_void>(), msg.len());
        libc::_exit(126);
    }
}

fn exec_child_in_container_inner(
    plan: &ExecChildPlan<'_>,
    fds: ExecChildFds,
) -> Result<(), String> {
    let probe = plan.probe;
    // 1. Enter container Mount NS (+ UTS NS / CLONE_NEWNET / Tier 2 PID NS if active)
    enter_ns(plan.leader_pid, "mnt", libc::CLONE_NEWNS)?;
    if probe.has_uts_ns {
        let _ = enter_ns(plan.leader_pid, "uts", libc::CLONE_NEWUTS);
    }
    if plan.oci_net_isolated {
        enter_ns(plan.leader_pid, "net", libc::CLONE_NEWNET)?;
    }
    if plan.pid_ns_active {
        enter_ns(plan.leader_pid, "pid", libc::CLONE_NEWPID)?;
        // SAFETY: Single-threaded post-fork child forks a grandchild inside the target PID NS;
        // parent half forwards signals and reaps `gp`, exiting strictly via `libc::_exit`.
        let gp = unsafe { libc::fork() };
        if gp < 0 {
            return Err("Tier 2 PID_NS inner fork failed".into());
        }
        if gp == 0 {
            let _ = prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL as _, 0, 0, 0);
            // SAFETY: Inside a fresh PID NS after parent death, `getppid() == 0` when the
            // outer parent lives outside the namespace; non-zero indicates an unexpected reparent.
            unsafe {
                if libc::getppid() != 0 {
                    libc::_exit(137);
                }
            }
        } else {
            // SAFETY: The PID-NS wrapper closes all inherited FDs before blocking in `waitpid`
            // and exits unconditionally via `libc::_exit`, so no `OwnedFd` can double-close.
            unsafe {
                for fd in [fds.stdin_fd, fds.stdout_fd, fds.stderr_fd] {
                    if fd >= 0 {
                        libc::close(fd);
                    }
                }
                if let Some(nfd) = fds.notif_send_fd {
                    libc::close(nfd);
                }
            }
            close_fds_from(0);
            set_non_dumpable();
            static PIDNS_GP: std::sync::atomic::AtomicI32 =
                std::sync::atomic::AtomicI32::new(0);
            PIDNS_GP.store(gp, Ordering::SeqCst);
            extern "C" fn forward_sig(sig: libc::c_int) {
                let target = PIDNS_GP.load(Ordering::SeqCst);
                if target > 0 {
                    let out_sig = if sig == libc::SIGUSR1 {
                        libc::SIGKILL
                    } else {
                        sig
                    };
                    // SAFETY: `kill(2)` is async-signal-safe and `target > 0` is an atomic PID.
                    unsafe {
                        let _ = libc::kill(-target, out_sig);
                        let _ = libc::kill(target, out_sig);
                    }
                }
            }
            // SAFETY: `forward_sig` is an `extern "C"` async-signal-safe handler reading only
            // `PIDNS_GP` and invoking `libc::kill`.
            unsafe {
                libc::signal(libc::SIGTERM, forward_sig as *const () as usize);
                libc::signal(libc::SIGHUP, forward_sig as *const () as usize);
                libc::signal(libc::SIGINT, forward_sig as *const () as usize);
                libc::signal(libc::SIGUSR1, forward_sig as *const () as usize);
            }
            let _ = drop_to_lane_b();
            let code = loop {
                match waitpid_status(gp, 0) {
                    Ok((_, st)) => break wait_status_to_exit_code(st),
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(_) => break 1,
                }
            };
            // SAFETY: Wrapper exits with the grandchild's status without running parent destructors.
            unsafe {
                libc::_exit(code);
            }
        }
    }

    // 2. L1 (GKI 5.15) Lane B: fail-closed sub-Mount-NS RO procfs + static host UID 0 PID bind-masks!
    if !plan.pid_ns_active && plan.lane_b && probe.security_tier == SecurityTier::L1Stock515 {
        unshare(libc::CLONE_NEWNS)
            .map_err(|e| format!("fail-closed: L1 Lane B unshare(CLONE_NEWNS) failed: {e}"))?;
        mount(None, c"/", None, libc::MS_REC | libc::MS_PRIVATE, None)
            .map_err(|e| format!("fail-closed: L1 Lane B MS_PRIVATE failed: {e}"))?;
        mount_hardened_proc("/proc", true)?;
        mask_host_uid0_proc_dirs(plan.host_root_pids);
    }

    // 3. Session separation & stdio wiring
    let _ = setsid();
    let _ = chdir(c"/");
    // SAFETY: Single-threaded post-fork child duplicates `notif_send_fd` and stdio FDs to
    // high temporary FDs (`>= 10` / `>= 20`) before `dup2` onto 0/1/2/3 and `close_fds_from`,
    // preventing FD overlap collisions; no `OwnedFd` is live across this sequence.
    unsafe {
        let keep_notif_fd = if let Some(nfd) = fds.notif_send_fd {
            if nfd != 3 {
                let duped = libc::fcntl(nfd, libc::F_DUPFD_CLOEXEC, 10);
                let _ = libc::close(nfd);
                duped
            } else {
                nfd
            }
        } else {
            -1
        };

        let s0 = libc::fcntl(fds.stdin_fd, libc::F_DUPFD_CLOEXEC, 20);
        let s1 = libc::fcntl(fds.stdout_fd, libc::F_DUPFD_CLOEXEC, 20);
        let s2 = libc::fcntl(fds.stderr_fd, libc::F_DUPFD_CLOEXEC, 20);
        if s0 >= 0 {
            let _ = dup2_raw(s0, 0);
        }
        if s1 >= 0 {
            let _ = dup2_raw(s1, 1);
        }
        if s2 >= 0 {
            let _ = dup2_raw(s2, 2);
        }
        if plan.set_ctty {
            let _ = libc::ioctl(0, libc::TIOCSCTTY as _, 0);
        }

        if keep_notif_fd >= 0 {
            if keep_notif_fd != 3 {
                let _ = dup2_raw(keep_notif_fd, 3);
            }
            close_fds_from(4);
        } else {
            close_fds_from(3);
        }
    }

    // 4. Apply RLIMIT_NPROC
    let lim = libc::rlimit {
        rlim_cur: RLIMIT_NPROC_DEFAULT,
        rlim_max: RLIMIT_NPROC_DEFAULT,
    };
    // SAFETY: `lim` is a valid stack `libc::rlimit` struct for `RLIMIT_NPROC`.
    unsafe {
        let _ = libc::setrlimit(libc::RLIMIT_NPROC, &lim);
    }

    // 5. Drop capabilities, apply Landlock, install Seccomp
    let apply_ll = || -> Result<(), String> {
        if probe.landlock_abi >= 1 {
            apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
        }
        Ok(())
    };
    if plan.lane_b {
        if let Some((uid_base, uid_max)) = plan.oci_uid_range {
            drop_to_lane_b_oci()?;
            apply_ll()?;
            let use_unotify = fds.notif_send_fd.is_some();
            let prof = SeccompProfile::LaneBOciService { uid_base, uid_max, use_user_notif: use_unotify };
            finish_seccomp_notif_handoff(install_seccomp(prof)?, use_unotify);
        } else {
            drop_to_lane_b()?;
            apply_ll()?;
            if fds.notif_send_fd.is_some() {
                finish_seccomp_notif_handoff(install_seccomp(SeccompProfile::LaneBUserNotif)?, true);
            } else {
                install_seccomp(SeccompProfile::LaneBL3Static)?;
            }
        }
    } else {
        let gids_single = [3003u32];
        let gids_pair = [plan.exec_gid, 3003u32];
        let gids: &[u32] = if plan.exec_gid == 3003 { &gids_single } else { &gids_pair };
        drop_to_lane_a(plan.exec_uid, gids)?;
        apply_ll()?;
        install_seccomp(SeccompProfile::LaneA)?;
    }

    do_execve_prepared(plan.prepared)
}

fn finish_seccomp_notif_handoff(listener_fd: Option<RawFd>, close_sock: bool) {
    if let Some(lfd) = listener_fd {
        let _ = send_single_fd(3, lfd);
        // SAFETY: `lfd` was freshly returned by `install_seccomp` and FD 3 is the dedicated
        // `SCM_RIGHTS` socket; both are closed immediately prior to `execve`.
        unsafe { libc::close(lfd); libc::close(3); }
    } else if close_sock {
        // SAFETY: FD 3 is the dedicated `SCM_RIGHTS` socket closed immediately prior to `execve`.
        unsafe { libc::close(3); }
    }
}
