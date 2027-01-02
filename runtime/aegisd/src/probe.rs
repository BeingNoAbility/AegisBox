use aegis_proto::{
    compute_safe_max_disk_gb, host_data_reserve_bytes, AdrenoTurnipTier, CgroupProbe, GpuMode,
    ProbeReport, SecurityTier, DAEMON_PROTOCOL_REV, DISK_LINUX_MAX_GB,
    HOST_DATA_LOW_WARNING_BUFFER_BYTES,
};
use std::ffi::{CStr, CString};
use std::fs;
use std::os::unix::io::AsRawFd;
use std::path::Path;

use crate::landlock::probe_landlock_abi;

const KGSL_PROP_DEVICE_INFO: u32 = 0x1;
/// Linux 64-bit `_IOWR(0x09, 0x2, struct kgsl_device_getproperty)` where `sizeof == 24` (`0x18`).
const IOCTL_KGSL_DEVICE_GETPROPERTY: u32 = 0xC018_0902;

#[repr(C)]
struct KgslDeviceGetProperty {
    prop_type: u32,
    _pad: u32,
    value: *mut libc::c_void,
    sizebytes: usize,
}

#[repr(C)]
struct KgslDevInfo {
    device_id: u32,
    chip_id: u32,
    mmu_enabled: u32,
    gmem_gpubaseaddr: libc::c_ulong,
    gpu_id: u32,
    gmem_sizebytes: usize,
}

#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<KgslDeviceGetProperty>() == 24);
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<KgslDevInfo>() == 40);

fn parse_adreno_series_from_model(model: &str) -> Option<u32> {
    let lower = model.to_ascii_lowercase();
    let idx = lower.find("adreno")?;
    let rest = &lower[idx + "adreno".len()..];
    let trimmed = rest.trim_start_matches(|c: char| !c.is_ascii_alphanumeric());
    // Adreno X1-xx (Snapdragon X Elite) belongs to A7xx Gen2.
    if trimmed.starts_with("x1") {
        return Some(7);
    }
    let digits_start = rest.find(|c: char| c.is_ascii_digit())?;
    let digits: String = rest[digits_start..]
        .chars()
        .take_while(|c| c.is_ascii_digit())
        .collect();
    if digits.len() >= 3 {
        let num = digits[..3].parse::<u32>().ok()?;
        Some(num / 100)
    } else {
        None
    }
}

/// Classify Qualcomm Adreno GPU Turnip support tier from sysfs `gpu_model` and/or KGSL `chip_id`:
/// - A5xx and older (`Adreno[1-5]xx`, legacy `chip_id >> 24` in `1..=5`): `Unsupported`
/// - A6xx / A7xx (`Adreno[67]xx`, `AdrenoX1-*`, legacy major `6`/`7`, or Gen7 `0x43xxxxxx` e.g.
///   A740 `0x43050a01` / A750 `0x43051401` / X1-85 `0x43050c01`): `Supported`
/// - A8xx+ (`Adreno[89]xx`, Gen8 `0x44xxxxxx` e.g. A825 `0x44030000` / A830 `0x44050000`,
///   or legacy major `8..=0x3f`): `Experimental`
/// - Otherwise: `Unknown` (fail-open for `GpuMode::Auto`).
pub(crate) fn classify_adreno_turnip_tier(
    gpu_model: Option<&str>,
    chip_id: Option<u32>,
) -> AdrenoTurnipTier {
    if let Some(series) = gpu_model.and_then(parse_adreno_series_from_model) {
        return match series {
            1..=5 => AdrenoTurnipTier::Unsupported,
            6 | 7 => AdrenoTurnipTier::Supported,
            8.. => AdrenoTurnipTier::Experimental,
            _ => AdrenoTurnipTier::Unknown,
        };
    }
    if let Some(id) = chip_id.filter(|&v| v != 0) {
        let major = id >> 24;
        return match major {
            1..=5 => AdrenoTurnipTier::Unsupported,
            6 | 7 | 0x43 => AdrenoTurnipTier::Supported,
            8..=0x3f | 0x44..=u32::MAX => AdrenoTurnipTier::Experimental,
            _ => AdrenoTurnipTier::Unknown,
        };
    }
    AdrenoTurnipTier::Unknown
}

