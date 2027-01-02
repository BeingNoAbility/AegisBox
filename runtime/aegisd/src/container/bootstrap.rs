//! Container leader bootstrap: private Mount/UTS/Net NS creation, ext4 / single-layer OverlayFS
//! mounting, Named Volume mounting, `pivot_root` + old root detach, and launching either
//! OCI `aegis-init`, L3 shared-domain `aegis-anchor`, or L1/L2 Lane A `aegis-init`.

use aegis_proto::locale::{resolve_guest_locale_in_root, ResolvedGuestLocale};
use aegis_proto::{
    is_allowed_oci_gid, is_allowed_oci_uid, GpuMode, OciRunSpec, ProbeReport, SecurityTier,
    StartInstanceParams, AID_INET_GID, OCI_UID_BLOCK_SIZE,
};
use std::ffi::CString;
use std::fs;
use std::os::unix::io::{AsFd, AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::path::Path;

use crate::caps::{
    close_fds_from, drop_to_l3_anchor, drop_to_lane_a, drop_to_lane_b_oci, set_no_new_privs,
    set_non_dumpable,
};
use crate::driver_bundle::DriverOverlayInfo;
use crate::driver_elf::{detect_guest_libc, guest_has_vulkan_loader};
use crate::landlock::apply_container_landlock;
use crate::oci::{resolve_oci_user_in_root, validate_volume_target_path};
use crate::oci_net::{bring_up_loopback, rewrite_proxy_url_for_netns};
use crate::seccomp::{install_seccomp, SeccompProfile};
use crate::storage::{
    attach_loop_autoclear, mount_ext4_loop, mount_ext4_loop_ro, resolve_confined_dest,
};
use crate::sys::{
    chdir, chmod_cstr, chown_cstr, dup2_raw, mount, open_cloexec, pivot_root, read_fd, setns,
    setsid, to_cstr, umount2, unshare, write_all_fd,
};
use crate::trust::resolve_guest_tz_in_root;
use crate::unix_util::send_single_fd;

use super::exec::append_proxy_env;
use super::exec_child::run_l3_anchor_loop;
use super::mounts::{
    bind_mount, mask_host_uid0_proc_dirs, mount_hardened_proc, mount_hardened_sys, mount_tmpfs,
    setup_minimal_dev,
};
use super::RLIMIT_NPROC_DEFAULT;

fn mount_loop_ext4(image_path: &str, target: &str, read_only: bool) -> Result<(), String> {
    let (lfd_raw, dev_path) = attach_loop_autoclear(image_path)?;
    // SAFETY: `attach_loop_autoclear` returns a freshly opened, exclusively owned loop FD;
    // wrapping in `OwnedFd` guarantees it closes on both success and mount error before Step 9.
    let _loop_fd = unsafe { OwnedFd::from_raw_fd(lfd_raw) };
    if read_only {
        mount_ext4_loop_ro(&dev_path, target)
    } else {
        mount_ext4_loop(&dev_path, target)
    }
}

fn wait_net_sync_pipe(net_sync_rd: Option<RawFd>) -> Result<(u16, bool), String> {
    let Some(sync_rd_raw) = net_sync_rd else {
        return Ok((0, false));
    };
    // SAFETY: Parent handed exclusive ownership of `net_sync_rd` to this leader child;
    // `sync_rd` drops and closes strictly before Step 9's `close_fds_from`.
    let sync_rd = unsafe { OwnedFd::from_raw_fd(sync_rd_raw) };
    let mut pb = [0u8; 3];
    let mut off = 0usize;
    while off < 3 {
        match read_fd(sync_rd.as_fd(), &mut pb[off..]) {
            Ok(0) => return Err("parent aborted netns bridge setup".into()),
            Ok(n) => off += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return Err("parent aborted netns bridge setup".into()),
        }
    }
    Ok((u16::from_ne_bytes([pb[0], pb[1]]), pb[2] != 0))
}

/// Pre-`fork()` immutable configuration borrowed by the container leader child.
/// Constructed before `fork()` so the child performs zero extra heap allocations to assemble
/// its bootstrap context.
pub(super) struct LeaderBootstrapPlan<'a> {
    pub(super) probe: &'a ProbeReport,
    pub(super) params: &'a StartInstanceParams,
    pub(super) requested_locale: Option<&'a str>,
    pub(super) effective_gpu_mode: GpuMode,
    pub(super) driver_overlay: &'a DriverOverlayInfo,
    pub(super) lane_a_uid: u32,
    pub(super) use_pid_ns: bool,
    pub(super) oci_vol_specs: &'a [(String, String, bool)],
    pub(super) oci_cmd_argv: &'a [String],
    pub(super) oci_host_root_pids: &'a [i32],
    pub(super) host_proxy_url: Option<&'a str>,
    pub(super) system_http_proxy: Option<&'a str>,
    pub(super) isolated_net: bool,
}

