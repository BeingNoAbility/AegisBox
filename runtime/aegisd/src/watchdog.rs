//! Dual Watchdogs for AegisBox:
//! 1. Native Android Bionic `__system_property_wait("sys.shutdown.requested")` listener for graceful poweroff sync.
//! 2. Dual-AND Uninstall Self-Destruct Watchdog:
//!    Triggers emergency teardown ONLY when:
//!    - `(stat("/data/user/<user_id>/<pkg>") == ENOENT || IN_DELETE_SELF)`
//!    - AND package is confirmed uninstalled (`cmd package path --user <user_id> <pkg>` / `pm path --user <user_id> <pkg>` empty).
//!
//!    This guarantees APK upgrade (`adb install -r`) NEVER kills running containers!

use std::ffi::CString;
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd};
use std::path::Path;
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

#[cfg(target_os = "android")]
mod bionic_props {
    #[repr(C)]
    pub struct PropInfo {
        _opaque: [u8; 0],
    }

    extern "C" {
        fn __system_property_find(name: *const libc::c_char) -> *const PropInfo;
        fn __system_property_wait(
            pi: *const PropInfo,
            old_serial: u32,
            new_serial: *mut u32,
            relative_timeout: *const libc::timespec,
        ) -> bool;
        fn __system_property_get(name: *const libc::c_char, value: *mut libc::c_char) -> libc::c_int;
    }

    pub fn wait_for_shutdown_property(stop: &std::sync::atomic::AtomicBool) -> bool {
        let key = c"sys.shutdown.requested";
        let mut serial: u32 = 0;

        while !stop.load(std::sync::atomic::Ordering::Relaxed) {
            let mut val = [0u8; 92];
            // SAFETY: `key` is a static NUL-terminated C string and `val` has length 92
            // (`PROP_VALUE_MAX`), satisfying Bionic's `__system_property_get` contract.
            let len = unsafe { __system_property_get(key.as_ptr(), val.as_mut_ptr() as *mut libc::c_char) };
            if len > 0 {
                return true;
            }
            // SAFETY: `key` is a valid NUL-terminated C string; returns NULL or an immutable
            // process-lifetime pointer inside Bionic's shared system property area.
            let pi = unsafe { __system_property_find(key.as_ptr()) };
            let ts = libc::timespec {
                tv_sec: 1,
                tv_nsec: 0,
            };
            let mut new_serial: u32 = 0;
            // SAFETY: `pi` is either NULL (waits on global property serial) or a valid pointer
            // returned by `__system_property_find`; `new_serial` and `ts` are valid stack targets.
            unsafe {
                let _ = __system_property_wait(pi, serial, &mut new_serial, &ts);
            }
            serial = new_serial;
        }
        false
    }
}

pub fn spawn_shutdown_watcher<F>(stop: Arc<AtomicBool>, on_shutdown: F)
where
    F: FnOnce() + Send + 'static,
{
    let _ = thread::Builder::new()
        .name("shutdown-watch".into())
        .spawn(move || {
            #[cfg(target_os = "android")]
            {
                if bionic_props::wait_for_shutdown_property(&stop) {
                    eprintln!("[aegisd] sys.shutdown.requested detected! Running graceful teardown...");
                    on_shutdown();
                }
            }
            #[cfg(not(target_os = "android"))]
            {
                let _ = (stop, on_shutdown);
            }
        });
}

/// Derive Android multi-user ID from an app UID (`uid / 100_000`; Owner = 0, Work Profile = 10+).
pub(crate) fn user_id_from_app_uid(app_uid: u32) -> u32 {
    app_uid / aegis_proto::ANDROID_AID_USER_OFFSET
}

fn scan_data_app_for_pkg(pkg: &str) -> bool {
    if let Ok(entries) = fs::read_dir("/data/app") {
        let prefix = format!("{pkg}-");
        for ent in entries.flatten() {
            let name = ent.file_name().to_string_lossy().to_string();
            if name == pkg || name.starts_with(&prefix) {
                return true;
            }
            if name.starts_with("~~") {
                if let Ok(sub) = fs::read_dir(ent.path()) {
                    for sent in sub.flatten() {
                        let sname = sent.file_name().to_string_lossy().to_string();
                        if sname == pkg || sname.starts_with(&prefix) {
                            return true;
                        }
                    }
                }
            }
        }
    }
    false
}

