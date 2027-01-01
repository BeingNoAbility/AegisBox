//! aegisd: Privileged Zero-Kernel-Invasion Container Daemon for AegisBox.
//! Compiled with Android NDK r28c (`aarch64-linux-android` / `x86_64-linux-android`), 16KB ELF aligned.
//! Packaged inside APK jniLibs/<abi>/libaegisd.so (read-only nativeLibraryDir, vanishes on uninstall).

#![cfg_attr(not(test), deny(clippy::unwrap_used, clippy::expect_used, clippy::undocumented_unsafe_blocks))]

mod backup;
mod caps;
mod cgroup;
mod container;
mod dns_fwd;
mod driver_bundle;
mod driver_elf;
mod evdev;
mod ipc;
mod landlock;
mod oci;
mod oci_net;
mod probe;
mod seccomp;
mod storage;
mod sys;
mod tproxy;
mod trust;
mod unix_util;
mod usb;
mod vpn_bridge;
mod watchdog;

use std::env;
use std::fs;
use std::io::BufRead;
use std::os::unix::fs::MetadataExt;
use std::os::unix::io::{AsFd, AsRawFd, IntoRawFd, OwnedFd};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::cgroup::HybridCgroupManager;
use crate::container::ContainerRuntime;
use crate::dns_fwd::DnsForwarder;
use crate::vpn_bridge::VpnProxyBridge;

/// Break out of Android Zygote's per-app `IsolateAppData` Mount Namespace into PID 1's
/// Global Mount Namespace (equivalent to `su --mount-master` without hardcoding any root
/// manager CLI flag). Must run while single-threaded, before spawning any worker thread.
/// Containers still create private `unshare(CLONE_NEWNS) + MS_PRIVATE` namespaces.
fn enter_global_mount_namespace() {
    if let Ok(fd) = crate::sys::open_cloexec(c"/proc/1/ns/mnt", libc::O_RDONLY, 0) {
        if crate::sys::setns(fd.as_fd(), libc::CLONE_NEWNS).is_ok() {
            let _ = crate::sys::chdir(c"/");
        }
    }
}

