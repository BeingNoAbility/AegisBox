//! Post-fork child execution inside container namespaces (`exec_child_in_container`)
//! and L3 Landlock ABI v6 shared-domain `aegis-anchor` spawn loop.

use aegis_proto::{ProbeReport, SecurityTier};
use std::os::unix::io::{AsFd, AsRawFd, FromRawFd, IntoRawFd, OwnedFd, RawFd};
use std::sync::atomic::Ordering;
use std::thread;

use crate::caps::{
    close_fds_from, drop_to_lane_a, drop_to_lane_b, drop_to_lane_b_oci, set_non_dumpable,
};
use crate::landlock::apply_container_landlock;
use crate::seccomp::{install_seccomp, SeccompProfile};
use crate::sys::{
    chdir, dup2_raw, mount, pipe2_cloexec, prctl, setsid, unshare, waitpid_status,
    write_all_fd as sys_write_all_fd,
};
use crate::unix_util::{
    read_line_fd, recv_3_fds, recv_single_fd, send_fds_raw, send_single_fd, write_all_fd,
};

use super::exec::{do_execve_prepared, prepare_exec, PreparedExec};
use super::mounts::{enter_ns, mask_host_uid0_proc_dirs, mount_hardened_proc};
use super::{wait_status_to_exit_code, SpawnHandle, RLIMIT_NPROC_DEFAULT};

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
        unsafe {
            libc::close(wait_fd);
        }
        Err(e)
    } else {
        Ok(SpawnHandle {
            pid: resp.pid,
            wait_fd: Some(wait_fd),
        })
    }
}

pub(super) fn run_l3_anchor_loop(ctrl_fd: RawFd, lane_a_uid: u32) {
    while let Ok(raw_fds) = recv_3_fds(ctrl_fd) {
        // SAFETY: `recv_3_fds` returns 3 distinct, freshly received, exclusively owned FDs.
        let fds = unsafe { raw_fds.map(|fd| OwnedFd::from_raw_fd(fd)) };

        let line = match read_line_fd(ctrl_fd) {
            Ok(l) => l,
            Err(_) => break,
        };
        let req: AnchorSpawnReq = match serde_json::from_str(line.trim()) {
            Ok(r) => r,
            Err(e) => {
                drop(fds);
                if let Ok((d_rd, _d_wr)) = pipe2_cloexec() {
                    let _ = send_single_fd(ctrl_fd, d_rd.as_raw_fd());
                }
                let resp = AnchorSpawnResp {
                    pid: -1,
                    error: Some(e.to_string()),
                };
                if let Ok(mut s) = serde_json::to_string(&resp) {
                    s.push('\n');
                    let _ = write_all_fd(ctrl_fd, s.as_bytes());
                }
                continue;
            }
        };

        let Ok((wait_rd, wait_wr)) = pipe2_cloexec() else {
            continue;
        };

        // SAFETY: The L3 anchor forks to drop capabilities/seccomp and exec the requested command;
        // the child immediately converts inherited `OwnedFd`s via `into_raw_fd()` before `dup2`
        // and `close_fds_from(3)` and exits via `execve`/`_exit(126)`.
        let child = unsafe { libc::fork() };
        if child == 0 {
            let child_fds = fds.map(IntoRawFd::into_raw_fd);
            let _ = wait_rd.into_raw_fd();
            let _ = wait_wr.into_raw_fd();
            let _ = setsid();
            let _ = dup2_raw(child_fds[0], 0);
            let _ = dup2_raw(child_fds[1], 1);
            let _ = dup2_raw(child_fds[2], 2);
            if req.set_ctty {
                // SAFETY: FD 0 is the duplicated slave PTY and `TIOCSCTTY` takes scalar 0.
                let _ = unsafe { libc::ioctl(0, libc::TIOCSCTTY as _, 0) };
            }
            close_fds_from(3);

            let res = (|| -> Result<(), String> {
                if req.lane_b {
                    // Drop CAP_SETPCAP retained by aegis-anchor before running Lane B guest code!
                    drop_to_lane_b()?;
                    install_seccomp(SeccompProfile::LaneBL3Static)?;
                } else {
                    drop_to_lane_a(lane_a_uid, &[lane_a_uid, 3003])?;
                    install_seccomp(SeccompProfile::LaneA)?;
                }
                let prep = prepare_exec(&req.argv, &req.cwd, &req.env, req.lane_b, lane_a_uid)?;
                do_execve_prepared(&prep)
            })();
            // SAFETY: Post-fork child reports any exec failure to FD 2 and exits via `_exit(126)`
            // so parent destructors never run.
            unsafe {
                if let Err(e) = res {
                    let m = format!("aegis-anchor exec err: {e}\n");
                    let _ = libc::write(2, m.as_ptr().cast::<libc::c_void>(), m.len());
                }
                libc::_exit(126);
            }
        }

        drop(fds);
        if child > 0 {
            let _ = thread::spawn(move || {
                let status = waitpid_status(child, 0).map(|(_, st)| st).unwrap_or(0);
                let code = wait_status_to_exit_code(status);
                let _ = sys_write_all_fd(wait_wr.as_fd(), &code.to_ne_bytes());
            });
        } else {
            drop(wait_wr);
        }

        let _ = send_single_fd(ctrl_fd, wait_rd.as_raw_fd());
        drop(wait_rd);

        let resp = AnchorSpawnResp {
            pid: child,
            error: if child < 0 { Some("fork failed".into()) } else { None },
        };
        if let Ok(mut s) = serde_json::to_string(&resp) {
            s.push('\n');
            let _ = write_all_fd(ctrl_fd, s.as_bytes());
        }
    }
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
    if plan.lane_b {
        if let Some((uid_base, uid_max)) = plan.oci_uid_range {
            drop_to_lane_b_oci()?;
            if probe.landlock_abi >= 1 {
                apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
            }
            let use_unotify = fds.notif_send_fd.is_some();
            let prof = SeccompProfile::LaneBOciService {
                uid_base,
                uid_max,
                use_user_notif: use_unotify,
            };
            finish_seccomp_notif_handoff(install_seccomp(prof)?, use_unotify);
        } else {
            drop_to_lane_b()?;
            if probe.landlock_abi >= 1 {
                apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
            }
            if fds.notif_send_fd.is_some() {
                finish_seccomp_notif_handoff(
                    install_seccomp(SeccompProfile::LaneBUserNotif)?,
                    true,
                );
            } else {
                install_seccomp(SeccompProfile::LaneBL3Static)?;
            }
        }
    } else {
        let gids_single = [3003u32];
        let gids_pair = [plan.exec_gid, 3003u32];
        let gids: &[u32] = if plan.exec_gid == 3003 {
            &gids_single
        } else {
            &gids_pair
        };
        drop_to_lane_a(plan.exec_uid, gids)?;
        if probe.landlock_abi >= 1 {
            apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
        }
        install_seccomp(SeccompProfile::LaneA)?;
    }

    do_execve_prepared(plan.prepared)
}

fn finish_seccomp_notif_handoff(listener_fd: Option<RawFd>, close_sock: bool) {
    if let Some(lfd) = listener_fd {
        let _ = send_single_fd(3, lfd);
        // SAFETY: `lfd` was freshly returned by `install_seccomp` and FD 3 is the dedicated
        // `SCM_RIGHTS` socket; both are closed immediately prior to `execve`.
        unsafe {
            libc::close(lfd);
            libc::close(3);
        }
    } else if close_sock {
        // SAFETY: FD 3 is the dedicated `SCM_RIGHTS` socket closed immediately prior to `execve`.
        unsafe {
            libc::close(3);
        }
    }
}
