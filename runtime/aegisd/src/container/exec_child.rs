//! Post-fork child execution inside container namespaces (`exec_child_in_container`)
//! and L3 Landlock ABI v6 shared-domain `aegis-anchor` spawn loop.

use aegis_proto::{ProbeReport, SecurityTier};
use std::ffi::CString;
use std::os::unix::io::RawFd;
use std::sync::atomic::Ordering;
use std::thread;

use crate::caps::{
    close_fds_from, drop_to_lane_a, drop_to_lane_b, drop_to_lane_b_oci, set_non_dumpable,
};
use crate::landlock::apply_container_landlock;
use crate::seccomp::{install_seccomp, SeccompProfile};
use crate::unix_util::{
    read_line_fd, recv_3_fds, recv_single_fd, send_fds_raw, send_single_fd, write_all_fd,
};

use super::exec::{do_execve_prepared, prepare_exec, PreparedExec};
use super::mounts::{enter_ns, mask_host_uid0_proc_dirs, mount_hardened_proc};
use super::{SpawnHandle, RLIMIT_NPROC_DEFAULT};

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
    loop {
        let fds = match recv_3_fds(ctrl_fd) {
            Ok(f) => f,
            Err(_) => break,
        };
        let line = match read_line_fd(ctrl_fd) {
            Ok(l) => l,
            Err(_) => {
                for fd in fds {
                    unsafe {
                        libc::close(fd);
                    }
                }
                break;
            }
        };
        let req: AnchorSpawnReq = match serde_json::from_str(line.trim()) {
            Ok(r) => r,
            Err(e) => {
                for fd in fds {
                    unsafe {
                        libc::close(fd);
                    }
                }
                let mut dummy = [0i32; 2];
                if unsafe { libc::pipe2(dummy.as_mut_ptr(), libc::O_CLOEXEC) } == 0 {
                    let _ = send_single_fd(ctrl_fd, dummy[0]);
                    unsafe {
                        libc::close(dummy[0]);
                        libc::close(dummy[1]);
                    }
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

        let mut wait_pipe = [0i32; 2];
        if unsafe { libc::pipe2(wait_pipe.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            for fd in fds {
                unsafe {
                    libc::close(fd);
                }
            }
            continue;
        }

        let child = unsafe { libc::fork() };
        if child == 0 {
            unsafe {
                let _ = libc::setsid();
                libc::dup2(fds[0], 0);
                libc::dup2(fds[1], 1);
                libc::dup2(fds[2], 2);
                if req.set_ctty {
                    let _ = libc::ioctl(0, libc::TIOCSCTTY as _, 0);
                }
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
            if let Err(e) = res {
                let m = format!("aegis-anchor exec err: {e}\n");
                unsafe {
                    let _ = libc::write(2, m.as_ptr() as *const libc::c_void, m.len());
                }
            }
            unsafe {
                libc::_exit(126);
            }
        }

        for fd in fds {
            unsafe {
                libc::close(fd);
            }
        }

        if child > 0 {
            let wr = wait_pipe[1];
            let _ = thread::spawn(move || {
                let mut status: libc::c_int = 0;
                let _ = unsafe { libc::waitpid(child, &mut status, 0) };
                let code: i32 = if libc::WIFEXITED(status) {
                    libc::WEXITSTATUS(status)
                } else if libc::WIFSIGNALED(status) {
                    128 + libc::WTERMSIG(status)
                } else {
                    1
                };
                let bytes = code.to_ne_bytes();
                unsafe {
                    let _ = libc::write(wr, bytes.as_ptr() as *const libc::c_void, 4);
                    libc::close(wr);
                }
            });
        } else {
            unsafe {
                libc::close(wait_pipe[1]);
            }
        }

        let _ = send_single_fd(ctrl_fd, wait_pipe[0]);
        unsafe {
            libc::close(wait_pipe[0]);
        }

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

#[allow(clippy::too_many_arguments)]
pub(super) fn exec_child_in_container(
    probe: &ProbeReport,
    leader_pid: i32,
    exec_uid: u32,
    exec_gid: u32,
    lane_b: bool,
    pid_ns_active: bool,
    oci_uid_range: Option<(u32, u32)>,
    oci_net_isolated: bool,
    prepared: &PreparedExec,
    stdio_fds: [RawFd; 3],
    set_ctty: bool,
    host_root_pids: &[i32],
    notif_send_fd: Option<RawFd>,
) -> String {
    if let Err(e) = (|| -> Result<(), String> {
        // 1. Enter container Mount NS (+ UTS NS / CLONE_NEWNET / Tier 2 PID NS if active)
        enter_ns(leader_pid, "mnt", libc::CLONE_NEWNS)?;
        if probe.has_uts_ns {
            let _ = enter_ns(leader_pid, "uts", libc::CLONE_NEWUTS);
        }
        if oci_net_isolated {
            enter_ns(leader_pid, "net", libc::CLONE_NEWNET)?;
        }
        if pid_ns_active {
            enter_ns(leader_pid, "pid", libc::CLONE_NEWPID)?;
            let gp = unsafe { libc::fork() };
            if gp < 0 {
                return Err("Tier 2 PID_NS inner fork failed".into());
            }
            if gp == 0 {
                unsafe {
                    let _ = libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0);
                    if libc::getppid() != 0 {
                        libc::_exit(137);
                    }
                }
            } else {
                for fd in stdio_fds {
                    if fd >= 0 {
                        unsafe {
                            libc::close(fd);
                        }
                    }
                }
                if let Some(nfd) = notif_send_fd {
                    unsafe {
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
                        unsafe {
                            let _ = libc::kill(-target, out_sig);
                            let _ = libc::kill(target, out_sig);
                        }
                    }
                }
                unsafe {
                    libc::signal(libc::SIGTERM, forward_sig as *const () as usize);
                    libc::signal(libc::SIGHUP, forward_sig as *const () as usize);
                    libc::signal(libc::SIGINT, forward_sig as *const () as usize);
                    libc::signal(libc::SIGUSR1, forward_sig as *const () as usize);
                }
                let _ = drop_to_lane_b();
                let mut st: libc::c_int = 0;
                loop {
                    let wr = unsafe { libc::waitpid(gp, &mut st, 0) };
                    if wr < 0 {
                        if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                            continue;
                        }
                        unsafe {
                            libc::_exit(1);
                        }
                    }
                    break;
                }
                let code = if libc::WIFEXITED(st) {
                    libc::WEXITSTATUS(st)
                } else if libc::WIFSIGNALED(st) {
                    128 + libc::WTERMSIG(st)
                } else {
                    1
                };
                unsafe {
                    libc::_exit(code);
                }
            }
        }

        // 2. L1 (GKI 5.15) Lane B: fail-closed sub-Mount-NS RO procfs + static host UID 0 PID bind-masks!
        if !pid_ns_active && lane_b && probe.security_tier == SecurityTier::L1Stock515 {
            if unsafe { libc::unshare(libc::CLONE_NEWNS) } != 0 {
                return Err(format!(
                    "fail-closed: L1 Lane B unshare(CLONE_NEWNS) failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            let slash_c = CString::new("/").unwrap();
            if unsafe {
                libc::mount(
                    std::ptr::null(),
                    slash_c.as_ptr(),
                    std::ptr::null(),
                    libc::MS_REC | libc::MS_PRIVATE,
                    std::ptr::null(),
                )
            } != 0
            {
                return Err(format!(
                    "fail-closed: L1 Lane B MS_PRIVATE failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            mount_hardened_proc("/proc", true)?;
            mask_host_uid0_proc_dirs(host_root_pids);
        }

        // 3. Session separation & stdio wiring
        unsafe {
            let _ = libc::setsid();
            let slash_c = CString::new("/").unwrap();
            let _ = libc::chdir(slash_c.as_ptr());

            let keep_notif_fd = if let Some(nfd) = notif_send_fd {
                let target = 3;
                if nfd != target {
                    let duped = libc::fcntl(nfd, libc::F_DUPFD_CLOEXEC, 10);
                    let _ = libc::close(nfd);
                    duped
                } else {
                    nfd
                }
            } else {
                -1
            };

            let s0 = libc::fcntl(stdio_fds[0], libc::F_DUPFD_CLOEXEC, 20);
            let s1 = libc::fcntl(stdio_fds[1], libc::F_DUPFD_CLOEXEC, 20);
            let s2 = libc::fcntl(stdio_fds[2], libc::F_DUPFD_CLOEXEC, 20);
            if s0 >= 0 {
                libc::dup2(s0, 0);
            }
            if s1 >= 0 {
                libc::dup2(s1, 1);
            }
            if s2 >= 0 {
                libc::dup2(s2, 2);
            }
            if set_ctty {
                let _ = libc::ioctl(0, libc::TIOCSCTTY as _, 0);
            }

            if keep_notif_fd >= 0 {
                if keep_notif_fd != 3 {
                    let _ = libc::dup2(keep_notif_fd, 3);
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
        unsafe {
            let _ = libc::setrlimit(libc::RLIMIT_NPROC, &lim);
        }

        // 5. Drop capabilities, apply Landlock, install Seccomp
        if lane_b {
            if let Some((uid_base, uid_max)) = oci_uid_range {
                drop_to_lane_b_oci()?;
                if probe.landlock_abi >= 1 {
                    apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
                }
                let use_unotify = notif_send_fd.is_some();
                let prof = SeccompProfile::LaneBOciService {
                    uid_base,
                    uid_max,
                    use_user_notif: use_unotify,
                };
                if let Some(listener_fd) = install_seccomp(prof)? {
                    let _ = send_single_fd(3, listener_fd);
                    unsafe {
                        libc::close(listener_fd);
                        libc::close(3);
                    }
                } else if use_unotify {
                    unsafe {
                        libc::close(3);
                    }
                }
            } else {
                drop_to_lane_b()?;
                if probe.landlock_abi >= 1 {
                    apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
                }
                if notif_send_fd.is_some() {
                    if let Some(listener_fd) = install_seccomp(SeccompProfile::LaneBUserNotif)? {
                        let _ = send_single_fd(3, listener_fd);
                        unsafe {
                            libc::close(listener_fd);
                            libc::close(3);
                        }
                    } else {
                        unsafe {
                            libc::close(3);
                        }
                    }
                } else {
                    install_seccomp(SeccompProfile::LaneBL3Static)?;
                }
            }
        } else {
            let gids = if exec_gid == 3003 {
                vec![3003]
            } else {
                vec![exec_gid, 3003]
            };
            drop_to_lane_a(exec_uid, &gids)?;
            if probe.landlock_abi >= 1 {
                apply_container_landlock(probe.landlock_abi, false, probe.landlock_abi >= 6)?;
            }
            install_seccomp(SeccompProfile::LaneA)?;
        }

        do_execve_prepared(prepared)
    })() {
        e
    } else {
        "unexpected return from execve".into()
    }
}
