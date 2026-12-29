//! Dual Watchdogs for AegisBox:
//! 1. Native Android Bionic `__system_property_wait("sys.shutdown.requested")` listener for graceful poweroff sync.
//! 2. Dual-AND Uninstall Self-Destruct Watchdog:
//!    Triggers emergency teardown ONLY when:
//!      (stat("/data/user/0/<pkg>") == ENOENT || IN_DELETE_SELF)
//!      AND package is confirmed uninstalled (`pm path <pkg>` empty / not in `/data/app`).
//!    This guarantees APK upgrade (`adb install -r`) NEVER kills running containers!

use std::ffi::CString;
use std::fs;
use std::path::Path;
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

#[cfg(target_os = "android")]
mod bionic_props {
    use std::ffi::CString;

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
        let key = CString::new("sys.shutdown.requested").unwrap();
        let mut serial: u32 = 0;

        while !stop.load(std::sync::atomic::Ordering::Relaxed) {
            let mut val = [0u8; 92];
            let len = unsafe { __system_property_get(key.as_ptr(), val.as_mut_ptr() as *mut libc::c_char) };
            if len > 0 {
                return true;
            }
            let pi = unsafe { __system_property_find(key.as_ptr()) };
            let ts = libc::timespec {
                tv_sec: 1,
                tv_nsec: 0,
            };
            let mut new_serial: u32 = 0;
            unsafe {
                // If pi is null (property not created yet), __system_property_wait waits on global serial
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

/// Confirm via Android package manager & /data/app scan whether `pkg` is still installed.
/// Returns `true` if installed (e.g. during APK upgrade/reinstall), `false` if genuinely uninstalled.
pub fn is_package_installed(pkg: &str) -> bool {
    // Primary check: `cmd package path <pkg>` or `pm path <pkg>`
    for (bin, args) in [
        ("/system/bin/cmd", ["package", "path", pkg].as_slice()),
        ("/system/bin/pm", ["path", pkg].as_slice()),
    ] {
        if Path::new(bin).exists() {
            if let Ok(out) = Command::new(bin).args(args).output() {
                let s = String::from_utf8_lossy(&out.stdout);
                if out.status.success() && s.contains("package:") {
                    return true;
                }
                if out.status.success() || !s.is_empty() || !out.stderr.is_empty() {
                    // Command ran and did not find the package -> double-check /data/app just in case
                    break;
                }
            }
        }
    }

    // Secondary check: /data/app (handles both flat and Android 11+ randomized ~~hash/pkg-hash dirs)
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

/// Detect both true `ENOENT` and unlinked bind-mounted directories (`st_nlink == 0`,
/// which happens inside Android Zygote's per-app `IsolateAppData` Mount Namespace).
fn is_app_dir_gone(path: &str) -> bool {
    let Ok(cpath) = CString::new(path) else {
        return true;
    };
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    let rc = unsafe { libc::lstat(cpath.as_ptr(), &mut st) };
    if rc != 0 {
        return true;
    }
    st.st_nlink == 0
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
            let inotify_fd = unsafe { libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) };
            let mut wd: i32 = -1;
            if inotify_fd >= 0 {
                if let Ok(cpath) = CString::new(app_data_dir.as_str()) {
                    wd = unsafe {
                        libc::inotify_add_watch(
                            inotify_fd,
                            cpath.as_ptr(),
                            libc::IN_DELETE_SELF | libc::IN_MOVE_SELF,
                        )
                    };
                }
            }

            let mut ev_buf = [0u8; 512];
            let mut last_exe_pkg_check = Instant::now()
                .checked_sub(Duration::from_secs(10))
                .unwrap_or_else(Instant::now);
            let mut idle_upgrade_ticks: u32 = 0;
            while !stop.load(Ordering::Relaxed) {
                let mut dir_deleted_event = false;
                if inotify_fd >= 0 && wd >= 0 {
                    let n = unsafe {
                        libc::read(
                            inotify_fd,
                            ev_buf.as_mut_ptr() as *mut libc::c_void,
                            ev_buf.len(),
                        )
                    };
                    if n > 0 {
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
                    let pkg_installed = is_package_installed(&pkg);
                    if (still_gone || still_exe_deleted) && !pkg_installed {
                        eprintln!(
                            "[aegisd] DUAL-AND uninstall confirmed for {pkg} (dir_gone={still_gone}, exe_deleted={still_exe_deleted}, pkg removed). Executing emergency traceless teardown!"
                        );
                        if inotify_fd >= 0 {
                            unsafe { libc::close(inotify_fd); }
                        }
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
                    } else if !still_gone && inotify_fd >= 0 && dir_deleted_event {
                        idle_upgrade_ticks = 0;
                        // Directory recreated (e.g., clear-data or reinstall): re-arm watch
                        if let Ok(cpath) = CString::new(app_data_dir.as_str()) {
                            wd = unsafe {
                                libc::inotify_add_watch(
                                    inotify_fd,
                                    cpath.as_ptr(),
                                    libc::IN_DELETE_SELF | libc::IN_MOVE_SELF,
                                )
                            };
                        }
                    }
                }

                thread::sleep(Duration::from_millis(500));
            }

            if inotify_fd >= 0 {
                unsafe { libc::close(inotify_fd); }
            }
        });
}
