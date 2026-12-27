//! aegisd: Privileged Zero-Kernel-Invasion Container Daemon for AegisBox.
//! Compiled with Android NDK r28c (`aarch64-linux-android` / `x86_64-linux-android`), 16KB ELF aligned.
//! Packaged inside APK jniLibs/<abi>/libaegisd.so (read-only nativeLibraryDir, vanishes on uninstall).

mod caps;
mod cgroup;
mod container;
mod dns_fwd;
mod ipc;
mod landlock;
mod probe;
mod seccomp;
mod storage;
mod watchdog;

use std::env;
use std::fs;
use std::io::BufRead;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::cgroup::HybridCgroupManager;
use crate::container::ContainerRuntime;
use crate::dns_fwd::DnsForwarder;

/// Break out of Android Zygote's per-app `IsolateAppData` Mount Namespace into PID 1's
/// Global Mount Namespace (equivalent to `su --mount-master` without hardcoding any root
/// manager CLI flag). Must run while single-threaded, before spawning any worker thread.
/// Containers still create private `unshare(CLONE_NEWNS) + MS_PRIVATE` namespaces.
fn enter_global_mount_namespace() {
    let ns_path = std::ffi::CString::new("/proc/1/ns/mnt").unwrap();
    let fd = unsafe { libc::open(ns_path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
    if fd >= 0 {
        let rc = unsafe { libc::setns(fd, libc::CLONE_NEWNS) };
        unsafe { libc::close(fd); }
        if rc == 0 {
            let root = std::ffi::CString::new("/").unwrap();
            unsafe { libc::chdir(root.as_ptr()); }
        }
    }
}

/// Clean up any stale orphaned `libaegisd.so` from a PREVIOUS uninstalled installation
/// (strictly different `--app-uid`, deleted `/proc/<pid>/exe`, and zero running containers).
/// Never touches a live daemon from an `adb install -r` APK upgrade (which keeps the same `app_uid`).
fn reap_stale_uninstalled_daemons(my_app_uid: u32) {
    let aegis_root = Path::new("/sys/fs/cgroup/aegis");
    // Abort cleanup if any container slice still holds live processes
    if let Ok(entries) = fs::read_dir(aegis_root) {
        for ent in entries.flatten() {
            let name = ent.file_name().to_string_lossy().to_string();
            if name.starts_with("inst_") {
                if let Ok(procs) = fs::read_to_string(ent.path().join("cgroup.procs")) {
                    if procs.lines().any(|l| !l.trim().is_empty()) {
                        return;
                    }
                }
            }
        }
    }
    let my_pid = std::process::id() as i32;
    let Ok(procs) = fs::read_to_string(aegis_root.join("supervisor/cgroup.procs")) else {
        return;
    };
    let mut targets = Vec::new();
    for line in procs.lines() {
        let Ok(pid) = line.trim().parse::<i32>() else { continue };
        if pid <= 1 || pid == my_pid {
            continue;
        }
        let exe_deleted = fs::read_link(format!("/proc/{pid}/exe"))
            .map(|p| p.to_string_lossy().ends_with(" (deleted)"))
            .unwrap_or(false);
        if !exe_deleted {
            continue;
        }
        let Ok(raw_cmd) = fs::read(format!("/proc/{pid}/cmdline")) else { continue };
        let argv: Vec<String> = raw_cmd
            .split(|&b| b == 0)
            .filter(|s| !s.is_empty())
            .map(|s| String::from_utf8_lossy(s).to_string())
            .collect();
        if !argv.first().map(|s| s.contains("libaegisd.so")).unwrap_or(false) {
            continue;
        }
        let mut old_uid: Option<u32> = None;
        for w in argv.windows(2) {
            if w[0] == "--app-uid" {
                old_uid = w[1].parse().ok();
                break;
            }
        }
        if let Some(u) = old_uid {
            if u != my_app_uid {
                targets.push(pid);
            }
        }
    }
    for &pid in &targets {
        unsafe { libc::kill(pid, libc::SIGTERM); }
    }
    if !targets.is_empty() {
        thread::sleep(Duration::from_millis(350));
        for &pid in &targets {
            if Path::new(&format!("/proc/{pid}")).exists() {
                unsafe { libc::kill(pid, libc::SIGKILL); }
            }
        }
        thread::sleep(Duration::from_millis(100));
    }
}

fn daemonize() -> Result<(), String> {
    unsafe {
        let p1 = libc::fork();
        if p1 < 0 {
            return Err("first fork failed".into());
        }
        if p1 > 0 {
            libc::_exit(0);
        }
        if libc::setsid() < 0 {
            return Err("setsid failed".into());
        }
        let p2 = libc::fork();
        if p2 < 0 {
            return Err("second fork failed".into());
        }
        if p2 > 0 {
            libc::_exit(0);
        }
        let devnull = std::ffi::CString::new("/dev/null").unwrap();
        let fd = libc::open(devnull.as_ptr(), libc::O_RDWR);
        if fd >= 0 {
            libc::dup2(fd, 0);
            libc::dup2(fd, 1);
            libc::dup2(fd, 2);
            if fd > 2 {
                libc::close(fd);
            }
        }
    }
    Ok(())
}

fn main() {
    // Hard invariant #1: immediately mark daemon non-dumpable to block /proc/self/mem & environ snooping!
    caps::set_non_dumpable();

    let args: Vec<String> = env::args().collect();

    // Quick read-only probe CLI mode: `aegisd --probe`
    if args.iter().any(|a| a == "--probe") {
        let report = probe::probe_system();
        println!(
            "{}",
            serde_json::to_string_pretty(&report).unwrap_or_else(|_| "{}".into())
        );
        return;
    }

    let mut app_uid: Option<u32> = None;
    let mut pkg_name: Option<String> = None;
    let mut ctrl_sock: Option<String> = None;
    let mut dns_port: u16 = 0;
    let mut do_daemonize = false;
    let mut token_arg: Option<String> = None;

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--app-uid" if i + 1 < args.len() => {
                app_uid = args[i + 1].parse().ok();
                i += 2;
            }
            "--pkg" if i + 1 < args.len() => {
                pkg_name = Some(args[i + 1].clone());
                i += 2;
            }
            "--ctrl-sock" if i + 1 < args.len() => {
                ctrl_sock = Some(args[i + 1].clone());
                i += 2;
            }
            "--dns-port" if i + 1 < args.len() => {
                dns_port = args[i + 1].parse().unwrap_or(0);
                i += 2;
            }
            "--daemonize" => {
                do_daemonize = true;
                i += 1;
            }
            "--token-stdin" => {
                let mut line = String::new();
                let _ = std::io::stdin().lock().read_line(&mut line);
                token_arg = Some(line.trim().to_string());
                i += 1;
            }
            _ => i += 1,
        }
    }

    let app_uid = match app_uid {
        Some(u) => u,
        None => {
            eprintln!("Usage: aegisd --probe | aegisd --app-uid <uid> --pkg <pkg> --ctrl-sock <path> --token-stdin [--dns-port <p>] [--daemonize]");
            std::process::exit(2);
        }
    };
    let pkg_name = pkg_name.unwrap_or_else(|| "com.aegisbox.app".into());
    let ctrl_sock = ctrl_sock.unwrap_or_else(|| format!("/data/user/0/{pkg_name}/cache/run/ctrl.sock"));
    let auth_token = match token_arg {
        Some(t) if t.len() >= 32 => t,
        _ => {
            eprintln!("[aegisd] missing or weak 256-bit auth token on stdin");
            std::process::exit(2);
        }
    };

    if do_daemonize {
        if let Err(e) = daemonize() {
            eprintln!("[aegisd] daemonize failed: {e}");
            std::process::exit(1);
        }
        // Re-assert non-dumpable after double fork
        caps::set_non_dumpable();
    }

    // 0. Exit Zygote's IsolateAppData Mount NS so uninstall watchdog sees true global ENOENT
    //    and aegisd never pins a zombie bind-mount on /data/user/0/<pkg> on KernelSU!
    enter_global_mount_namespace();
    reap_stale_uninstalled_daemons(app_uid);

    // 0b. Singleton daemon lock strictly inside App's cache/run dir (100% traceless on uninstall).
    //     If an existing aegisd survived App restart or APK upgrade, exit 0 cleanly so it reconnects
    //     to ctrl.sock with all running containers intact instead of causing split-brain!
    let _singleton_lock_fd = {
        let lock_dir = std::path::Path::new(&ctrl_sock)
            .parent()
            .unwrap_or_else(|| std::path::Path::new("/data/user/0"));
        let lock_path = lock_dir.join(".aegisd.lock");
        let lock_c = std::ffi::CString::new(lock_path.to_string_lossy().as_bytes()).ok();
        let mut lfd = -1i32;
        if let Some(lc) = lock_c {
            lfd = unsafe {
                libc::open(
                    lc.as_ptr(),
                    libc::O_CREAT | libc::O_RDWR | libc::O_CLOEXEC,
                    0o600,
                )
            };
            if lfd >= 0 {
                if unsafe { libc::flock(lfd, libc::LOCK_EX | libc::LOCK_NB) } != 0 {
                    eprintln!("[aegisd] active daemon already holds {}; exiting cleanly so existing daemon reconnects", lock_path.display());
                    unsafe { libc::close(lfd); }
                    std::process::exit(0);
                }
            }
        }
        lfd
    };

    // 1. Dynamic runtime kernel/hardware probe (never infers kernel features from Android SDK!)
    let sys_probe = probe::probe_system();

    // 2. Setup Hybrid Cgroup v1/v2 supervisor slice (immune to Phantom Process Killer, oom_score_adj = -500)
    let cgroups = Arc::new(HybridCgroupManager::new(sys_probe.cgroup.clone()));
    if let Err(e) = cgroups.setup_supervisor() {
        eprintln!("[aegisd] warning: setup_supervisor failed: {e}");
    }

    let shutdown = Arc::new(AtomicBool::new(false));
    let app_data_dir = format!("/data/user/0/{pkg_name}");
    let runtime = Arc::new(ContainerRuntime::new(
        sys_probe,
        Arc::clone(&cgroups),
        app_uid,
        app_data_dir.clone(),
    ));

    // 3. Start 127.0.53.1:53 DNS forwarder -> App DnsResolver
    let dns = match DnsForwarder::start(dns_port, Arc::clone(&shutdown)) {
        Ok(d) => Some(Arc::new(d)),
        Err(e) => {
            eprintln!("[aegisd] warning: DNS forwarder bind failed: {e}");
            None
        }
    };

    // 4. Start Bionic __system_property_wait("sys.shutdown.requested") graceful shutdown watcher
    {
        let rt_s = Arc::clone(&runtime);
        let sh_s = Arc::clone(&shutdown);
        watchdog::spawn_shutdown_watcher(Arc::clone(&shutdown), move || {
            rt_s.stop_all(2500);
            rt_s.cgroups.cleanup_all_root_slices();
            unsafe { libc::sync(); }
            sh_s.store(true, Ordering::SeqCst);
        });
    }

    // 5. Start Dual-AND Uninstall Self-Destruct Watchdog (safe against APK upgrade!)
    {
        let rt_u = Arc::clone(&runtime);
        let sh_u = Arc::clone(&shutdown);
        watchdog::spawn_uninstall_watchdog(pkg_name, app_data_dir, Arc::clone(&shutdown), move || {
            rt_u.stop_all(500);
            rt_u.cgroups.cleanup_all_root_slices();
            sh_u.store(true, Ordering::SeqCst);
            std::process::exit(0);
        });
    }

    // 6. Reverse-connect control loop to App's ctrl.sock
    ipc::run_reverse_connect_loop(&ctrl_sock, app_uid, &auth_token, Arc::clone(&runtime), dns, Arc::clone(&shutdown));

    // Final clean exit
    runtime.stop_all(1500);
    runtime.cgroups.cleanup_all_root_slices();
}
