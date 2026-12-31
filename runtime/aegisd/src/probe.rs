use aegis_proto::{
    compute_safe_max_disk_gb, host_data_reserve_bytes, CgroupProbe, GpuMode, ProbeReport,
    SecurityTier, DAEMON_PROTOCOL_REV, DISK_LINUX_MAX_GB, HOST_DATA_LOW_WARNING_BUFFER_BYTES,
};
use std::ffi::{CStr, CString};
use std::fs;
use std::path::Path;

use crate::landlock::probe_landlock_abi;

#[cfg(target_os = "android")]
extern "C" {
    fn __system_property_get(name: *const libc::c_char, value: *mut libc::c_char) -> libc::c_int;
}

fn read_android_prop(name: &str) -> String {
    #[cfg(target_os = "android")]
    {
        if let Ok(cname) = CString::new(name) {
            let mut buf = [0u8; 92];
            // SAFETY: `cname` is a valid NUL-terminated C string and `buf` has length 92
            // (`PROP_VALUE_MAX`), satisfying Bionic's `__system_property_get` contract.
            let n = unsafe {
                __system_property_get(cname.as_ptr(), buf.as_mut_ptr() as *mut libc::c_char)
            };
            if n > 0 {
                return String::from_utf8_lossy(&buf[..n as usize]).trim().to_string();
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    let _ = name;
    String::new()
}

fn probe_unshare_flag(flag: libc::c_int) -> bool {
    // SAFETY: Forked child executes only `unshare(2)` and `_exit(2)` without touching parent
    // heap allocations or Rust locks.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return false;
    }
    if pid == 0 {
        let code = if crate::sys::unshare(flag).is_ok() { 0 } else { 1 };
        // SAFETY: Disposable probe child exits immediately without running destructors.
        unsafe { libc::_exit(code) };
    }
    match crate::sys::waitpid_status(pid, 0) {
        Ok((_, status)) => libc::WIFEXITED(status) && libc::WEXITSTATUS(status) == 0,
        Err(_) => false,
    }
}

/// Runtime end-to-end probe for M5a transparent `CLONE_NEWNET` + `/dev/tun` (`aegis0`) egress.
/// Runs inside a disposable forked child so zero interfaces or namespaces persist in `aegisd`:
/// 1) Creates & brings up `aegis0` (`10.88.0.2/24`, default route via `10.88.0.1`) via production ioctls.
/// 2) Drops credentials to our canonical `netd`-exempt synthetic high-UserId OCI UID (`200_008_000`,
///    groups `[200_008_000, 3003]`).
/// 3) Sends an IPv4 UDP datagram to `198.51.100.1:53` AND verifies the IPv4 UDP packet actually arrives
///    on `tun_fd` via `poll` + `read` — catching BOTH synchronous `-EPERM` AND silent Android 15+
///    `netd.c` eBPF `BACKGROUND_MATCH` `BPF_DROP`!
fn probe_netns_tun() -> bool {
    use std::net::UdpSocket;
    use std::os::unix::io::{AsFd, AsRawFd};

    if !Path::new("/dev/tun").exists() && !Path::new("/dev/net/tun").exists() {
        return false;
    }
    let probe_uid = aegis_proto::oci_uid_block_for_instance(100).0;
    // SAFETY: Forked probe child runs isolated namespace/TUN setup on stack/OS primitives and
    // terminates unconditionally via `_exit(2)` without mutating parent state.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return false;
    }
    if pid == 0 {
        let code = (|| -> i32 {
            if crate::sys::unshare(libc::CLONE_NEWNET).is_err() {
                return 1;
            }
            let Ok(tun_file) = crate::oci_tun::create_netns_tun_aegis0() else {
                return 2;
            };
            let gids: [libc::gid_t; 2] = [
                probe_uid as libc::gid_t,
                aegis_proto::AID_INET_GID as libc::gid_t,
            ];
            if crate::sys::set_supplementary_groups(&gids).is_err() {
                return 3;
            }
            if crate::sys::setresgid_all(probe_uid).is_err() {
                return 4;
            }
            if crate::sys::setresuid_all(probe_uid).is_err() {
                return 5;
            }
            let Ok(sock) = UdpSocket::bind("0.0.0.0:0") else {
                return 6;
            };
            if sock.send_to(b"AEGIS_TUN_PROBE", "198.51.100.1:53").is_err() {
                return 7;
            }
            let mut pfd = libc::pollfd {
                fd: tun_file.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            };
            let mut got_ipv4_udp = false;
            for _ in 0..8 {
                // SAFETY: `pfd` is a valid stack-allocated `pollfd` referencing live `tun_file`.
                let pr = unsafe { libc::poll(&mut pfd, 1, 250) };
                if pr <= 0 {
                    break;
                }
                let mut buf = [0u8; 2048];
                let Ok(n) = crate::sys::read_fd(tun_file.as_fd(), &mut buf) else {
                    break;
                };
                if n >= 28
                    && (buf[0] >> 4) == 4
                    && buf[9] == 17
                    && buf[16..20] == [198, 51, 100, 1]
                {
                    got_ipv4_udp = true;
                    break;
                }
            }
            drop(sock);
            drop(tun_file);
            if got_ipv4_udp { 0 } else { 8 }
        })();
        // SAFETY: Disposable probe child exits immediately without unwinding into parent handlers.
        unsafe { libc::_exit(code) };
    }
    match crate::sys::waitpid_status(pid, 0) {
        Ok((_, status)) => libc::WIFEXITED(status) && libc::WEXITSTATUS(status) == 0,
        Err(_) => false,
    }
}

fn probe_sysvipc() -> bool {
    // Bionic libc omits SysV IPC wrappers, so invoke the raw kernel syscalls directly.
    const IPC_PRIVATE: libc::c_int = 0;
    const IPC_CREAT: libc::c_int = 0o1000;
    const IPC_RMID: libc::c_int = 0;
    // SAFETY: `SYS_shmget` takes scalar IPC key/size/flags; `SYS_shmctl(IPC_RMID)` accepts a
    // NULL `shmid_ds` pointer to immediately destroy the temporary probe segment.
    unsafe {
        let shmid = libc::syscall(libc::SYS_shmget, IPC_PRIVATE, 4096usize, IPC_CREAT | 0o600);
        if shmid >= 0 {
            let _ = libc::syscall(libc::SYS_shmctl, shmid, IPC_RMID, std::ptr::null_mut::<libc::c_void>());
            true
        } else {
            false
        }
    }
}

fn probe_seccomp_unotify() -> bool {
    // Check kernel support via seccomp(SECCOMP_GET_ACTION_AVAIL, 0, &SECCOMP_RET_USER_NOTIF)
    const SECCOMP_GET_ACTION_AVAIL: libc::c_ulong = 2;
    const SECCOMP_RET_USER_NOTIF: u32 = 0x7fc0_0000;
    let action: u32 = SECCOMP_RET_USER_NOTIF;
    // SAFETY: `&action` points to a valid aligned `u32` action value read by `seccomp(2)`.
    let rc = unsafe {
        libc::syscall(
            libc::SYS_seccomp,
            SECCOMP_GET_ACTION_AVAIL,
            0usize,
            &action as *const u32,
        )
    };
    rc == 0
}

pub fn probe_cgroups() -> CgroupProbe {
    let mut v2_root = String::from("/sys/fs/cgroup");
    let mut v1_memcg_root = None;
    let mut v1_cpuset_root = None;
    let mut v1_cpuset_noprefix = false;
    let mut v1_cpuctl_root = None;

    if let Ok(mounts) = fs::read_to_string("/proc/mounts") {
        for line in mounts.lines() {
            let parts: Vec<&str> = line.split_whitespace().collect();
            if parts.len() < 4 {
                continue;
            }
            let mountpoint = parts[1];
            let fstype = parts[2];
            let opts = parts[3];

            if fstype == "cgroup2" {
                v2_root = mountpoint.to_string();
            } else if fstype == "cgroup" {
                let opt_list: Vec<&str> = opts.split(',').collect();
                if opt_list.contains(&"memory") {
                    v1_memcg_root = Some(mountpoint.to_string());
                }
                if opt_list.contains(&"cpuset") {
                    v1_cpuset_root = Some(mountpoint.to_string());
                    v1_cpuset_noprefix = opt_list.contains(&"noprefix");
                }
                if opt_list.contains(&"cpu") {
                    v1_cpuctl_root = Some(mountpoint.to_string());
                }
            }
        }
    }

    let controllers = fs::read_to_string(format!("{v2_root}/cgroup.controllers")).unwrap_or_default();
    let ctrl_set: Vec<&str> = controllers.split_whitespace().collect();
    let v2_has_memory = ctrl_set.contains(&"memory");
    let v2_has_cpuset = ctrl_set.contains(&"cpuset");
    let v2_has_cpu = ctrl_set.contains(&"cpu");

    // Probe cgroup.kill & cgroup.freeze existence by checking an existing sub-cgroup (e.g. uid_0) or kernel >= 5.14
    let v2_has_freeze = Path::new(&format!("{v2_root}/uid_0/cgroup.freeze")).exists()
        || kernel_version_at_least(5, 2);
    let v2_has_kill = Path::new(&format!("{v2_root}/uid_0/cgroup.kill")).exists()
        || kernel_version_at_least(5, 14);

    CgroupProbe {
        v2_root,
        v2_has_kill,
        v2_has_freeze,
        v2_has_memory,
        v2_has_cpuset,
        v2_has_cpu,
        v1_memcg_root,
        v1_cpuset_root,
        v1_cpuset_noprefix,
        v1_cpuctl_root,
    }
}

pub fn kernel_version_at_least(req_major: u32, req_minor: u32) -> bool {
    let rel = get_uname_release();
    let mut parts = rel.split('.');
    let major = parts.next().and_then(|s| s.parse::<u32>().ok()).unwrap_or(0);
    let minor = parts
        .next()
        .and_then(|s| s.split('-').next())
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(0);
    (major, minor) >= (req_major, req_minor)
}

fn read_uname() -> Option<libc::utsname> {
    let mut uts = std::mem::MaybeUninit::<libc::utsname>::uninit();
    // SAFETY: `uts` points to writable `libc::utsname` storage initialized by `uname(2)` on 0.
    if unsafe { libc::uname(uts.as_mut_ptr()) } == 0 {
        // SAFETY: `libc::uname` returned 0, guaranteeing all `uts` string fields are initialized
        // and NUL-terminated.
        Some(unsafe { uts.assume_init() })
    } else {
        None
    }
}

fn get_uname_release() -> String {
    match read_uname() {
        Some(uts) => {
            // SAFETY: `uname(2)` guarantees `uts.release` is a NUL-terminated C string.
            unsafe { CStr::from_ptr(uts.release.as_ptr()) }
                .to_string_lossy()
                .into_owned()
        }
        None => String::from("unknown"),
    }
}

fn get_uname_machine() -> String {
    match read_uname() {
        Some(uts) => {
            // SAFETY: `uname(2)` guarantees `uts.machine` is a NUL-terminated C string.
            unsafe { CStr::from_ptr(uts.machine.as_ptr()) }
                .to_string_lossy()
                .into_owned()
        }
        None => String::from("unknown"),
    }
}

pub fn statvfs_data() -> (u64, u64) {
    match crate::sys::statvfs(c"/data") {
        Ok(st) => {
            let frsize = if st.f_frsize > 0 { st.f_frsize as u64 } else { st.f_bsize as u64 };
            let total = (st.f_blocks as u64).saturating_mul(frsize);
            let avail = (st.f_bavail as u64).saturating_mul(frsize);
            (total, avail)
        }
        Err(_) => (0, 0),
    }
}

pub fn probe_system() -> ProbeReport {
    let kernel_release = get_uname_release();
    let arch = get_uname_machine();
    // SAFETY: `sysconf(_SC_PAGESIZE)` queries a scalar OS parameter with no pointer arguments.
    let page_size = unsafe { libc::sysconf(libc::_SC_PAGESIZE) }.max(4096) as u64;

    let selinux_enforcing = fs::read_to_string("/sys/fs/selinux/enforce")
        .map(|s| s.trim() == "1")
        .unwrap_or(false);
    let selinux_label = fs::read_to_string("/proc/self/attr/current")
        .unwrap_or_else(|_| "unknown".into())
        .trim_end_matches('\0')
        .trim()
        .to_string();

    let landlock_abi = probe_landlock_abi();
    let security_tier = if landlock_abi >= 6 {
        SecurityTier::L3LandlockV6
    } else if landlock_abi >= 1 {
        SecurityTier::L2LandlockFs
    } else {
        SecurityTier::L1Stock515
    };

    let has_uts_ns = probe_unshare_flag(libc::CLONE_NEWUTS);
    let has_pid_ns = probe_unshare_flag(libc::CLONE_NEWPID);
    let has_ipc_ns = probe_unshare_flag(libc::CLONE_NEWIPC);
    let has_net_ns = probe_unshare_flag(libc::CLONE_NEWNET);
    let has_netns_tun = if has_net_ns { probe_netns_tun() } else { false };
    let has_user_ns = probe_unshare_flag(libc::CLONE_NEWUSER);
    let has_sysvipc = probe_sysvipc();
    let has_seccomp_unotify = probe_seccomp_unotify();
    let has_binfmt_misc = Path::new("/proc/sys/fs/binfmt_misc").exists()
        || fs::read_to_string("/proc/filesystems")
            .map(|s| s.contains("binfmt_misc"))
            .unwrap_or(false);

    let has_kgsl = Path::new("/dev/kgsl-3d0").exists();
    let has_mali = Path::new("/dev/mali0").exists();
    let has_dma_heap_system = Path::new("/dev/dma_heap/system").exists();
    let has_dma_heap_qcom = Path::new("/dev/dma_heap/qcom,system").exists();

    let prop_egl = read_android_prop("ro.hardware.egl");
    let prop_vk = read_android_prop("ro.hardware.vulkan");
    let gpu_egl_hardware = match (prop_egl.is_empty(), prop_vk.is_empty()) {
        (false, false) if prop_egl != prop_vk => format!("{prop_egl}/{prop_vk}"),
        (false, _) => prop_egl,
        (_, false) => prop_vk,
        _ if has_kgsl => "adreno-kgsl".into(),
        _ if has_mali => "mali".into(),
        _ => "generic-egl".into(),
    };
    let recommended_gpu_mode = if has_kgsl {
        GpuMode::Track1AdrenoTurnip
    } else {
        GpuMode::Track2VirglVenus
    };

    let (data_total_bytes, data_avail_bytes) = statvfs_data();
    let data_reserve_bytes = host_data_reserve_bytes(data_total_bytes);
    let safe_max_disk_gb =
        compute_safe_max_disk_gb(data_total_bytes, data_avail_bytes, DISK_LINUX_MAX_GB);
    let has_resize2fs = crate::storage::has_resize2fs();
    let host_low_storage = data_total_bytes > 0
        && data_avail_bytes
            < data_reserve_bytes.saturating_add(HOST_DATA_LOW_WARNING_BUFFER_BYTES);
    let cgroup = probe_cgroups();

    ProbeReport {
        kernel_release,
        arch,
        page_size,
        selinux_enforcing,
        selinux_label,
        landlock_abi,
        security_tier,
        has_uts_ns,
        has_pid_ns,
        has_ipc_ns,
        has_net_ns,
        has_netns_tun,
        has_user_ns,
        has_sysvipc,
        has_seccomp_unotify,
        has_binfmt_misc,
        has_kgsl,
        has_mali,
        has_dma_heap_system,
        has_dma_heap_qcom,
        gpu_egl_hardware,
        recommended_gpu_mode,
        data_total_bytes,
        data_avail_bytes,
        data_reserve_bytes,
        safe_max_disk_gb,
        has_resize2fs,
        host_low_storage,
        daemon_protocol_rev: DAEMON_PROTOCOL_REV,
        daemon_exe_deleted: crate::watchdog::is_self_exe_deleted(),
        cgroup,
    }
}