/// Named child-side pipe/socket descriptors transferred across `fork()` to the container leader,
/// eliminating positional `RawFd` confusion at compile time.
#[derive(Clone, Copy)]
pub(super) struct LeaderPipeFds {
    pub(super) ready_fd: RawFd,
    pub(super) l3_anchor_ctrl: Option<RawFd>,
    pub(super) ov_fd_send: Option<RawFd>,
    pub(super) pod_net_fd: Option<RawFd>,
    pub(super) net_sync_rd: Option<RawFd>,
    pub(super) oci_notif_send_fd: Option<RawFd>,
}

struct OciLeaderContext<'a> {
    oci: &'a OciRunSpec,
    target_uid: u32,
    target_gid: u32,
    uid_base: u32,
    uid_max: u32,
    guest_tz: Option<&'a str>,
}

/// Set up isolated Mount NS (+ optional `CLONE_NEWNET` for Desktop Transparent or OCI/Pod),
/// synthetic `/dev`, RO `/sys`, `hidepid=2,gid=65533` `/proc`, Named Volumes, `pivot_root`, and
/// launch either L3 shared-domain `aegis-anchor`, OCI `LaneBOciService`/mapped-user `aegis-init`,
/// or Lane A desktop `aegis-init`.
pub(super) fn run_container_leader_child(
    plan: LeaderBootstrapPlan<'_>,
    mut fds: LeaderPipeFds,
) -> Result<(), String> {
    let probe = plan.probe;
    let params = plan.params;
    let oci_spec = params.oci.as_ref();

    // 1. New session & isolated Mount NS (+ UTS NS + Pod setns(CLONE_NEWNET) OR fresh unshare(CLONE_NEWNET)!)
    let _ = setsid();
    let mut ns_flags = libc::CLONE_NEWNS;
    if probe.has_uts_ns {
        ns_flags |= libc::CLONE_NEWUTS;
    }
    if plan.isolated_net && fds.pod_net_fd.is_none() {
        ns_flags |= libc::CLONE_NEWNET;
    }
    unshare(ns_flags).map_err(|e| format!("unshare failed: {e}"))?;
    if let Some(pfd) = fds.pod_net_fd.take() {
        // SAFETY: Parent handed exclusive ownership of `pod_net_fd` to this leader child;
        // wrapping ensures it is closed immediately after `setns` (long before Step 9).
        let pfd_owned = unsafe { OwnedFd::from_raw_fd(pfd) };
        setns(pfd_owned.as_fd(), libc::CLONE_NEWNET)
            .map_err(|e| format!("setns(pod_net_fd, CLONE_NEWNET) failed: {e}"))?;
    } else if plan.isolated_net {
        bring_up_loopback()?;
    }
    if probe.has_uts_ns {
        let host = if oci_spec.is_some() {
            format!("oci-{}", params.id)
        } else {
            format!("aegis-{}", params.id)
        };
        // SAFETY: `host` provides `host.len()` readable ASCII bytes for `sethostname` inside our
        // private UTS namespace.
        unsafe {
            let _ = libc::sethostname(host.as_ptr().cast::<libc::c_char>(), host.len());
        }
    }

    // Disconnect mount propagation completely from Android host
    mount(None, c"/", None, libc::MS_REC | libc::MS_PRIVATE, None)
        .map_err(|_| "MS_PRIVATE failed".to_string())?;

    // 2. Stage rootfs in private RAM tmpfs (/mnt inside our private NS only -> zero host EBUSY!)
    mount(Some(c"tmpfs"), c"/mnt", Some(c"tmpfs"), 0, None)
        .map_err(|e| format!("mount RAM stage tmpfs failed: {e}"))?;

    let newroot = "/mnt/newroot";
    fs::create_dir_all(newroot).map_err(|e| format!("mkdir newroot: {e}"))?;

    // 3. Attach sparse ext4 -b 4096 image (or single-layer OverlayFS: base.img RO + delta.img RW!)
    if let Some(delta_path) = params
        .overlay_delta_path
        .as_deref()
        .filter(|p| !p.is_empty() && Path::new(p).exists())
    {
        let lower_dir = "/mnt/ov_lower";
        let upper_mnt = "/mnt/ov_upper";
        fs::create_dir_all(lower_dir).map_err(|e| format!("mkdir ov_lower: {e}"))?;
        fs::create_dir_all(upper_mnt).map_err(|e| format!("mkdir ov_upper: {e}"))?;

        mount_loop_ext4(&params.image_path, lower_dir, true)?;
        mount_loop_ext4(delta_path, upper_mnt, false)?;

        fs::create_dir_all("/mnt/ov_upper/upper").map_err(|e| format!("mkdir ov upper: {e}"))?;
        fs::create_dir_all("/mnt/ov_upper/work").map_err(|e| format!("mkdir ov work: {e}"))?;

        let ov_opts_on = c"lowerdir=/mnt/ov_lower,upperdir=/mnt/ov_upper/upper,workdir=/mnt/ov_upper/work,override_creds=on";
        let ov_res = mount(
            Some(c"overlay"),
            c"/mnt/newroot",
            Some(c"overlay"),
            0,
            Some(ov_opts_on),
        )
        .or_else(|e| {
            if e.raw_os_error() == Some(libc::EINVAL) {
                let ov_opts_plain =
                    c"lowerdir=/mnt/ov_lower,upperdir=/mnt/ov_upper/upper,workdir=/mnt/ov_upper/work";
                mount(
                    Some(c"overlay"),
                    c"/mnt/newroot",
                    Some(c"overlay"),
                    0,
                    Some(ov_opts_plain),
                )
            } else {
                Err(e)
            }
        });
        ov_res.map_err(|e| format!("mount single-layer overlayfs failed: {e}"))?;

        if let Some(sfd) = fds.ov_fd_send.take() {
            // SAFETY: Parent transferred exclusive ownership of `ov_fd_send` to this child;
            // wrapping closes it immediately after sending `/mnt/ov_upper` (before Step 9).
            let send_sock = unsafe { OwnedFd::from_raw_fd(sfd) };
            if let Ok(dir_fd) = open_cloexec(
                c"/mnt/ov_upper",
                libc::O_RDONLY | libc::O_DIRECTORY,
                0,
            ) {
                let _ = send_single_fd(send_sock.as_raw_fd(), dir_fd.as_raw_fd());
            }
        }
    } else {
        mount_loop_ext4(&params.image_path, newroot, false)?;
    }

    // 3b. Mount single-writer Named Volumes inside container's private Mount NS BEFORE pivot_root
    for (vol_img, target_rel, read_only) in plan.oci_vol_specs {
        let rel_trim = target_rel.trim_start_matches('/');
        let dst_path = resolve_confined_dest(Path::new(newroot), Path::new(rel_trim))?;
        let resolved_rel = dst_path
            .strip_prefix(Path::new(newroot))
            .map_err(|_| format!("volume target escaped newroot: {}", dst_path.display()))?;
        let resolved_guest = format!("/{}", resolved_rel.to_string_lossy().trim_start_matches('/'));
        validate_volume_target_path(&resolved_guest)?;
        if let Ok(m) = fs::symlink_metadata(&dst_path) {
            if m.file_type().is_symlink() {
                return Err(format!(
                    "volume target '{target_rel}' must not be a symlink (symlink redirection blocked)"
                ));
            }
            if !m.is_dir() {
                return Err(format!(
                    "volume target '{target_rel}' exists and is not a directory"
                ));
            }
        }
        fs::create_dir_all(&dst_path)
            .map_err(|e| format!("mkdir volume target {}: {e}", dst_path.display()))?;
        mount_loop_ext4(vol_img, &dst_path.to_string_lossy(), *read_only)?;
    }

    // 4. Populate synthetic minimal /dev (NO /dev/block/*, /dev/mem, /dev/binder!)
    setup_minimal_dev(newroot, plan.effective_gpu_mode == GpuMode::Track1AdrenoTurnip)?;

    // 5. Mount independent per-superblock /proc with hidepid=2,gid=65533,nosuid,nodev,noexec
    let proc_dir = format!("{newroot}/proc");
    let _ = fs::create_dir_all(&proc_dir);
    let oci_l1_ro_proc = oci_spec.is_some()
        && !plan.use_pid_ns
        && probe.security_tier == SecurityTier::L1Stock515;
    mount_hardened_proc(&proc_dir, oci_l1_ro_proc)?;

    // 6. Mount read-only masked /sys
    let sys_dir = format!("{newroot}/sys");
    let _ = fs::create_dir_all(&sys_dir);
    mount_hardened_sys(&sys_dir)?;

    // 7. Mount RAM /run (128M) + bind-mount RO helper binaries, socket dir, and Lane A XDG_RUNTIME_DIR
    let run_dir = format!("{newroot}/run");
    let _ = fs::create_dir_all(&run_dir);
    mount_tmpfs(&run_dir, "mode=755,size=128M", false, false)?;
    let bin_dst = format!("{run_dir}/aegis/bin");
    let host_dst = format!("{run_dir}/aegis/host");
    fs::create_dir_all(&bin_dst).map_err(|e| format!("mkdir /run/aegis/bin: {e}"))?;
    fs::create_dir_all(&host_dst).map_err(|e| format!("mkdir /run/aegis/host: {e}"))?;
    if oci_spec.is_none() {
        let user_run = format!("{run_dir}/user/{}", plan.lane_a_uid);
        if fs::create_dir_all(&user_run).is_ok() {
            if let Ok(uc) = CString::new(user_run.as_str()) {
                let _ = chown_cstr(&uc, plan.lane_a_uid, plan.lane_a_uid);
                let _ = chmod_cstr(&uc, 0o700);
            }
        }
    }

    let ready_file = format!("{run_dir}/aegis/init.ready");
    if fs::write(&ready_file, b"").is_ok() {
        if let Ok(rc) = CString::new(ready_file.as_str()) {
            let _ = chown_cstr(&rc, plan.lane_a_uid, plan.lane_a_uid);
            let _ = chmod_cstr(&rc, 0o644);
        }
    }

    bind_mount(&params.host_socket_dir, &host_dst, false, true)?;
    let tmp_dir = format!("{newroot}/tmp");
    match fs::symlink_metadata(&tmp_dir) {
        Ok(meta) if meta.file_type().is_symlink() || !meta.is_dir() => {
            return Err("container /tmp must be a non-symlink directory".into());
        }
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir(&tmp_dir).map_err(|e| format!("create container /tmp failed: {e}"))?;
        }
        Err(e) => return Err(format!("inspect container /tmp failed: {e}")),
    }
    if let Ok(tc) = CString::new(tmp_dir.as_str()) {
        // Own `/tmp` as `root:root` BEFORE setting sticky `01777` so `fs.protected_symlinks = 1`
        // allows Lane A (`UID 8001+`) to follow our `root:root` compat symlink while preventing
        // Lane A from unlinking or replacing it.
        let _ = chown_cstr(&tc, 0, 0);
        let _ = chmod_cstr(&tc, 0o1777);
    }
    if oci_spec.is_none() {
        let _ = std::os::unix::fs::symlink(
            "/run/aegis/host/sudo.sock",
            format!("{run_dir}/aegis/sudo.sock"),
        );
        let x11_host_src = format!("{}/X11-unix", params.host_socket_dir);
        let x11_dst = format!("{newroot}/tmp/.X11-unix");
        match fs::symlink_metadata(&x11_dst) {
            Ok(meta) if meta.file_type().is_symlink() || !meta.is_dir() => {
                return Err("container /tmp/.X11-unix must be a non-symlink directory".into());
            }
            Ok(_) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                fs::create_dir(&x11_dst)
                    .map_err(|e| format!("create container /tmp/.X11-unix failed: {e}"))?;
            }
            Err(e) => return Err(format!("inspect container /tmp/.X11-unix failed: {e}")),
        }
        bind_mount(&x11_host_src, &x11_dst, false, true)?;

        // Debian 12 Mesa 22.3.6 (`virgl_vtest_socket.c`) ignores `VTEST_SOCKET_NAME` and hardcodes
        // `/tmp/.virgl_test`. Always clear any stale non-directory entry first so switching to
        // Track 1 Turnip or Track 3 Software never leaves a stale symlink behind.
        let virgl_compat_link = format!("{newroot}/tmp/.virgl_test");
        if fs::symlink_metadata(&virgl_compat_link).is_ok_and(|meta| !meta.is_dir()) {
            let _ = fs::remove_file(&virgl_compat_link);
        }
        if plan.effective_gpu_mode == GpuMode::Track2VirglVenus {
            let _ = std::os::unix::fs::symlink("/run/aegis/host/virgl.sock", &virgl_compat_link);
        }
    }

    for (src_name, dst_name) in [
        ("libaegis_init.so", "aegis-init"),
        ("libaegis_sudo.so", "aegis-sudo"),
        ("libaegis_oci.so", "aegis-oci"),
        ("libaegis_sysvshm.so", "libaegis-sysvshm.so"),
    ] {
        if oci_spec.is_some() && (dst_name == "aegis-sudo" || dst_name == "aegis-oci") {
            continue;
        }
        if dst_name == "aegis-oci" && !params.enable_oci_ctl {
            continue;
        }
        let src_p = format!("{}/{src_name}", params.helper_bin_dir);
        let dst_p = format!("{bin_dst}/{dst_name}");
        if Path::new(&src_p).exists() && !Path::new(&dst_p).exists() {
            let _ = fs::write(&dst_p, b"");
            if bind_mount(&src_p, &dst_p, true, false).is_err() {
                let _ = fs::remove_file(&dst_p);
            }
        }
    }

    if oci_spec.is_none() {
        let newroot_path = Path::new(newroot);
        let guest_libc = detect_guest_libc(newroot_path);
        if let Some(var) = plan
            .driver_overlay
            .variant_for(guest_libc)
            .filter(|v| v.has_valid_linux_so())
        {
            let drv_dst = format!("{run_dir}/aegis/drivers");
            let _ = fs::create_dir_all(&drv_dst);
            let host_drv = var.host_dir.to_string_lossy();
            let _ = bind_mount(&host_drv, &drv_dst, true, false);
            if let Some(ref icd_json) = var.synthesized_icd_json {
                let icd_dst = format!("{run_dir}/aegis/drivers_icd.json");
                if fs::write(&icd_dst, icd_json).is_ok() {
                    if let Ok(ic) = CString::new(icd_dst.as_str()) {
                        let _ = chmod_cstr(&ic, 0o644);
                    }
                }
            }
        }
        if plan.effective_gpu_mode == GpuMode::Track1AdrenoTurnip
            && !guest_has_vulkan_loader(newroot_path)
        {
            eprintln!(
                "[aegisd] GUEST_VULKAN_LOADER_MISSING: Track 1 active but libvulkan.so.1 not found in guest rootfs"
            );
        }
    }

    // Pre-create missing standard FHS top-level directories on writable Desktop rootfs BEFORE
    // `pivot_root` / `apply_container_landlock()` so package managers (`apt`/`pacman`) installing
    // into `/opt`, `/srv`, or `/mnt` under Landlock inherit full `rw_rights` without clobbering
    // any existing directory or symlink.
    if oci_spec.is_none() {
        for fhs_dir in ["opt", "srv", "mnt"] {
            let p = format!("{newroot}/{fhs_dir}");
            if fs::symlink_metadata(&p).is_err() {
                let _ = fs::create_dir(&p);
            }
        }
    }

    let _ = fs::create_dir_all(format!("{newroot}/etc"));
    let _ = fs::remove_file(format!("{newroot}/etc/resolv.conf"));
    let _ = fs::write(format!("{newroot}/etc/resolv.conf"), "nameserver 127.0.53.1\n");

    // 8. pivot_root + detach old host root completely!
    let put_old = "/mnt/newroot/.put_old";
    fs::create_dir_all(put_old).map_err(|e| format!("mkdir .put_old: {e}"))?;
    pivot_root(c"/mnt/newroot", c"/mnt/newroot/.put_old")
        .map_err(|e| format!("pivot_root failed: {e}"))?;
    chdir(c"/").map_err(|_| "chdir(/) after pivot_root failed".to_string())?;
    umount2(c"/.put_old", libc::MNT_DETACH)
        .map_err(|e| format!("umount2(/.put_old) failed: {e}"))?;
    let _ = fs::remove_dir("/.put_old");

    let lim = libc::rlimit {
        rlim_cur: RLIMIT_NPROC_DEFAULT,
        rlim_max: RLIMIT_NPROC_DEFAULT,
    };
    // SAFETY: `lim` is a valid stack `libc::rlimit` struct for `RLIMIT_NPROC`.
    unsafe {
        let _ = libc::setrlimit(libc::RLIMIT_NPROC, &lim);
    }

    let guest_tz = resolve_guest_tz_in_root(
        Path::new("/"),
        params.timezone.as_deref(),
        params.tz_posix.as_deref(),
    );
    let guest_locale = if oci_spec.is_none() {
        resolve_guest_locale_in_root(Path::new("/"), plan.requested_locale)
    } else {
        ResolvedGuestLocale::default()
    };

    if oci_spec.is_none() {
        let oci_link = Path::new("/usr/local/bin/aegis-oci");
        if params.enable_oci_ctl {
            if let Some(parent) = oci_link.parent() {
                let _ = fs::create_dir_all(parent);
            }
            let _ = fs::remove_file(oci_link);
            let _ = std::os::unix::fs::symlink("/run/aegis/bin/aegis-oci", oci_link);
        } else {
            let _ = fs::remove_file(oci_link);
        }

        // Zero-SUID `/usr/local/bin/su -> /run/aegis/bin/aegis-sudo` symlink strictly AFTER pivot_root.
        // Never follow symlinks on `/usr/local/bin` and never overwrite a non-symlink binary!
        let local_bin = Path::new("/usr/local/bin");
        let local_bin_dir = match fs::symlink_metadata(local_bin) {
            Ok(m) => !m.file_type().is_symlink() && m.is_dir(),
            Err(_) => {
                let parent_ok = fs::symlink_metadata("/usr/local")
                    .map(|m| !m.file_type().is_symlink() && m.is_dir())
                    .unwrap_or(true);
                parent_ok
                    && fs::create_dir_all(local_bin).is_ok()
                    && fs::symlink_metadata(local_bin)
                        .map(|m| !m.file_type().is_symlink() && m.is_dir())
                        .unwrap_or(false)
            }
        };
        if local_bin_dir {
            let su_link = Path::new("/usr/local/bin/su");
            match fs::symlink_metadata(su_link) {
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                    let _ = std::os::unix::fs::symlink("/run/aegis/bin/aegis-sudo", su_link);
                }
                Ok(m)
                    if m.file_type().is_symlink()
                        && fs::read_link(su_link)
                            .map(|t| t == Path::new("/run/aegis/bin/aegis-sudo"))
                            .unwrap_or(false) =>
                {
                    let _ = fs::remove_file(su_link);
                    let _ = std::os::unix::fs::symlink("/run/aegis/bin/aegis-sudo", su_link);
                }
                _ => {}
            }
        }
    }

    // Resolve & validate OCI Config.User BEFORE signalling "OK" to parent
    let oci_resolved_user = if let Some(oci) = oci_spec {
        let uid_base = oci.oci_uid_base;
        let uid_max = uid_base.saturating_add(OCI_UID_BLOCK_SIZE - 1);
        let (u, g) = resolve_oci_user_in_root(&oci.user, uid_base, uid_max)?;
        if !is_allowed_oci_uid(u, uid_base, uid_max) || !is_allowed_oci_gid(g, uid_base, uid_max) {
            return Err(format!(
                "fail-closed: resolved OCI user {u}:{g} outside safe block {uid_base}..={uid_max}"
            ));
        }
        Some((u, g, uid_base, uid_max))
    } else {
        None
    };

    let ready_msg = if let Some((u, g, _, _)) = oci_resolved_user {
        format!("OK:{u}:{g}")
    } else {
        "OK".to_string()
    };
    {
        // SAFETY: Parent handed exclusive ownership of `ready_fd` to this leader child; closing it
        // immediately after signalling readiness happens strictly before Step 9's `close_fds_from`.
        let ready = unsafe { OwnedFd::from_raw_fd(fds.ready_fd) };
        let _ = write_all_fd(ready.as_fd(), ready_msg.as_bytes());
    }

    // 9-OCI: Hardened Native OCI Runner (`LaneBOciService` or mapped non-root Lane A)
    if let (Some(oci), Some((target_uid, target_gid, uid_base, uid_max))) =
        (oci_spec, oci_resolved_user)
    {
        let oci_ctx = OciLeaderContext {
            oci,
            target_uid,
            target_gid,
            uid_base,
            uid_max,
            guest_tz: guest_tz.as_deref(),
        };
        return exec_oci_leader(&plan, fds, oci_ctx);
    }

    // Wait for parent `aegisd` to finish installing TPROXY + DNS + published ports in our NetNS
    // before launching desktop `aegis-init` or L3 `aegis-anchor`.
    let (_desktop_egress_port, desktop_transparent_active) = wait_net_sync_pipe(fds.net_sync_rd)?;

    // 9A. L3 (Landlock ABI >= 6): become shared-domain aegis-anchor!
    if let Some(ctrl_fd) = fds.l3_anchor_ctrl {
        set_non_dumpable();
        if ctrl_fd != 3 {
            let _ = dup2_raw(ctrl_fd, 3);
        }
        close_fds_from(4);
        set_no_new_privs()?;
        apply_container_landlock(probe.landlock_abi, true, true)?;
        drop_to_l3_anchor()?;

        // SAFETY: Strictly single-threaded L3 anchor forks `aegis-init` (closing FD 3 and execing
        // or exiting via `_exit(1)`), then enters the single-threaded `SIGCHLD` self-pipe
        // `run_l3_anchor_loop` on FD 3 (which reaps `init_pid` and all spawned children via `WNOHANG`).
        let init_pid = unsafe { libc::fork() };
        if init_pid == 0 {
            // SAFETY: FD 3 is the parent anchor's control socket; close it before execing Lane A init.
            unsafe {
                libc::close(3);
            }
            let _ = exec_lane_a_init(
                plan.lane_a_uid,
                guest_tz.as_deref(),
                guest_locale,
                desktop_transparent_active,
                plan.system_http_proxy,
                0,
            );
            // SAFETY: Child exits immediately if `exec_lane_a_init` returns an error.
            unsafe {
                libc::_exit(1);
            }
        }
        run_l3_anchor_loop(3, plan.lane_a_uid);
        return Ok(());
    }

    // 9B. L1/L2 (GKI 5.15-6.6): drop directly into unprivileged Lane A aegis-init
    close_fds_from(3);
    exec_lane_a_init(
        plan.lane_a_uid,
        guest_tz.as_deref(),
        guest_locale,
        desktop_transparent_active,
        plan.system_http_proxy,
        probe.landlock_abi,
    )
}

