//! Container leader bootstrap: private Mount/UTS/Net NS creation, ext4 / single-layer OverlayFS
//! mounting, Named Volume mounting, `pivot_root` + old root detach, and launching either
//! OCI `aegis-init`, L3 shared-domain `aegis-anchor`, or L1/L2 Lane A `aegis-init`.

use aegis_proto::locale::{resolve_guest_locale_in_root, ResolvedGuestLocale};
use aegis_proto::{
    is_allowed_oci_gid, is_allowed_oci_uid, GpuMode, OciNetworkMode, OciRunSpec, ProbeReport,
    SecurityTier, StartInstanceParams, AID_INET_GID, OCI_UID_BLOCK_SIZE,
};
use std::ffi::CString;
use std::fs;
use std::os::unix::io::RawFd;
use std::path::Path;
use std::thread;

use crate::caps::{
    close_fds_from, drop_to_l3_anchor, drop_to_lane_a, drop_to_lane_b_oci, set_no_new_privs,
    set_non_dumpable,
};
use crate::landlock::apply_container_landlock;
use crate::oci::{resolve_oci_user_in_root, validate_volume_target_path};
use crate::oci_net::{bring_up_loopback, rewrite_proxy_url_for_netns};
use crate::seccomp::{install_seccomp, SeccompProfile};
use crate::storage::{
    attach_loop_autoclear, mount_ext4_loop, mount_ext4_loop_ro, resolve_confined_dest,
};
use crate::trust::{resolve_guest_tz_in_root, synthesize_driver_icd_json};
use crate::unix_util::send_single_fd;

use super::exec_child::run_l3_anchor_loop;
use super::mounts::{
    bind_mount, mask_host_uid0_proc_dirs, mount_hardened_proc, mount_hardened_sys, mount_tmpfs,
    setup_minimal_dev,
};
use super::RLIMIT_NPROC_DEFAULT;

