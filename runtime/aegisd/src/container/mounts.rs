//! Security-critical linear container mount primitives:
//! minimal synthetic `/dev`, hardened `/proc` (`hidepid=2,gid=65533`), masked RO `/sys`,
//! L1 host UID 0 `/proc/<pid>` masks, `tmpfs`, `bind_mount`, and `setns`.

use aegis_proto::PROCFS_HIDEPID_GID;
use std::collections::HashSet;
use std::fs;
use std::os::unix::io::AsFd;
use std::path::Path;

use crate::sys::{chmod_cstr, chown_cstr, mknod_dev, mount, open_cloexec, setns, to_cstr};

pub(super) fn setup_minimal_dev(newroot: &str, enable_gpu: bool) -> Result<(), String> {
    let dev = format!("{newroot}/dev");
    fs::create_dir_all(&dev).map_err(|e| format!("mkdir /dev: {e}"))?;
    // /dev MUST allow opening whitelisted pseudo-devices (NO MS_NODEV!), while keeping MS_NOSUID | MS_NOEXEC
    mount_tmpfs(&dev, "mode=755,size=16M", false, true)?;

    // Minimal safe pseudo-devices ONLY (NO /dev/block/*, /dev/mem, /dev/kmsg, /dev/binder!)
    for (name, major, minor, mode) in [
        ("null", 1u32, 3u32, 0o666u32),
        ("zero", 1, 5, 0o666),
        ("full", 1, 7, 0o666),
        ("random", 1, 8, 0o666),
        ("urandom", 1, 9, 0o666),
        ("tty", 5, 0, 0o666),
    ] {
        let p = to_cstr(&format!("{dev}/{name}"), "dev node path")?;
        let _ = mknod_dev(&p, (libc::S_IFCHR | mode) as _, major, minor);
        let _ = chmod_cstr(&p, mode as _);
    }

    // Isolated devpts (newinstance) + /dev/ptmx -> pts/ptmx
    let pts = format!("{dev}/pts");
    fs::create_dir_all(&pts).map_err(|e| format!("mkdir /dev/pts: {e}"))?;
    let pts_c = to_cstr(&pts, "/dev/pts path")?;
    let _ = mount(
        Some(c"devpts"),
        &pts_c,
        Some(c"devpts"),
        libc::MS_NOSUID | libc::MS_NOEXEC,
        Some(c"newinstance,ptmxmode=0666,mode=0620"),
    );
    let _ = std::os::unix::fs::symlink("pts/ptmx", format!("{dev}/ptmx"));

    // Standard fd symlinks
    let _ = std::os::unix::fs::symlink("/proc/self/fd", format!("{dev}/fd"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/0", format!("{dev}/stdin"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/1", format!("{dev}/stdout"));
    let _ = std::os::unix::fs::symlink("/proc/self/fd/2", format!("{dev}/stderr"));

    // /dev/shm tmpfs (512MB)
    let shm = format!("{dev}/shm");
    let _ = fs::create_dir_all(&shm);
    mount_tmpfs(&shm, "mode=1777,size=512M", false, false)?;

    // Pre-create root:root 0644 GC serialization lock file for libaegis-sysvshm.so so guest
    // processes open it strictly O_RDONLY | O_NOFOLLOW | O_CLOEXEC (no O_CREAT -> 100% safe
    // under fs.protected_regular=2 and un-replaceable inside sticky 1777 /dev/shm).
    let shm_gc_lock = to_cstr(&format!("{shm}/.aegis_shm_gc.lock"), "shm gc lock path")?;
    let _lock_fd = open_cloexec(
        &shm_gc_lock,
        libc::O_CREAT | libc::O_EXCL | libc::O_WRONLY | libc::O_NOFOLLOW,
        0o644,
    )
    .map_err(|e| format!("create /dev/shm/.aegis_shm_gc.lock: {e}"))?;
    chown_cstr(&shm_gc_lock, 0, 0)
        .map_err(|e| format!("chown /dev/shm/.aegis_shm_gc.lock: {e}"))?;
    chmod_cstr(&shm_gc_lock, 0o644)
        .map_err(|e| format!("chmod /dev/shm/.aegis_shm_gc.lock: {e}"))?;

    // Optional Adreno GPU whitelist (/dev/kgsl-3d0 + /dev/dma_heap/system + /dev/dma_heap/qcom,system)
    if enable_gpu && Path::new("/dev/kgsl-3d0").exists() {
        let dst = format!("{dev}/kgsl-3d0");
        let _ = fs::write(&dst, b"");
        let _ = bind_mount("/dev/kgsl-3d0", &dst, false, true);

        let heap_dir = format!("{dev}/dma_heap");
        let _ = fs::create_dir_all(&heap_dir);
        for h in ["system", "qcom,system"] {
            let src = format!("/dev/dma_heap/{h}");
            if Path::new(&src).exists() {
                let d = format!("{heap_dir}/{h}");
                let _ = fs::write(&d, b"");
                let _ = bind_mount(&src, &d, false, true);
            }
        }
    }
    Ok(())
}

/// Mount independent per-superblock procfs with `hidepid=2,gid=65533,nosuid,nodev,noexec`
/// (explicit non-zero unused gid prevents UID 0 / GID 0 from silently bypassing hidepid=2!).
pub(super) fn mount_hardened_proc(target: &str, read_only: bool) -> Result<(), String> {
    let dst = to_cstr(target, "procfs target")?;
    let opts = to_cstr(&format!("hidepid=2,gid={PROCFS_HIDEPID_GID}"), "procfs mount opts")?;
    let mut flags = libc::MS_NOSUID | libc::MS_NODEV | libc::MS_NOEXEC;
    if read_only {
        flags |= libc::MS_RDONLY;
    }

    mount(Some(c"proc"), &dst, Some(c"proc"), flags, Some(&opts))
        .map_err(|e| format!("mount hardened procfs({target}, ro={read_only}) failed: {e}"))?;

    // Mask sensitive kernel files under /proc
    for rel in [
        "sysrq-trigger",
        "kcore",
        "kmsg",
        "keys",
        "acpi",
        "scsi",
        "timer_list",
    ] {
        let p = format!("{target}/{rel}");
        if Path::new(&p).exists() {
            if Path::new(&p).is_dir() {
                let _ = mount_tmpfs(&p, "mode=000,size=4k", true, false);
            } else {
                let _ = bind_mount("/dev/null", &p, true, true);
            }
        }
    }
    // Remount /proc/sys read-only
    let proc_sys = format!("{target}/sys");
    if Path::new(&proc_sys).exists() {
        let _ = bind_mount(&proc_sys, &proc_sys, true, true);
    }
    Ok(())
}

pub(super) fn mount_hardened_sys(target: &str) -> Result<(), String> {
    let dst = to_cstr(target, "sysfs target")?;
    let _ = mount(
        Some(c"sysfs"),
        &dst,
        Some(c"sysfs"),
        libc::MS_RDONLY | libc::MS_NOSUID | libc::MS_NODEV | libc::MS_NOEXEC,
        None,
    );
    for rel in ["power", "firmware", "fs/selinux", "kernel/debug", "block"] {
        let p = format!("{target}/{rel}");
        if Path::new(&p).is_dir() {
            let _ = mount_tmpfs(&p, "mode=000,size=4k", true, false);
        }
    }
    Ok(())
}

pub(super) fn collect_host_uid0_pids(container_pids: &HashSet<i32>) -> Vec<i32> {
    let mut out = Vec::new();
    if let Ok(entries) = fs::read_dir("/proc") {
        for ent in entries.flatten() {
            if let Ok(pid) = ent.file_name().to_string_lossy().parse::<i32>() {
                if container_pids.contains(&pid) {
                    continue;
                }
                if let Ok(st) = fs::read_to_string(format!("/proc/{pid}/status")) {
                    for line in st.lines() {
                        if let Some(rest) = line.strip_prefix("Uid:") {
                            if rest.split_whitespace().next() == Some("0") {
                                out.push(pid);
                            }
                            break;
                        }
                    }
                }
            }
        }
    }
    out
}

/// On L1 (GKI 5.15), statically bind-mask every host UID 0 PID directory (/proc/1, vold, netd, aegisd...)
/// inside Lane B's private sub-Mount-NS using a shared empty read-only tmpfs directory.
pub(super) fn mask_host_uid0_proc_dirs(host_root_pids: &[i32]) {
    let mask_dir = "/run/aegis/.proc_mask";
    let _ = fs::create_dir_all(mask_dir);
    if mount_tmpfs(mask_dir, "mode=000,size=4k", true, false).is_err() {
        return;
    }
    for &pid in host_root_pids {
        let target = format!("/proc/{pid}");
        if Path::new(&target).is_dir() {
            let _ = bind_mount(mask_dir, &target, true, true);
        }
    }
}

pub(super) fn mount_tmpfs(
    target: &str,
    opts: &str,
    read_only: bool,
    allow_dev: bool,
) -> Result<(), String> {
    let dst = to_cstr(target, "tmpfs target")?;
    let data = to_cstr(opts, "tmpfs mount opts")?;
    let mut flags = libc::MS_NOSUID;
    if allow_dev {
        flags |= libc::MS_NOEXEC;
    } else {
        flags |= libc::MS_NODEV;
    }
    if read_only {
        flags |= libc::MS_RDONLY;
    }
    mount(Some(c"tmpfs"), &dst, Some(c"tmpfs"), flags, Some(&data))
        .map_err(|e| format!("mount tmpfs {target} failed: {e}"))
}

pub(super) fn bind_mount(
    src: &str,
    dst: &str,
    read_only: bool,
    noexec: bool,
) -> Result<(), String> {
    let src_c = to_cstr(src, "bind mount src")?;
    let dst_c = to_cstr(dst, "bind mount dst")?;
    mount(Some(&src_c), &dst_c, None, libc::MS_BIND | libc::MS_REC, None)
        .map_err(|e| format!("bind mount {src} -> {dst} failed: {e}"))?;
    if read_only {
        let mut rflags =
            libc::MS_BIND | libc::MS_REMOUNT | libc::MS_RDONLY | libc::MS_NOSUID | libc::MS_NODEV;
        if noexec {
            rflags |= libc::MS_NOEXEC;
        }
        let _ = mount(None, &dst_c, None, rflags, None);
    }
    Ok(())
}

pub(super) fn enter_ns(pid: i32, ns_name: &str, nstype: libc::c_int) -> Result<(), String> {
    let p = to_cstr(&format!("/proc/{pid}/ns/{ns_name}"), "ns path")?;
    let fd = open_cloexec(&p, libc::O_RDONLY, 0)
        .map_err(|e| format!("open /proc/{pid}/ns/{ns_name} failed: {e}"))?;
    setns(fd.as_fd(), nstype).map_err(|e| format!("setns({ns_name}) failed: {e}"))
}