fn is_package_installed_with<F, G>(
    pkg: &str,
    user_id: u32,
    mut run_cmd: F,
    scan_data_app: G,
) -> bool
where
    F: FnMut(&str, &[&str]) -> Option<(bool, String, String)>,
    G: FnOnce(&str) -> bool,
{
    let user_str = user_id.to_string();
    let cmd_args = ["package", "path", "--user", user_str.as_str(), pkg];
    let pm_args = ["path", "--user", user_str.as_str(), pkg];

    let mut any_spawned = false;
    for (bin, args) in [
        ("/system/bin/cmd", cmd_args.as_slice()),
        ("/system/bin/pm", pm_args.as_slice()),
    ] {
        if let Some((success, stdout, stderr)) = run_cmd(bin, args) {
            any_spawned = true;
            if success && stdout.contains("package:") {
                return true;
            }
            if !stdout.contains("package:") && stderr.trim().is_empty() {
                // Command executed cleanly and reported no package for this user -> uninstalled.
                return false;
            }
        }
    }

    // CRITICAL RED LINE #3 GUARDRAIL: Only fall back to scanning `/data/app` when `user_id == 0`
    // AND both `cmd` and `pm` failed to spawn! Never scan `/data/app` for `user_id > 0` because
    // owner user 0 may still have the APK installed in `/data/app` after a Work Profile uninstalls it.
    if !any_spawned && user_id == 0 {
        return scan_data_app(pkg);
    }
    false
}

/// Confirm via Android package manager whether `pkg` is still installed for `user_id`.
/// Returns `true` if installed (e.g. during APK upgrade/reinstall), `false` if genuinely uninstalled.
pub fn is_package_installed(pkg: &str, user_id: u32) -> bool {
    is_package_installed_with(
        pkg,
        user_id,
        |bin, args| {
            if !Path::new(bin).exists() {
                return None;
            }
            let out = Command::new(bin).args(args).output().ok()?;
            Some((
                out.status.success(),
                String::from_utf8_lossy(&out.stdout).into_owned(),
                String::from_utf8_lossy(&out.stderr).into_owned(),
            ))
        },
        scan_data_app_for_pkg,
    )
}

/// Detect both true `ENOENT` and unlinked bind-mounted directories (`st_nlink == 0`,
/// which happens inside Android Zygote's per-app `IsolateAppData` Mount Namespace).
fn is_app_dir_gone(path: &str) -> bool {
    match fs::symlink_metadata(path) {
        Ok(meta) => meta.nlink() == 0,
        Err(_) => true,
    }
}

fn arm_inotify_watch(fd: BorrowedFd<'_>, path: &str) -> i32 {
    let Ok(cpath) = CString::new(path) else {
        return -1;
    };
    // SAFETY: `fd` is a valid borrowed inotify descriptor and `cpath` is a valid NUL-terminated C string.
    unsafe {
        libc::inotify_add_watch(
            fd.as_raw_fd(),
            cpath.as_ptr(),
            libc::IN_DELETE_SELF | libc::IN_MOVE_SELF,
        )
    }
}

pub(crate) fn is_self_exe_deleted() -> bool {
    fs::read_link("/proc/self/exe")
        .map(|p| p.to_string_lossy().ends_with(" (deleted)"))
        .unwrap_or(false)
}