/// Set up isolated Mount NS (+ optional `CLONE_NEWNET` for OCI), synthetic `/dev`, RO `/sys`,
/// `hidepid=2,gid=65533` `/proc`, Named Volumes, `pivot_root`, and launch either L3 shared-domain
/// `aegis-anchor`, OCI `LaneBOciService`/mapped-user `aegis-init`, or Lane A desktop `aegis-init`.
#[allow(clippy::too_many_arguments)]
pub(super) fn run_container_leader_child(
    probe: &ProbeReport,
    params: &StartInstanceParams,
    requested_locale: Option<&str>,
    effective_gpu_mode: GpuMode,
    lane_a_uid: u32,
    use_pid_ns: bool,
    ready_fd: RawFd,
    l3_anchor_ctrl: Option<RawFd>,
    ov_fd_send: Option<RawFd>,
    oci_vol_specs: &[(String, String, bool)],
    oci_cmd_argv: &[String],
    oci_host_root_pids: &[i32],
    host_proxy_url: Option<&str>,
    pod_net_fd: Option<RawFd>,
    oci_net_sync_rd: Option<RawFd>,
    oci_notif_send_fd: Option<RawFd>,
) -> Result<(), String> {
    let oci_spec = params.oci.as_ref();
    let oci_isolated_net = oci_spec
        .map(|o| o.network_mode == OciNetworkMode::IsolatedNetNs)
        .unwrap_or(false);

    // 1. New session & isolated Mount NS (+ UTS NS + Pod setns(CLONE_NEWNET) OR fresh unshare(CLONE_NEWNET)!)
    unsafe {
        let _ = libc::setsid();
    }
    let mut ns_flags = libc::CLONE_NEWNS;
    if probe.has_uts_ns {
        ns_flags |= libc::CLONE_NEWUTS;
    }
    if oci_isolated_net && pod_net_fd.is_none() {
        ns_flags |= libc::CLONE_NEWNET;
    }
    if unsafe { libc::unshare(ns_flags) } != 0 {
        return Err(format!("unshare failed: {}", std::io::Error::last_os_error()));
    }
    if let Some(pfd) = pod_net_fd {
        let rc = unsafe { libc::setns(pfd, libc::CLONE_NEWNET) };
        let err = std::io::Error::last_os_error();
        unsafe {
            libc::close(pfd);
        }
        if rc != 0 {
            return Err(format!("setns(pod_net_fd, CLONE_NEWNET) failed: {err}"));
        }
    } else if oci_isolated_net {
        bring_up_loopback()?;
    }
    if probe.has_uts_ns {
        let host = if oci_spec.is_some() {
            format!("oci-{}", params.id)
        } else {
            format!("aegis-{}", params.id)
        };
        unsafe {
            let _ = libc::sethostname(host.as_ptr() as *const libc::c_char, host.len());
        }
    }

    // Disconnect mount propagation completely from Android host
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
        return Err("MS_PRIVATE failed".into());
    }

    // 2. Stage rootfs in private RAM tmpfs (/mnt inside our private NS only -> zero host EBUSY!)
    let tmpfs_c = CString::new("tmpfs").unwrap();
    let stage_c = CString::new("/mnt").unwrap();
    if unsafe {
        libc::mount(
            tmpfs_c.as_ptr(),
            stage_c.as_ptr(),
            tmpfs_c.as_ptr(),
            0,
            std::ptr::null(),
        )
    } != 0
    {
        return Err(format!(
            "mount RAM stage tmpfs failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    let newroot = "/mnt/newroot";
    fs::create_dir_all(newroot).map_err(|e| format!("mkdir newroot: {e}"))?;

    // 3. Attach sparse ext4 -b 4096 image (or single-layer OverlayFS: base.img RO + delta.img RW!)
    if let Some(ref delta_path) = params
        .overlay_delta_path
        .as_deref()
        .filter(|p| !p.is_empty() && Path::new(p).exists())
    {
        let lower_dir = "/mnt/ov_lower";
        let upper_mnt = "/mnt/ov_upper";
        fs::create_dir_all(lower_dir).map_err(|e| format!("mkdir ov_lower: {e}"))?;
        fs::create_dir_all(upper_mnt).map_err(|e| format!("mkdir ov_upper: {e}"))?;

        let (base_lfd, base_dev) = attach_loop_autoclear(&params.image_path)?;
        mount_ext4_loop_ro(&base_dev, lower_dir)?;
        unsafe {
            libc::close(base_lfd);
        }

        let (delta_lfd, delta_dev) = attach_loop_autoclear(delta_path)?;
        mount_ext4_loop(&delta_dev, upper_mnt)?;
        unsafe {
            libc::close(delta_lfd);
        }

        let upper_dir = format!("{upper_mnt}/upper");
        let work_dir = format!("{upper_mnt}/work");
        fs::create_dir_all(&upper_dir).map_err(|e| format!("mkdir ov upper: {e}"))?;
        fs::create_dir_all(&work_dir).map_err(|e| format!("mkdir ov work: {e}"))?;

        let ov_src = CString::new("overlay").unwrap();
        let ov_dst = CString::new(newroot).unwrap();
        let ov_opts_on = CString::new(format!(
            "lowerdir={lower_dir},upperdir={upper_dir},workdir={work_dir},override_creds=on"
        ))
        .unwrap();
        let mut ov_rc = unsafe {
            libc::mount(
                ov_src.as_ptr(),
                ov_dst.as_ptr(),
                ov_src.as_ptr(),
                0,
                ov_opts_on.as_ptr() as *const libc::c_void,
            )
        };
        if ov_rc != 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINVAL) {
            let ov_opts_plain = CString::new(format!(
                "lowerdir={lower_dir},upperdir={upper_dir},workdir={work_dir}"
            ))
            .unwrap();
            ov_rc = unsafe {
                libc::mount(
                    ov_src.as_ptr(),
                    ov_dst.as_ptr(),
                    ov_src.as_ptr(),
                    0,
                    ov_opts_plain.as_ptr() as *const libc::c_void,
                )
            };
        }
        if ov_rc != 0 {
            return Err(format!(
                "mount single-layer overlayfs failed: {}",
                std::io::Error::last_os_error()
            ));
        }

        if let Some(sfd) = ov_fd_send {
            let up_c = CString::new(upper_mnt).unwrap();
            let dir_fd = unsafe {
                libc::open(
                    up_c.as_ptr(),
                    libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
                )
            };
            if dir_fd >= 0 {
                let _ = send_single_fd(sfd, dir_fd);
                unsafe {
                    libc::close(dir_fd);
                }
            }
            unsafe {
                libc::close(sfd);
            }
        }
    } else {
        let (loop_fd, dev_path) = attach_loop_autoclear(&params.image_path)?;
        mount_ext4_loop(&dev_path, newroot)?;
        unsafe {
            libc::close(loop_fd);
        }
    }

    // 3b. Mount single-writer Named Volumes inside container's private Mount NS BEFORE pivot_root
    for (vol_img, target_rel, read_only) in oci_vol_specs {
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
        let (vfd, vdev) = attach_loop_autoclear(vol_img)?;
        if *read_only {
            mount_ext4_loop_ro(&vdev, &dst_path.to_string_lossy())?;
        } else {
            mount_ext4_loop(&vdev, &dst_path.to_string_lossy())?;
        }
        unsafe {
            libc::close(vfd);
        }
    }

    // 4. Populate synthetic minimal /dev (NO /dev/block/*, /dev/mem, /dev/binder!)
    setup_minimal_dev(newroot, effective_gpu_mode == GpuMode::Track1AdrenoTurnip)?;

    // 5. Mount independent per-superblock /proc with hidepid=2,gid=65533,nosuid,nodev,noexec
    let proc_dir = format!("{newroot}/proc");
    let _ = fs::create_dir_all(&proc_dir);
    let oci_l1_ro_proc = oci_spec.is_some()
        && !use_pid_ns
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
        let user_run = format!("{run_dir}/user/{lane_a_uid}");
        if fs::create_dir_all(&user_run).is_ok() {
            if let Ok(uc) = CString::new(user_run.as_str()) {
                unsafe {
                    let _ = libc::chown(uc.as_ptr(), lane_a_uid, lane_a_uid);
                    let _ = libc::chmod(uc.as_ptr(), 0o700);
                }
            }
        }
    }

    let ready_file = format!("{run_dir}/aegis/init.ready");
    if fs::write(&ready_file, b"").is_ok() {
        if let Ok(rc) = CString::new(ready_file.as_str()) {
            unsafe {
                let _ = libc::chown(rc.as_ptr(), lane_a_uid, lane_a_uid);
                let _ = libc::chmod(rc.as_ptr(), 0o644);
            }
        }
    }

    bind_mount(&params.host_socket_dir, &host_dst, false, true)?;
    let tmp_dir = format!("{newroot}/tmp");
    let _ = fs::create_dir_all(&tmp_dir);
    if let Ok(tc) = CString::new(tmp_dir.as_str()) {
        unsafe {
            let _ = libc::chmod(tc.as_ptr(), 0o1777);
        }
    }
    if oci_spec.is_none() {
        let _ = std::os::unix::fs::symlink(
            "/run/aegis/host/sudo.sock",
            format!("{run_dir}/aegis/sudo.sock"),
        );
        let x11_host_src = format!("{}/X11-unix", params.host_socket_dir);
        let x11_dst = format!("{newroot}/tmp/.X11-unix");
        let _ = fs::create_dir_all(&x11_dst);
        bind_mount(&x11_host_src, &x11_dst, false, true)?;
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

    if let Some(ref drv_dir) = params
        .driver_overlay_dir
        .as_deref()
        .filter(|d| !d.is_empty() && Path::new(d).is_dir())
    {
        let drv_dst = format!("{run_dir}/aegis/drivers");
        let _ = fs::create_dir_all(&drv_dst);
        let _ = bind_mount(drv_dir, &drv_dst, true, false);
        if let Some(icd_json) = synthesize_driver_icd_json(drv_dir) {
            let _ = fs::write(format!("{run_dir}/aegis/drivers_icd.json"), icd_json);
        }
    }

    let _ = fs::create_dir_all(format!("{newroot}/etc"));
    let _ = fs::remove_file(format!("{newroot}/etc/resolv.conf"));
    let _ = fs::write(format!("{newroot}/etc/resolv.conf"), "nameserver 127.0.53.1\n");

    // 8. pivot_root + detach old host root completely!
    let put_old = format!("{newroot}/.put_old");
    fs::create_dir_all(&put_old).map_err(|e| format!("mkdir .put_old: {e}"))?;
    let nr_c = CString::new(newroot).unwrap();
    let po_c = CString::new(put_old.as_str()).unwrap();
    if unsafe { libc::syscall(libc::SYS_pivot_root, nr_c.as_ptr(), po_c.as_ptr()) } != 0 {
        return Err(format!("pivot_root failed: {}", std::io::Error::last_os_error()));
    }
    if unsafe { libc::chdir(slash_c.as_ptr()) } != 0 {
        return Err("chdir(/) after pivot_root failed".into());
    }
    let old_in_new_c = CString::new("/.put_old").unwrap();
    if unsafe { libc::umount2(old_in_new_c.as_ptr(), libc::MNT_DETACH) } != 0 {
        return Err(format!(
            "umount2(/.put_old) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let _ = fs::remove_dir("/.put_old");

    let lim = libc::rlimit {
        rlim_cur: RLIMIT_NPROC_DEFAULT,
        rlim_max: RLIMIT_NPROC_DEFAULT,
    };
    unsafe {
        let _ = libc::setrlimit(libc::RLIMIT_NPROC, &lim);
    }

    let guest_tz = resolve_guest_tz_in_root(
        Path::new("/"),
        params.timezone.as_deref(),
        params.tz_posix.as_deref(),
    );
    let guest_locale = if oci_spec.is_none() {
        resolve_guest_locale_in_root(Path::new("/"), requested_locale)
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
                Ok(m) if m.file_type().is_symlink() => {
                    if fs::read_link(su_link)
                        .map(|t| t == Path::new("/run/aegis/bin/aegis-sudo"))
                        .unwrap_or(false)
                    {
                        let _ = fs::remove_file(su_link);
                        let _ = std::os::unix::fs::symlink("/run/aegis/bin/aegis-sudo", su_link);
                    }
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
    unsafe {
        let _ = libc::write(
            ready_fd,
            ready_msg.as_ptr() as *const libc::c_void,
            ready_msg.len(),
        );
        libc::close(ready_fd);
    }

    // 9-OCI: Hardened Native OCI Runner (`LaneBOciService` or mapped non-root Lane A)
    if let (Some(oci), Some((target_uid, target_gid, uid_base, uid_max))) =
        (oci_spec, oci_resolved_user)
    {
        return exec_oci_leader(
            probe,
            oci,
            oci_isolated_net,
            use_pid_ns,
            target_uid,
            target_gid,
            uid_base,
            uid_max,
            oci_cmd_argv,
            oci_host_root_pids,
            host_proxy_url,
            guest_tz.as_deref(),
            oci_net_sync_rd,
            oci_notif_send_fd,
        );
    }

    // 9A. L3 (Landlock ABI >= 6): become shared-domain aegis-anchor!
    if let Some(ctrl_fd) = l3_anchor_ctrl {
        set_non_dumpable();
        if ctrl_fd != 3 {
            unsafe {
                let _ = libc::dup2(ctrl_fd, 3);
            }
        }
        close_fds_from(4);
        set_no_new_privs()?;
        apply_container_landlock(probe.landlock_abi, true, true)?;
        drop_to_l3_anchor()?;

        let init_pid = unsafe { libc::fork() };
        if init_pid == 0 {
            unsafe {
                libc::close(3);
            }
            let _ = exec_lane_a_init(lane_a_uid, guest_tz.as_deref(), guest_locale);
            unsafe {
                libc::_exit(1);
            }
        }
        if init_pid > 0 {
            let _ = thread::spawn(move || {
                let mut st: libc::c_int = 0;
                let _ = unsafe { libc::waitpid(init_pid, &mut st, 0) };
            });
        }
        run_l3_anchor_loop(3, lane_a_uid);
        return Ok(());
    }

    // 9B. L1/L2 (GKI 5.15-6.6): drop directly into unprivileged Lane A aegis-init
    close_fds_from(3);
    exec_lane_a_init(lane_a_uid, guest_tz.as_deref(), guest_locale)
}

#[allow(clippy::too_many_arguments)]
fn exec_oci_leader(
    probe: &ProbeReport,
    oci: &OciRunSpec,
    oci_isolated_net: bool,
    use_pid_ns: bool,
    target_uid: u32,
    target_gid: u32,
    uid_base: u32,
    uid_max: u32,
    oci_cmd_argv: &[String],
    oci_host_root_pids: &[i32],
    host_proxy_url: Option<&str>,
    guest_tz: Option<&str>,
    oci_net_sync_rd: Option<RawFd>,
    oci_notif_send_fd: Option<RawFd>,
) -> Result<(), String> {
    let mut egress_port: u16 = 0;
    let mut tun_active = false;
    if let Some(sync_rd) = oci_net_sync_rd {
        let mut pb = [0u8; 3];
        let mut off = 0usize;
        while off < 3 {
            let n = unsafe {
                libc::read(
                    sync_rd,
                    pb[off..].as_mut_ptr() as *mut libc::c_void,
                    3 - off,
                )
            };
            if n <= 0 {
                unsafe {
                    libc::close(sync_rd);
                }
                return Err("parent aborted OCI netns bridge setup".into());
            }
            off += n as usize;
        }
        unsafe {
            libc::close(sync_rd);
        }
        egress_port = u16::from_ne_bytes([pb[0], pb[1]]);
        tun_active = pb[2] != 0;
    }

    if target_uid == 0 && !use_pid_ns && probe.security_tier == SecurityTier::L1Stock515 {
        mask_host_uid0_proc_dirs(oci_host_root_pids);
    }

    let keep_notif = if target_uid == 0 {
        if let Some(nfd) = oci_notif_send_fd {
            if nfd != 3 {
                let duped = unsafe { libc::fcntl(nfd, libc::F_DUPFD_CLOEXEC, 10) };
                unsafe {
                    libc::close(nfd);
                }
                if duped >= 0 {
                    unsafe {
                        let _ = libc::dup2(duped, 3);
                        libc::close(duped);
                    }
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
        if let Some(nfd) = oci_notif_send_fd {
            unsafe {
                libc::close(nfd);
            }
        }
        -1
    };

    let devnull_c = CString::new("/dev/null").unwrap();
    let dn = unsafe { libc::open(devnull_c.as_ptr(), libc::O_RDWR) };
    if dn >= 0 {
        unsafe {
            let _ = libc::dup2(dn, 0);
            let _ = libc::dup2(dn, 1);
            let _ = libc::dup2(dn, 2);
            if dn > 2 {
                libc::close(dn);
            }
        }
    }
    if keep_notif >= 0 {
        close_fds_from(4);
    } else {
        close_fds_from(3);
    }

    let effective_proxy = if oci_isolated_net && tun_active {
        None
    } else if oci_isolated_net && egress_port > 0 {
        host_proxy_url.and_then(|u| rewrite_proxy_url_for_netns(u, egress_port))
    } else {
        host_proxy_url.map(|u| u.to_string())
    };

    let mut env_list: Vec<String> = Vec::new();
    let mut has_path = false;
    let mut has_ld_preload = false;
    let mut has_tz = false;
    for kv in &oci.env {
        if let Some((k, _)) = kv.split_once('=') {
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
        if let Some(tz) = guest_tz {
            env_list.push(format!("TZ={tz}"));
        }
    }
    env_list.push(format!("AEGIS_PAGE_SIZE={}", probe.page_size));
    env_list.push("AEGIS_OCI=1".into());
    if !probe.has_sysvipc
        && !has_ld_preload
        && Path::new("/run/aegis/bin/libaegis-sysvshm.so").exists()
    {
        env_list.push("LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so".into());
    }
    if let Some(ref purl) = effective_proxy {
        env_list.push(format!("HTTP_PROXY={purl}"));
        env_list.push(format!("HTTPS_PROXY={purl}"));
        env_list.push(format!("ALL_PROXY={purl}"));
        env_list.push(format!("http_proxy={purl}"));
        env_list.push(format!("https_proxy={purl}"));
        env_list.push(format!("all_proxy={purl}"));
        env_list.push("NO_PROXY=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1".into());
        env_list.push("no_proxy=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1".into());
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
    init_argv.extend(oci_cmd_argv.iter().cloned());

    let c_args: Vec<CString> = init_argv
        .iter()
        .map(|s| CString::new(s.as_str()).unwrap_or_else(|_| CString::new("").unwrap()))
        .collect();
    let c_envs: Vec<CString> = env_list
        .iter()
        .map(|s| CString::new(s.as_str()).unwrap_or_else(|_| CString::new("").unwrap()))
        .collect();

    let oci_scope_signal = !use_pid_ns && probe.landlock_abi >= 6;
    if target_uid == 0 {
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
            uid_base,
            uid_max,
            use_user_notif: use_unotify,
        };
        if let Some(listener_fd) = install_seccomp(profile)? {
            let _ = send_single_fd(keep_notif, listener_fd);
            unsafe {
                libc::close(listener_fd);
                libc::close(keep_notif);
            }
        } else if keep_notif >= 0 {
            unsafe {
                libc::close(keep_notif);
            }
        }
    } else {
        if !is_allowed_oci_uid(target_uid, uid_base, uid_max)
            || !is_allowed_oci_gid(target_gid, uid_base, uid_max)
        {
            return Err(format!(
                "fail-closed: target OCI user {target_uid}:{target_gid} outside {uid_base}..={uid_max}"
            ));
        }
        let gids = if target_gid == AID_INET_GID {
            vec![AID_INET_GID]
        } else {
            vec![target_gid, AID_INET_GID]
        };
        drop_to_lane_a(target_uid, &gids)?;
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
) -> Result<(), String> {
    drop_to_lane_a(lane_a_uid, &[lane_a_uid, 3003])?;
    install_seccomp(SeccompProfile::LaneA)?;

    let set_env = |k: &str, v: &str| {
        if let (Ok(ck), Ok(cv)) = (CString::new(k), CString::new(v)) {
            unsafe {
                let _ = libc::setenv(ck.as_ptr(), cv.as_ptr(), 1);
            }
        }
    };
    let unset_env = |k: &str| {
        if let Ok(ck) = CString::new(k) {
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

    const INIT_BIN: &str = "/run/aegis/bin/aegis-init";
    if !Path::new(INIT_BIN).exists() {
        return Err(format!(
            "fail-closed: required {INIT_BIN} missing from container"
        ));
    }
    let prog = CString::new(INIT_BIN).unwrap();
    let argv = [prog.as_ptr(), std::ptr::null()];
    unsafe {
        libc::execv(prog.as_ptr(), argv.as_ptr());
    }
    Err(format!(
        "exec {INIT_BIN} failed: {}",
        std::io::Error::last_os_error()
    ))
}