fn exec_oci_leader(
    plan: &LeaderBootstrapPlan<'_>,
    fds: LeaderPipeFds,
    ctx: OciLeaderContext<'_>,
) -> Result<(), String> {
    let probe = plan.probe;
    let oci = ctx.oci;
    let (egress_port, transparent_net_active) = wait_net_sync_pipe(fds.net_sync_rd)?;

    if ctx.target_uid == 0 && !plan.use_pid_ns && probe.security_tier == SecurityTier::L1Stock515 {
        mask_host_uid0_proc_dirs(plan.oci_host_root_pids);
    }

    // SAFETY: Single-threaded OCI leader relocates `oci_notif_send_fd` onto FD 3 (when root),
    // wires stdio 0/1/2 to `/dev/null`, and closes all remaining descriptors via `close_fds_from`
    // with no live `OwnedFd` in scope.
    let keep_notif = unsafe {
        let kn = if ctx.target_uid == 0 {
            if let Some(nfd) = fds.oci_notif_send_fd {
                if nfd != 3 {
                    let duped = libc::fcntl(nfd, libc::F_DUPFD_CLOEXEC, 10);
                    libc::close(nfd);
                    if duped >= 0 {
                        let _ = dup2_raw(duped, 3);
                        libc::close(duped);
                        3
                    } else {
                        -1
                    }
                } else {
                    3
                }
            } else {
                -1
            }
        } else {
            if let Some(nfd) = fds.oci_notif_send_fd {
                libc::close(nfd);
            }
            -1
        };

        let dn = libc::open(c"/dev/null".as_ptr(), libc::O_RDWR);
        if dn >= 0 {
            let _ = dup2_raw(dn, 0);
            let _ = dup2_raw(dn, 1);
            let _ = dup2_raw(dn, 2);
            if dn > 2 {
                libc::close(dn);
            }
        }
        kn
    };
    if keep_notif >= 0 {
        close_fds_from(4);
    } else {
        close_fds_from(3);
    }

    let effective_proxy = if plan.isolated_net && transparent_net_active {
        plan.system_http_proxy.map(str::to_string)
    } else if plan.isolated_net && egress_port > 0 {
        plan.host_proxy_url
            .and_then(|u| rewrite_proxy_url_for_netns(u, egress_port))
    } else {
        plan.host_proxy_url.map(str::to_string)
    };

    let mut env_list: Vec<String> = Vec::new();
    let mut has_path = false;
    let mut has_ld_preload = false;
    let mut has_tz = false;
    for kv in &oci.env {
        if let Some((k, _)) = kv.split_once('=') {
            if k == "AEGIS_NET_MODE" {
                continue;
            }
            if effective_proxy.is_some()
                && matches!(
                    k.to_ascii_uppercase().as_str(),
                    "HTTP_PROXY" | "HTTPS_PROXY" | "ALL_PROXY" | "NO_PROXY"
                )
            {
                continue;
            }
            if k == "PATH" {
                has_path = true;
            }
            if k == "LD_PRELOAD" {
                has_ld_preload = true;
            }
            if k == "TZ" {
                has_tz = true;
            }
            env_list.push(kv.clone());
        }
    }
    if !has_path {
        env_list.push("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".into());
    }
    if !has_tz {
        if let Some(tz) = ctx.guest_tz {
            env_list.push(format!("TZ={tz}"));
        }
    }
    env_list.push(format!("AEGIS_PAGE_SIZE={}", probe.page_size));
    env_list.push("AEGIS_OCI=1".into());
    env_list.push(format!(
        "AEGIS_NET_MODE={}",
        if transparent_net_active {
            "transparent"
        } else {
            "host_shared"
        }
    ));
    if !probe.has_sysvipc
        && !has_ld_preload
        && Path::new("/run/aegis/bin/libaegis-sysvshm.so").exists()
    {
        env_list.push("LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so".into());
    }
    if let Some(ref purl) = effective_proxy {
        append_proxy_env(&mut env_list, purl);
    }

    let mut init_argv: Vec<String> = vec![
        "/run/aegis/bin/aegis-init".into(),
        "--oci-log".into(),
        "/run/aegis/host/oci.log".into(),
    ];
    if !oci.working_dir.trim().is_empty() {
        init_argv.push("--workdir".into());
        init_argv.push(oci.working_dir.trim().to_string());
    }
    init_argv.push("--".into());
    init_argv.extend(plan.oci_cmd_argv.iter().cloned());

    let c_args: Vec<CString> = init_argv
        .iter()
        .map(|s| to_cstr(s, "oci init argv"))
        .collect::<Result<Vec<_>, _>>()?;
    let c_envs: Vec<CString> = env_list
        .iter()
        .map(|s| to_cstr(s, "oci init env"))
        .collect::<Result<Vec<_>, _>>()?;

    let oci_scope_signal = !plan.use_pid_ns && probe.landlock_abi >= 6;
    if ctx.target_uid == 0 {
        drop_to_lane_b_oci()?;
        if probe.landlock_abi >= 1 {
            apply_container_landlock(
                probe.landlock_abi,
                oci_scope_signal,
                probe.landlock_abi >= 6,
            )?;
        }
        let use_unotify = keep_notif >= 0;
        let profile = SeccompProfile::LaneBOciService {
            uid_base: ctx.uid_base,
            uid_max: ctx.uid_max,
            use_user_notif: use_unotify,
        };
        if let Some(listener_fd) = install_seccomp(profile)? {
            let _ = send_single_fd(keep_notif, listener_fd);
            // SAFETY: `listener_fd` was returned by `install_seccomp` and `keep_notif` (FD 3) is
            // the dedicated `SCM_RIGHTS` socket; both are closed immediately before `execve`.
            unsafe {
                libc::close(listener_fd);
                libc::close(keep_notif);
            }
        } else if keep_notif >= 0 {
            // SAFETY: `keep_notif` (FD 3) is closed immediately before `execve`.
            unsafe {
                libc::close(keep_notif);
            }
        }
    } else {
        if !is_allowed_oci_uid(ctx.target_uid, ctx.uid_base, ctx.uid_max)
            || !is_allowed_oci_gid(ctx.target_gid, ctx.uid_base, ctx.uid_max)
        {
            return Err(format!(
                "fail-closed: target OCI user {}:{} outside {}..={}",
                ctx.target_uid, ctx.target_gid, ctx.uid_base, ctx.uid_max
            ));
        }
        let gids = if ctx.target_gid == AID_INET_GID {
            vec![AID_INET_GID]
        } else {
            vec![ctx.target_gid, AID_INET_GID]
        };
        drop_to_lane_a(ctx.target_uid, &gids)?;
        if probe.landlock_abi >= 1 {
            apply_container_landlock(
                probe.landlock_abi,
                oci_scope_signal,
                probe.landlock_abi >= 6,
            )?;
        }
        install_seccomp(SeccompProfile::LaneA)?;
    }

    let mut ptr_args: Vec<*const libc::c_char> = c_args.iter().map(|s| s.as_ptr()).collect();
    ptr_args.push(std::ptr::null());
    let mut ptr_envs: Vec<*const libc::c_char> = c_envs.iter().map(|s| s.as_ptr()).collect();
    ptr_envs.push(std::ptr::null());
    // SAFETY: `c_args` and `c_envs` own valid NUL-terminated CStrings alive for the `execve` call.
    unsafe {
        libc::execve(c_args[0].as_ptr(), ptr_args.as_ptr(), ptr_envs.as_ptr());
    }
    Err(format!(
        "exec OCI aegis-init failed: {}",
        std::io::Error::last_os_error()
    ))
}