/// Clean up any idle stale `libaegisd.so` whose executable was unlinked (`/proc/<pid>/exe` ends
/// with `" (deleted)"`) from EITHER an in-place APK upgrade of THIS app (`old_uid == my_app_uid`)
/// OR a previously uninstalled installation (`!is_package_installed(old_pkg)`).
/// Strictly aborts if ANY non-supervisor workload slice (`inst_*`, `helpers_*`, `pod_*`) holds
/// live processes so an APK upgrade NEVER kills running containers or pods!
fn reap_stale_deleted_daemons(my_app_uid: u32) {
    let aegis_root = Path::new("/sys/fs/cgroup/aegis");
    // Abort cleanup if any container, helper, or pod slice still holds live processes
    if let Ok(entries) = fs::read_dir(aegis_root) {
        for ent in entries.flatten() {
            let name = ent.file_name().to_string_lossy().to_string();
            if name == "supervisor" {
                continue;
            }
            if let Ok(procs) = fs::read_to_string(ent.path().join("cgroup.procs")) {
                if procs.lines().any(|l| !l.trim().is_empty()) {
                    return;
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
        let mut old_pkg: Option<String> = None;
        for w in argv.windows(2) {
            if w[0] == "--app-uid" {
                old_uid = w[1].parse().ok();
            } else if w[0] == "--pkg" {
                old_pkg = Some(w[1].clone());
            }
        }
        let is_same_app_upgrade = old_uid == Some(my_app_uid);
        let is_uninstalled_other = old_uid.map(|u| u != my_app_uid).unwrap_or(false)
            && old_pkg
                .as_deref()
                .map(|p| !watchdog::is_package_installed(p))
                .unwrap_or(false);
        if is_same_app_upgrade || is_uninstalled_other {
            targets.push(pid);
        }
    }
    for &pid in &targets {
        let _ = crate::sys::kill(pid, libc::SIGTERM);
    }
    if !targets.is_empty() {
        thread::sleep(Duration::from_millis(350));
        for &pid in &targets {
            if Path::new(&format!("/proc/{pid}")).exists() {
                let _ = crate::sys::kill(pid, libc::SIGKILL);
            }
        }
        thread::sleep(Duration::from_millis(100));
    }
}

fn daemonize() -> Result<(), String> {
    // SAFETY: `daemonize` is called strictly while `aegisd` is single-threaded at startup
    // (before any background thread spawns), so `fork(2)` cannot inherit locked Rust mutexes.
    let p1 = unsafe { libc::fork() };
    if p1 < 0 {
        return Err("first fork failed".into());
    }
    if p1 > 0 {
        // SAFETY: Parent exits immediately after first fork without running destructors
        // that could flush shared buffers twice.
        unsafe { libc::_exit(0) };
    }
    crate::sys::setsid().map_err(|_| "setsid failed".to_string())?;
    // SAFETY: Still strictly single-threaded in the intermediate session leader prior to
    // spawning any daemon threads; second `fork(2)` ensures daemon cannot reacquire a tty.
    let p2 = unsafe { libc::fork() };
    if p2 < 0 {
        return Err("second fork failed".into());
    }
    if p2 > 0 {
        // SAFETY: Session-leader parent exits immediately without unwinding or double-flushing.
        unsafe { libc::_exit(0) };
    }
    if let Ok(devnull) = crate::sys::open_raw(c"/dev/null", libc::O_RDWR, 0) {
        let raw = devnull.as_raw_fd();
        let _ = crate::sys::dup2_raw(raw, 0);
        let _ = crate::sys::dup2_raw(raw, 1);
        let _ = crate::sys::dup2_raw(raw, 2);
        if raw <= 2 {
            // Preserve stdio descriptor 0/1/2 by releasing ownership without closing it.
            let _ = devnull.into_raw_fd();
        }
    }
    Ok(())
}

/// Raise `RLIMIT_NOFILE` soft limit to `min(rlim_max, 65536)` at startup so unified `epoll`
/// transparent-networking relays across concurrent containers never hit Android's 1024-FD cap.
fn raise_nofile_rlimit() {
    // SAFETY: `libc::rlimit` is a plain C struct of integers for which all-zeroes is valid.
    let mut lim: libc::rlimit = unsafe { std::mem::zeroed() };
    // SAFETY: `&mut lim` points to writable `libc::rlimit` storage for `getrlimit(RLIMIT_NOFILE)`.
    if unsafe { libc::getrlimit(libc::RLIMIT_NOFILE, &mut lim) } == 0 {
        let target = lim.rlim_max.min(65536);
        if target > lim.rlim_cur {
            lim.rlim_cur = target;
            // SAFETY: `lim` holds a valid `rlim_cur <= rlim_max` pair for `setrlimit(RLIMIT_NOFILE)`.
            unsafe {
                let _ = libc::setrlimit(libc::RLIMIT_NOFILE, &lim);
            }
        }
    }
}

fn main() {
    // Hard invariant #1: immediately mark daemon non-dumpable to block /proc/self/mem & environ snooping!
    caps::set_non_dumpable();
    raise_nofile_rlimit();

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
    let pkg_name = pkg_name.unwrap_or_else(|| "io.github.beingnoability.aegisbox".into());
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
    reap_stale_deleted_daemons(app_uid);

    // 0b. Hardened singleton daemon lock strictly inside App's persistent vault dir
    //     (`/data/user/0/<pkg>/files/vault/.aegisd.lock` — immune to Android "Clear Cache" yet
    //     100% erased on uninstall). Uses O_NOFOLLOW + fstat(S_ISREG) + flock + lstat inode
    //     verification loop + fchown(app_uid) + Fail-Closed on ELOOP/error!
    let _singleton_lock_fd: OwnedFd = {
        let files_dir = std::path::PathBuf::from(format!("/data/user/0/{pkg_name}/files"));
        let vault_dir = files_dir.join("vault");
        let check_dir_no_symlink = |p: &std::path::Path| -> bool {
            fs::symlink_metadata(p)
                .map(|m| m.file_type().is_dir())
                .unwrap_or(false)
        };
        if !vault_dir.exists() {
            if let Err(e) = std::fs::create_dir_all(&vault_dir) {
                eprintln!("[aegisd] fail-closed: create_dir_all({}) failed: {e}", vault_dir.display());
                std::process::exit(1);
            }
            if app_uid > 0 {
                if let Ok(vc) = std::ffi::CString::new(vault_dir.to_string_lossy().as_bytes()) {
                    let _ = crate::sys::chown_cstr(&vc, app_uid, app_uid);
                }
                storage::restore_parent_selinux_context(&vault_dir.to_string_lossy());
            }
        }
        if !check_dir_no_symlink(&files_dir) || !check_dir_no_symlink(&vault_dir) {
            eprintln!(
                "[aegisd] fail-closed: vault directory {} is missing or symlink",
                vault_dir.display()
            );
            std::process::exit(1);
        }
        let lock_path = vault_dir.join(".aegisd.lock");
        let lock_c = match std::ffi::CString::new(lock_path.to_string_lossy().as_bytes()) {
            Ok(c) => c,
            Err(_) => {
                eprintln!("[aegisd] invalid lock path");
                std::process::exit(1);
            }
        };
        let mut acquired_fd: Option<OwnedFd> = None;
        for _attempt in 0..8 {
            let lfd = match crate::sys::open_cloexec(
                &lock_c,
                libc::O_CREAT | libc::O_RDWR | libc::O_NOFOLLOW,
                0o600,
            ) {
                Ok(fd) => fd,
                Err(err) => {
                    eprintln!(
                        "[aegisd] fail-closed: open({}) failed: {err}",
                        lock_path.display()
                    );
                    std::process::exit(1);
                }
            };
            let fst = match crate::sys::fstat(lfd.as_fd()) {
                Ok(st) if (st.st_mode & libc::S_IFMT) == libc::S_IFREG => st,
                _ => {
                    eprintln!("[aegisd] fail-closed: {} is not a regular file", lock_path.display());
                    std::process::exit(1);
                }
            };
            // SAFETY: `lfd` is a valid owned file descriptor and `LOCK_EX | LOCK_NB` is a scalar flag mask.
            if unsafe { libc::flock(lfd.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
                let err = std::io::Error::last_os_error();
                drop(lfd);
                if err.raw_os_error() == Some(libc::EWOULDBLOCK)
                    || err.raw_os_error() == Some(libc::EAGAIN)
                {
                    eprintln!(
                        "[aegisd] active daemon already holds {}; exiting cleanly so existing daemon reconnects",
                        lock_path.display()
                    );
                    std::process::exit(0);
                }
                eprintln!("[aegisd] fail-closed: flock failed: {err}");
                std::process::exit(1);
            }
            // Verify path was not unlinked/swapped between open() and flock()
            if let Ok(lst) = fs::symlink_metadata(&lock_path) {
                if lst.dev() == fst.st_dev as u64 && lst.ino() == fst.st_ino as u64 {
                    let _ = crate::sys::fchown(lfd.as_fd(), app_uid, app_uid);
                    storage::restore_parent_selinux_context(&lock_path.to_string_lossy());
                    acquired_fd = Some(lfd);
                    break;
                }
            }
        }
        match acquired_fd {
            Some(fd) => fd,
            None => {
                eprintln!("[aegisd] fail-closed: could not stabilize singleton lock inode");
                std::process::exit(1);
            }
        }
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

    // 3. Start 127.0.53.1:53 DNS forwarder -> App DnsResolver
    let dns = match DnsForwarder::start(dns_port, Arc::clone(&shutdown)) {
        Ok(d) => Some(Arc::new(d)),
        Err(e) => {
            eprintln!("[aegisd] warning: DNS forwarder bind failed: {e}");
            None
        }
    };
    let shared_dns_port = dns
        .as_ref()
        .map(|d| d.shared_app_port())
        .unwrap_or_else(|| Arc::new(std::sync::atomic::AtomicU16::new(dns_port)));

    let runtime = Arc::new(ContainerRuntime::new(
        sys_probe,
        Arc::clone(&cgroups),
        app_uid,
        app_data_dir.clone(),
        shared_dns_port,
    ));

    // 3b. Unconditionally bind kernel-UID-gated passwordless loopback proxy bridge on 127.0.53.1:0
    //     so desktop workloads get a stable passwordless proxy URL from boot (zero race against App sync).
    match VpnProxyBridge::start(Arc::clone(&runtime), Arc::clone(&shutdown)) {
        Ok(bridge) => runtime.set_vpn_bridge(bridge),
        Err(e) => eprintln!("[aegisd] warning: VPN proxy bridge bind failed: {e}"),
    }

    // 4. Start Bionic __system_property_wait("sys.shutdown.requested") graceful shutdown watcher
    {
        let rt_s = Arc::clone(&runtime);
        let sh_s = Arc::clone(&shutdown);
        watchdog::spawn_shutdown_watcher(Arc::clone(&shutdown), move || {
            rt_s.stop_all(2500);
            rt_s.cgroups.cleanup_all_root_slices();
            // SAFETY: `sync(2)` takes no arguments and safely flushes kernel filesystem buffers.
            unsafe { libc::sync(); }
            sh_s.store(true, Ordering::SeqCst);
        });
    }

    // 5. Start Dual-AND Uninstall Self-Destruct Watchdog + Idle Upgrade Handoff (safe against APK upgrade!)
    {
        let rt_u = Arc::clone(&runtime);
        let rt_w = Arc::clone(&runtime);
        let sh_u = Arc::clone(&shutdown);
        watchdog::spawn_uninstall_watchdog(
            pkg_name,
            app_data_dir,
            Arc::clone(&shutdown),
            move || rt_w.has_active_workloads(),
            move || {
                rt_u.stop_all(500);
                rt_u.cgroups.cleanup_all_root_slices();
                sh_u.store(true, Ordering::SeqCst);
                std::process::exit(0);
            },
        );
    }

    // 5b. Start zero-idle-wakeup host /data storage reserve guard (5s poll ONLY while running > 0)
    storage::spawn_storage_guard(Arc::clone(&runtime), Arc::clone(&shutdown));

    // 6. Reverse-connect control loop to App's ctrl.sock
    ipc::run_reverse_connect_loop(&ctrl_sock, app_uid, &auth_token, Arc::clone(&runtime), dns.clone(), Arc::clone(&shutdown));

    // Final clean exit
    runtime.wake_storage_guard();
    if let Some(d) = dns {
        d.stop();
    }
    runtime.stop_all(1500);
    runtime.cgroups.cleanup_all_root_slices();
}