fn probe_kgsl_chip_id() -> Option<u32> {
    let fd = crate::sys::open_cloexec(c"/dev/kgsl-3d0", libc::O_RDONLY, 0)
        .or_else(|_| crate::sys::open_cloexec(c"/dev/kgsl-3d0", libc::O_RDWR, 0))
        .ok()?;
    let mut info = KgslDevInfo {
        device_id: 0,
        chip_id: 0,
        mmu_enabled: 0,
        gmem_gpubaseaddr: 0,
        gpu_id: 0,
        gmem_sizebytes: 0,
    };
    let mut prop = KgslDeviceGetProperty {
        prop_type: KGSL_PROP_DEVICE_INFO,
        _pad: 0,
        value: (&mut info as *mut KgslDevInfo).cast::<libc::c_void>(),
        sizebytes: std::mem::size_of::<KgslDevInfo>(),
    };
    // SAFETY: `fd` is an open `/dev/kgsl-3d0` descriptor, `prop` matches the 64-bit Linux KGSL
    // `struct kgsl_device_getproperty` ABI (24 bytes), and `prop.value` points to valid writable
    // `KgslDevInfo` storage of `prop.sizebytes` bytes for the duration of the ioctl.
    let rc = unsafe { libc::ioctl(fd.as_raw_fd(), IOCTL_KGSL_DEVICE_GETPROPERTY as _, &mut prop) };
    if rc == 0 && info.chip_id != 0 {
        Some(info.chip_id)
    } else {
        None
    }
}

fn probe_adreno_kgsl() -> (Option<String>, AdrenoTurnipTier) {
    let sysfs_model = fs::read_to_string("/sys/class/kgsl/kgsl-3d0/gpu_model")
        .ok()
        .map(|s| s.trim_end_matches('\0').trim().to_string())
        .filter(|s| !s.is_empty());
    let chip_id = probe_kgsl_chip_id();
    let tier = classify_adreno_turnip_tier(sysfs_model.as_deref(), chip_id);
    let model = sysfs_model.or_else(|| chip_id.map(|id| format!("Adreno(0x{id:08x})")));
    (model, tier)
}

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
    let (has_netns_tproxy, has_netns_tproxy_v6) = if has_net_ns {
        crate::tproxy::probe_netns_tproxy_live()
    } else {
        (false, false)
    };
    let has_user_ns = probe_unshare_flag(libc::CLONE_NEWUSER);
    let has_sysvipc = probe_sysvipc();
    let has_seccomp_unotify = probe_seccomp_unotify();
    let has_binfmt_misc = Path::new("/proc/sys/fs/binfmt_misc").exists()
        || fs::read_to_string("/proc/filesystems")
            .map(|s| s.contains("binfmt_misc"))
            .unwrap_or(false);

    let has_kgsl = Path::new("/dev/kgsl-3d0").exists();
    let (adreno_gpu_model, adreno_turnip_tier) = if has_kgsl {
        probe_adreno_kgsl()
    } else {
        (None, AdrenoTurnipTier::Unknown)
    };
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
    let recommended_gpu_mode = GpuMode::Track2VirglVenus;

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
        has_netns_tproxy,
        has_netns_tproxy_v6,
        has_user_ns,
        has_sysvipc,
        has_seccomp_unotify,
        has_binfmt_misc,
        has_kgsl,
        adreno_gpu_model,
        adreno_turnip_tier,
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classify_adreno_unsupported_a5xx_and_older() {
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno540"), None),
            AdrenoTurnipTier::Unsupported
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno (TM) 530"), Some(0x0503_0004)),
            AdrenoTurnipTier::Unsupported
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno430"), None),
            AdrenoTurnipTier::Unsupported
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno330"), None),
            AdrenoTurnipTier::Unsupported
        );
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x0504_0001)),
            AdrenoTurnipTier::Unsupported
        );
    }

    #[test]
    fn classify_adreno_supported_a6xx_and_a7xx() {
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno650"), None),
            AdrenoTurnipTier::Supported
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno740v1"), Some(0x4305_0a01)),
            AdrenoTurnipTier::Supported
        );
        // Chip-ID-only fallback: A650 (0x06050000), A730 (0x07030001), A740 (0x43050a01), A750 (0x43051401)
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x0605_0000)),
            AdrenoTurnipTier::Supported
        );
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x0703_0001)),
            AdrenoTurnipTier::Supported
        );
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x4305_0a01)),
            AdrenoTurnipTier::Supported
        );
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x4305_1401)),
            AdrenoTurnipTier::Supported
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("AdrenoX1-85"), Some(0x4305_0c01)),
            AdrenoTurnipTier::Supported
        );
    }

    #[test]
    fn classify_adreno_experimental_a8xx() {
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno830"), None),
            AdrenoTurnipTier::Experimental
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno (TM) 830"), Some(0x4405_0001)),
            AdrenoTurnipTier::Experimental
        );
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x4405_0000)),
            AdrenoTurnipTier::Experimental
        );
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x4403_0000)),
            AdrenoTurnipTier::Experimental
        );
        assert_eq!(
            classify_adreno_turnip_tier(None, Some(0x0803_0000)),
            AdrenoTurnipTier::Experimental
        );
    }

    #[test]
    fn classify_adreno_unknown_fails_open() {
        assert_eq!(
            classify_adreno_turnip_tier(None, None),
            AdrenoTurnipTier::Unknown
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("CustomVendorGPU"), Some(0)),
            AdrenoTurnipTier::Unknown
        );
        assert_eq!(
            classify_adreno_turnip_tier(Some("Adreno"), None),
            AdrenoTurnipTier::Unknown
        );
    }
}