pub(super) fn exec_lane_a_init(
    lane_a_uid: u32,
    guest_tz: Option<&str>,
    guest_locale: ResolvedGuestLocale,
    transparent_net_active: bool,
    system_http_proxy: Option<&str>,
    landlock_abi: i32,
) -> Result<(), String> {
    drop_to_lane_a(lane_a_uid, &[lane_a_uid, 3003])?;
    if landlock_abi >= 1 {
        apply_container_landlock(landlock_abi, false, landlock_abi >= 6)?;
    }
    install_seccomp(SeccompProfile::LaneA)?;

    let set_env = |k: &str, v: &str| {
        if let (Ok(ck), Ok(cv)) = (CString::new(k), CString::new(v)) {
            // SAFETY: Executed in a single-threaded post-fork child immediately prior to `execv`;
            // `ck` and `cv` are valid NUL-terminated CStrings.
            unsafe {
                let _ = libc::setenv(ck.as_ptr(), cv.as_ptr(), 1);
            }
        }
    };
    let unset_env = |k: &str| {
        if let Ok(ck) = CString::new(k) {
            // SAFETY: Executed in a single-threaded post-fork child immediately prior to `execv`;
            // `ck` is a valid NUL-terminated CString.
            unsafe {
                let _ = libc::unsetenv(ck.as_ptr());
            }
        }
    };
    if let Some(tz) = guest_tz {
        set_env("TZ", tz);
    }
    set_env("LANG", guest_locale.lang);
    match guest_locale.language {
        Some(lang_chain) => set_env("LANGUAGE", lang_chain),
        None => unset_env("LANGUAGE"),
    }
    match guest_locale.musl_locpath {
        Some(mloc) => set_env("MUSL_LOCPATH", mloc),
        None => unset_env("MUSL_LOCPATH"),
    }
    set_env(
        "AEGIS_NET_MODE",
        if transparent_net_active {
            "transparent"
        } else {
            "host_shared"
        },
    );
    if transparent_net_active {
        if let Some(sys_proxy) = system_http_proxy {
            for k in [
                "HTTP_PROXY",
                "HTTPS_PROXY",
                "ALL_PROXY",
                "http_proxy",
                "https_proxy",
                "all_proxy",
            ] {
                set_env(k, sys_proxy);
            }
            set_env(
                "NO_PROXY",
                "localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1",
            );
            set_env(
                "no_proxy",
                "localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1",
            );
        }
    }

    const INIT_BIN: &str = "/run/aegis/bin/aegis-init";
    if !Path::new(INIT_BIN).exists() {
        return Err(format!(
            "fail-closed: required {INIT_BIN} missing from container"
        ));
    }
    let prog = c"/run/aegis/bin/aegis-init";
    let argv = [prog.as_ptr(), std::ptr::null()];
    // SAFETY: `prog` and `argv` hold valid static NUL-terminated pointers for `execv`.
    unsafe {
        libc::execv(prog.as_ptr(), argv.as_ptr());
    }
    Err(format!(
        "exec {INIT_BIN} failed: {}",
        std::io::Error::last_os_error()
    ))
}