/// Dual-AND Uninstall Self-Destruct Watchdog + Idle In-Place Upgrade Handoff.
/// Never triggers solely on control socket disconnect or while any workload is active,
/// guaranteeing APK upgrade (`adb install -r`) NEVER kills running containers!
/// Once all containers/pods stop after an in-place APK upgrade (`exe_deleted && pkg installed`),
/// sets `stop = true` so `aegisd` exits gracefully and hands off to the new APK's binary.
pub fn spawn_uninstall_watchdog<F, W>(
    pkg: String,
    user_id: u32,
    app_data_dir: String,
    stop: Arc<AtomicBool>,
    has_active_workloads: W,
    on_uninstall: F,
) where
    F: FnOnce() + Send + 'static,
    W: Fn() -> bool + Send + 'static,
{
    let _ = thread::Builder::new()
        .name("uninstall-watch".into())
        .spawn(move || {
            // SAFETY: `inotify_init1` takes only scalar flags and has no pointer arguments.
            let raw_inotify = unsafe { libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) };
            let inotify_fd = if raw_inotify >= 0 {
                // SAFETY: `inotify_init1` succeeded and returned a newly created, exclusively owned FD.
                Some(unsafe { OwnedFd::from_raw_fd(raw_inotify) })
            } else {
                None
            };
            let mut wd: i32 = match inotify_fd.as_ref() {
                Some(fd) => arm_inotify_watch(fd.as_fd(), &app_data_dir),
                None => -1,
            };

            let mut ev_buf = [0u8; 512];
            let mut last_exe_pkg_check = Instant::now()
                .checked_sub(Duration::from_secs(10))
                .unwrap_or_else(Instant::now);
            let mut idle_upgrade_ticks: u32 = 0;
            while !stop.load(Ordering::Relaxed) {
                let mut dir_deleted_event = false;
                if let Some(fd) = inotify_fd.as_ref() {
                    if wd >= 0 && matches!(crate::sys::read_fd(fd.as_fd(), &mut ev_buf), Ok(n) if n > 0) {
                        dir_deleted_event = true;
                    }
                }

                let dir_gone = is_app_dir_gone(&app_data_dir);
                let exe_deleted = is_self_exe_deleted();
                let should_verify = dir_deleted_event
                    || dir_gone
                    || (exe_deleted && last_exe_pkg_check.elapsed() >= Duration::from_secs(3));
                if should_verify {
                    if !dir_deleted_event && !dir_gone {
                        last_exe_pkg_check = Instant::now();
                    }
                    // Brief grace window (300ms) for installd atomicity, then verify DUAL-AND condition!
                    thread::sleep(Duration::from_millis(300));
                    let still_gone = is_app_dir_gone(&app_data_dir);
                    let still_exe_deleted = is_self_exe_deleted();
                    let pkg_installed = is_package_installed(&pkg, user_id);
                    if (still_gone || still_exe_deleted) && !pkg_installed {
                        eprintln!(
                            "[aegisd] DUAL-AND uninstall confirmed for {pkg} (user={user_id}, dir_gone={still_gone}, exe_deleted={still_exe_deleted}, pkg removed). Executing emergency traceless teardown!"
                        );
                        drop(inotify_fd);
                        on_uninstall();
                        return;
                    } else if still_exe_deleted && !still_gone && pkg_installed {
                        if !has_active_workloads() {
                            idle_upgrade_ticks = idle_upgrade_ticks.saturating_add(1);
                            if idle_upgrade_ticks >= 2 {
                                eprintln!(
                                    "[aegisd] In-place APK upgrade detected for {pkg} with 0 active workloads; requesting graceful handoff to new binary."
                                );
                                stop.store(true, Ordering::SeqCst);
                                break;
                            }
                        } else {
                            idle_upgrade_ticks = 0;
                        }
                    } else if !still_gone && dir_deleted_event {
                        idle_upgrade_ticks = 0;
                        // Directory recreated (e.g., clear-data or reinstall): re-arm watch
                        if let Some(fd) = inotify_fd.as_ref() {
                            wd = arm_inotify_watch(fd.as_fd(), &app_data_dir);
                        }
                    }
                }

                thread::sleep(Duration::from_millis(500));
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn user_id_derivation_handles_owner_and_work_profiles() {
        assert_eq!(user_id_from_app_uid(0), 0);
        assert_eq!(user_id_from_app_uid(10_234), 0);
        assert_eq!(user_id_from_app_uid(1_010_234), 10);
        assert_eq!(user_id_from_app_uid(15_010_234), 150);
    }

    #[test]
    fn cmd_clean_empty_stdout_returns_false_without_data_app_fallback() {
        let mut seen_args = Vec::new();
        let mut scanned = false;
        let res = is_package_installed_with(
            "io.example.aegis",
            0,
            |bin, args| {
                seen_args.push((bin.to_string(), args.join(" ")));
                Some((false, String::new(), String::new()))
            },
            |_| {
                scanned = true;
                true
            },
        );
        assert!(!res);
        assert!(!scanned, "must NOT scan /data/app when cmd executed cleanly");
        assert_eq!(seen_args.len(), 1);
        assert_eq!(seen_args[0].0, "/system/bin/cmd");
        assert_eq!(seen_args[0].1, "package path --user 0 io.example.aegis");
    }

    #[test]
    fn cmd_missing_falls_back_to_pm_with_user_flag() {
        let mut seen_bins = Vec::new();
        let res = is_package_installed_with(
            "io.example.aegis",
            10,
            |bin, args| {
                seen_bins.push((bin.to_string(), args.join(" ")));
                if bin == "/system/bin/cmd" {
                    None
                } else {
                    Some((true, "package:/data/app/~~abc/base.apk\n".into(), String::new()))
                }
            },
            |_| panic!("must never scan /data/app for user_id=10"),
        );
        assert!(res);
        assert_eq!(seen_bins.len(), 2);
        assert_eq!(seen_bins[1].0, "/system/bin/pm");
        assert_eq!(seen_bins[1].1, "path --user 10 io.example.aegis");
    }

    #[test]
    fn data_app_fallback_only_allowed_for_user_zero_when_both_tools_fail_to_spawn() {
        let mut scanned_u0 = false;
        assert!(is_package_installed_with(
            "io.example.aegis",
            0,
            |_, _| None,
            |_| {
                scanned_u0 = true;
                true
            },
        ));
        assert!(scanned_u0);

        let mut scanned_u10 = false;
        assert!(!is_package_installed_with(
            "io.example.aegis",
            10,
            |_, _| None,
            |_| {
                scanned_u10 = true;
                true
            },
        ));
        assert!(
            !scanned_u10,
            "Red Line #3: user_id > 0 must NEVER fall back to /data/app scan"
        );
    }
}
