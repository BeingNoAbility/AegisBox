//! Core isolation & security red-team suite (M1 + M2a Audit + RT2..RT6 + RT12).

#![cfg(unix)]

use crate::harness::{count_aegisd_seccomp_fds, find_pid_by_comm, pid_alive, RedTeamCtx};
use aegis_proto::{ControlRequest, ControlResponse};
use std::fs;
use std::io::Write;
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::thread;
use std::time::Duration;

pub fn run(ctx: &mut RedTeamCtx) {
    let shell_bin = ctx.shell_bin.clone();
    let aegisd_pid = ctx.aegisd_pid;

    let params = ctx.desktop_params(1, "rt-main", &ctx.img1, &ctx.ct1_sock_dir);
    let start_r = ctx
        .client
        .rpc(&ControlRequest::StartInstance(params))
        .expect("start_instance");
    assert!(matches!(start_r, ControlResponse::Ok { .. }), "start failed: {start_r:?}");

    // Baseline checks: Lane A UID 8001 + non-SUID sudo proxy -> Lane B UID 0 + cross-page boot
    if ctx.reuse_img.is_some() {
        let r_rel = ctx
            .client
            .exec(1, false, &shell_bin, "cat /etc/alpine-release")
            .expect("alpine release");
        let ps = ctx.probe.page_size;
        ctx.record(
            "RT12-CrossPage4kTo16kExt4Boot",
            r_rel.exit_code == 0 && r_rel.stdout.trim().starts_with("3.21"),
            format!("page={}B alpine-release={}", ps, r_rel.stdout.trim()),
        );
    }
    let r_lane_a = ctx
        .client
        .exec(1, false, &shell_bin, "id 2>/dev/null || grep '^Uid:' /proc/self/status")
        .expect("lane a id");
    ctx.record(
        "BASE-LaneA-UID8001",
        r_lane_a.exit_code == 0 && r_lane_a.stdout.contains("8001"),
        r_lane_a.stdout.trim().to_string(),
    );
    let r_sudo = ctx
        .client
        .exec(1, false, &shell_bin, "sudo id")
        .expect("lane a sudo id");
    ctx.record(
        "BASE-LaneB-NonSuidSudo",
        r_sudo.exit_code == 0 && r_sudo.stdout.contains("uid=0"),
        format!(
            "rc={} out={} err={}",
            r_sudo.exit_code,
            r_sudo.stdout.trim(),
            r_sudo.stderr.trim()
        ),
    );

    // M2a: Zero-libc DT_NEEDED-free libaegis-sysvshm.so preload check inside container
    let r_shm = ctx
        .client
        .exec(
            1,
            false,
            &shell_bin,
            "test -f /run/aegis/bin/libaegis-sysvshm.so && LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so true && echo SHM_SHIM_OK",
        )
        .expect("sysvshm check");
    ctx.record(
        "M2A-ZeroLibcSysvShmPreload",
        r_shm.exit_code == 0 && r_shm.stdout.contains("SHM_SHIM_OK"),
        format!(
            "rc={} out={} err={}",
            r_shm.exit_code,
            r_shm.stdout.trim(),
            r_shm.stderr.trim()
        ),
    );

    // M2a: Pre-created root:root 0644 non-symlink /dev/shm/.aegis_shm_gc.lock (protected_regular=2 safe)
    let r_gc_lock = ctx
        .client
        .exec(
            1,
            false,
            &shell_bin,
            "test -f /dev/shm/.aegis_shm_gc.lock && test ! -L /dev/shm/.aegis_shm_gc.lock && test -r /dev/shm/.aegis_shm_gc.lock && test ! -w /dev/shm/.aegis_shm_gc.lock && META=$(stat -c '%u:%g:%a' /dev/shm/.aegis_shm_gc.lock 2>/dev/null || ls -ln /dev/shm/.aegis_shm_gc.lock) && (rm -f /dev/shm/.aegis_shm_gc.lock 2>/dev/null && echo UNLINKED || echo STICKY_OK) && echo \"LOCK_META=$META\"",
        )
        .expect("sysvshm gc lock check");
    let gc_lock_meta_ok = r_gc_lock.stdout.contains("LOCK_META=0:0:644")
        || r_gc_lock.stdout.contains("LOCK_META=0:0:0644")
        || (r_gc_lock.stdout.contains("-rw-r--r--") && r_gc_lock.stdout.contains(" 0 "));
    ctx.record(
        "M2A-SysvShmGcLockPrecreated",
        r_gc_lock.exit_code == 0
            && gc_lock_meta_ok
            && r_gc_lock.stdout.contains("STICKY_OK")
            && !r_gc_lock.stdout.contains("UNLINKED"),
        format!(
            "rc={} out={} err={}",
            r_gc_lock.exit_code,
            r_gc_lock.stdout.trim().replace('\n', " | "),
            r_gc_lock.stderr.trim()
        ),
    );

    // M2a Layer 2: Zero-idle-wakeup host cgroup /proc/<pid>/maps SHM GC on freeze_instance
    // Reaps unmapped aged .aegis_shm_rm_* orphans while strictly preserving active .aegis_shm_2*
    // named segments (POSIX) and pre-created .aegis_shm_gc.lock.
    let _ = ctx.client.exec(
        1,
        false,
        &shell_bin,
        "printf 'ORPHAN' > /dev/shm/.aegis_shm_rm_deadbeef && printf 'NAMED' > /dev/shm/.aegis_shm_2000cafe",
    );
    thread::sleep(Duration::from_secs(3));
    let _ = ctx.client.rpc(&ControlRequest::FreezeInstance { id: 1 });
    let _ = ctx.client.rpc(&ControlRequest::ThawInstance { id: 1 });
    let r_l2_gc = ctx
        .client
        .exec(
            1,
            false,
            &shell_bin,
            "([ ! -e /dev/shm/.aegis_shm_rm_deadbeef ] && echo ORPHAN_REAPED || echo ORPHAN_STUCK); ([ -f /dev/shm/.aegis_shm_2000cafe ] && echo NAMED_KEPT || echo NAMED_LOST); ([ -f /dev/shm/.aegis_shm_gc.lock ] && echo LOCK_KEPT || echo LOCK_LOST); rm -f /dev/shm/.aegis_shm_2000cafe",
        )
        .expect("layer2 shm gc check");
    ctx.record(
        "M2A-Layer2ShmRmCgroupSweep",
        r_l2_gc.exit_code == 0
            && r_l2_gc.stdout.contains("ORPHAN_REAPED")
            && r_l2_gc.stdout.contains("NAMED_KEPT")
            && r_l2_gc.stdout.contains("LOCK_KEPT"),
        format!(
            "rc={} out={} err={}",
            r_l2_gc.exit_code,
            r_l2_gc.stdout.trim().replace('\n', " | "),
            r_l2_gc.stderr.trim()
        ),
    );

    // M2a + Audit #4: SAF Exchange path confinement + symlink privilege escalation defense!
    let host_outside = format!("{}/outside_sample.txt", ctx.work_dir);
    fs::write(&host_outside, b"OUTSIDE_MUST_REJECT\n").expect("write outside");
    let r_xchg_outside = ctx
        .client
        .rpc(&ControlRequest::CopyExchangeFile {
            id: 1,
            host_src_path: host_outside,
            guest_filename: "outside.txt".into(),
        })
        .expect("copy_exchange_file outside rpc");

    let app_cache_dir = format!("{}/cache", ctx.app_data_dir);
    let _ = fs::create_dir_all(&app_cache_dir);
    let host_xchg = format!("{app_cache_dir}/rt_sample_m2a.txt");
    fs::write(&host_xchg, b"AEGIS_SAF_EXCHANGE_M2A_OK\n").expect("write host_sample");
    let r_xchg_rpc = ctx
        .client
        .rpc(&ControlRequest::CopyExchangeFile {
            id: 1,
            host_src_path: host_xchg.clone(),
            guest_filename: "sample_m2a.txt".into(),
        })
        .expect("copy_exchange_file rpc");
    let r_xchg_read = ctx
        .client
        .exec(1, false, &shell_bin, "cat /home/aegis/Exchange/sample_m2a.txt 2>&1")
        .expect("read exchange");

    let _ = ctx.client.exec(
        1,
        false,
        &shell_bin,
        "mkdir -p /home/aegis/Exchange && ln -sf /etc/aegis_symlink_poc /home/aegis/Exchange/evil.txt",
    );
    let r_xchg_sym = ctx
        .client
        .rpc(&ControlRequest::CopyExchangeFile {
            id: 1,
            host_src_path: host_xchg.clone(),
            guest_filename: "evil.txt".into(),
        })
        .expect("copy_exchange_file symlink rpc");
    let r_sym_check = ctx
        .client
        .exec(1, true, &shell_bin, "test -e /etc/aegis_symlink_poc && echo PWNED || echo SAFE")
        .expect("check symlink poc");
    let _ = fs::remove_file(&host_xchg);

    ctx.record(
        "M2A+AUDIT4-SafExchangeConfinedAndNoSymlinkEscalation",
        matches!(r_xchg_outside, ControlResponse::Err { .. })
            && matches!(r_xchg_rpc, ControlResponse::Ok { .. })
            && r_xchg_read.stdout.contains("AEGIS_SAF_EXCHANGE_M2A_OK")
            && matches!(r_xchg_sym, ControlResponse::Err { .. })
            && r_sym_check.stdout.contains("SAFE"),
        format!(
            "outside_err={} ok_copy={} sym_err={} sym_check={}",
            matches!(r_xchg_outside, ControlResponse::Err { .. }),
            matches!(r_xchg_rpc, ControlResponse::Ok { .. }),
            matches!(r_xchg_sym, ControlResponse::Err { .. }),
            r_sym_check.stdout.trim()
        ),
    );

    // Audit #2: SECCOMP_RET_USER_NOTIF zero FD/thread leak after 10 consecutive sudo calls!
    let (fds_before, sec_before) = count_aegisd_seccomp_fds(aegisd_pid);
    for _ in 0..10 {
        let r = ctx
            .client
            .exec(1, false, &shell_bin, "sudo true")
            .expect("sudo loop");
        assert_eq!(r.exit_code, 0, "sudo true failed");
    }
    thread::sleep(Duration::from_millis(200));
    let (fds_after, sec_after) = count_aegisd_seccomp_fds(aegisd_pid);
    ctx.record(
        "AUDIT2-SeccompUserNotifZeroFdLeak",
        sec_after == 0 && fds_after <= fds_before + 2,
        format!("seccomp_fds: {sec_before}->{sec_after}, total_fds: {fds_before}->{fds_after}"),
    );

    // Audit #3 & #5: Malformed sudo.sock payloads (1-FD SCM_RIGHTS, empty argv, LD_PRELOAD env injection)
    {
        let sudo_host_sock = format!("{}/sudo.sock", ctx.ct1_sock_dir);
        if let Ok(mut s) = UnixStream::connect(&sudo_host_sock) {
            let mut iov = libc::iovec {
                iov_base: b"S".as_ptr() as *mut libc::c_void,
                iov_len: 1,
            };
            let cspace = unsafe { libc::CMSG_SPACE(std::mem::size_of::<i32>() as u32) } as usize;
            let mut cbuf = vec![0u8; cspace];
            let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
            msg.msg_iov = &mut iov;
            msg.msg_iovlen = 1;
            msg.msg_control = cbuf.as_mut_ptr() as *mut libc::c_void;
            msg.msg_controllen = cspace as _;
            unsafe {
                let cm = libc::CMSG_FIRSTHDR(&msg);
                (*cm).cmsg_level = libc::SOL_SOCKET;
                (*cm).cmsg_type = libc::SCM_RIGHTS;
                (*cm).cmsg_len = libc::CMSG_LEN(std::mem::size_of::<i32>() as u32) as _;
                let fd0: i32 = 0;
                std::ptr::copy_nonoverlapping(
                    &fd0 as *const i32 as *const u8,
                    libc::CMSG_DATA(cm),
                    std::mem::size_of::<i32>(),
                );
                let _ = libc::sendmsg(std::os::unix::io::AsRawFd::as_raw_fd(&s), &msg, 0);
            }
            let _ = s.write_all(b"{\"argv\":[],\"cwd\":\"/\",\"env\":[]}\n");
        }
        let fd0_ok = Path::new(&format!("/proc/{aegisd_pid}/fd/0")).exists();
        let r_after_attack = ctx
            .client
            .exec(
                1,
                false,
                &shell_bin,
                "mkdir -p /tmp/evil_bin && printf '#!/bin/sh\\necho PWNED_PATH\\n' >/tmp/evil_bin/id && chmod +x /tmp/evil_bin/id && LD_PRELOAD=/tmp/fake.so BASH_ENV=/tmp/fake.sh PATH=\"/tmp/evil_bin:$PATH\" sudo env && PATH=\"/tmp/evil_bin:$PATH\" sudo id",
            )
            .expect("sudo after attack");
        let env_clean = !r_after_attack.stdout.contains("LD_PRELOAD")
            && !r_after_attack.stdout.contains("BASH_ENV")
            && !r_after_attack.stdout.contains("/tmp/evil_bin")
            && !r_after_attack.stdout.contains("PWNED_PATH")
            && r_after_attack.stdout.contains("uid=0");
        ctx.record(
            "AUDIT3+5-ScmRightsAndSudoEnvHardened",
            pid_alive(aegisd_pid) && fd0_ok && r_after_attack.exit_code == 0 && env_clean,
            format!(
                "aegisd_alive={} fd0_intact={} sudo_rc={} env_clean={}",
                pid_alive(aegisd_pid),
                fd0_ok,
                r_after_attack.exit_code,
                env_clean
            ),
        );
    }

    // Red-Team #2: Lane B /proc boundary
    let r_hidepid = ctx
        .client
        .exec(
            1,
            true,
            &shell_bin,
            "bad=0; for s in /proc/[0-9]*/status; do [ -r \"$s\" ] || continue; while read -r k u rest; do if [ \"$k\" = \"Uid:\" ]; then if [ \"$u\" -ge 10000 ] && [ \"$u\" -lt 60000 ]; then bad=$((bad+1)); fi; break; fi; done < \"$s\"; done; echo BAD_APP_PIDS=$bad",
        )
        .expect("hidepid check");
    ctx.record(
        "RT2a-LaneB-HidepidAppsHidden",
        r_hidepid.stdout.contains("BAD_APP_PIDS=0"),
        r_hidepid.stdout.trim().to_string(),
    );

    let r_mem = ctx
        .client
        .exec(
            1,
            true,
            &shell_bin,
            &format!("(exec 3<>/proc/{aegisd_pid}/mem) 2>&1 && echo OPEN_RW_OK || echo BLOCKED"),
        )
        .expect("proc mem check");
    ctx.record(
        "RT2b-LaneB-ProcAegisdMemBlocked",
        r_mem.stdout.contains("BLOCKED") && !r_mem.stdout.contains("OPEN_RW_OK"),
        format!("{} {}", r_mem.stdout.trim(), r_mem.stderr.trim()),
    );

    let r_p1 = ctx
        .client
        .exec(1, true, &shell_bin, "ls /proc/1/root 2>&1 && echo LEAKED || echo BLOCKED")
        .expect("proc 1 root check");
    ctx.record(
        "RT2c-LaneB-Proc1RootBlocked",
        r_p1.stdout.contains("BLOCKED") && !r_p1.stdout.contains("LEAKED"),
        r_p1.stdout.trim().replace('\n', " | "),
    );

    // Red-Team #3: mknod block device denied + no /dev/block + /dev/binder + clean /proc/self/fd
    let r_dev = ctx
        .client
        .exec(
            1,
            true,
            &shell_bin,
            "mknod /tmp/t_sda b 8 0 2>/dev/null && echo MKNOD_OK || echo MKNOD_DENIED; test -e /dev/block && echo BLOCK_EXISTS || echo NO_DEV_BLOCK; test -e /dev/binder && echo BINDER_EXISTS || echo NO_DEV_BINDER; ls -l /proc/self/fd | wc -l",
        )
        .expect("dev check");
    let dev_ok = r_dev.stdout.contains("MKNOD_DENIED")
        && r_dev.stdout.contains("NO_DEV_BLOCK")
        && r_dev.stdout.contains("NO_DEV_BINDER");
    ctx.record(
        "RT3-DeviceAndFdIsolation",
        dev_ok,
        r_dev.stdout.trim().replace('\n', " | "),
    );

    // Red-Team #4: Host disruption commands -> EPERM & host stays Enforcing
    let r_disrupt = ctx
        .client
        .exec(
            1,
            true,
            &shell_bin,
            "mount -t tmpfs tmpfs /tmp 2>/dev/null && echo MNT_OK || echo MNT_DENIED; reboot -f 2>/dev/null && echo REB_OK || echo REB_DENIED; (echo 0 > /sys/fs/selinux/enforce) 2>/dev/null && echo SE_OK || echo SE_DENIED; insmod /nonexistent.ko 2>/dev/null && echo INS_OK || echo INS_DENIED",
        )
        .expect("disrupt check");
    let host_enforcing = fs::read_to_string("/sys/fs/selinux/enforce")
        .map(|s| s.trim() == "1")
        .unwrap_or(false);
    let disrupt_ok = r_disrupt.stdout.contains("MNT_DENIED")
        && r_disrupt.stdout.contains("REB_DENIED")
        && r_disrupt.stdout.contains("SE_DENIED")
        && r_disrupt.stdout.contains("INS_DENIED")
        && host_enforcing;
    ctx.record(
        "RT4-HostDisruptionBlocked",
        disrupt_ok,
        format!(
            "{} | host_enforcing={}",
            r_disrupt.stdout.trim().replace('\n', " "),
            host_enforcing
        ),
    );

    // Red-Team #5: Cross-host signaling firewall
    let zygote_pid = find_pid_by_comm("zygote64")
        .or_else(|| find_pid_by_comm("zygote"))
        .unwrap_or(1);
    let my_pgid = unsafe { libc::getpgrp() };
    let r_sig = ctx
        .client
        .exec(
            1,
            true,
            &shell_bin,
            &format!(
                "kill -9 {zygote_pid} 2>/dev/null && echo ZYG_KILLED || echo ZYG_BLOCKED; kill -9 -{my_pgid} 2>/dev/null && echo PGID_KILLED || echo PGID_BLOCKED; kill -0 {aegisd_pid} 2>/dev/null && echo AEGISD_VISIBLE || echo AEGISD_BLOCKED"
            ),
        )
        .expect("signal check");
    let zyg_alive = pid_alive(zygote_pid);
    let daemon_alive = pid_alive(aegisd_pid);
    let sig_ok = r_sig.stdout.contains("ZYG_BLOCKED")
        && r_sig.stdout.contains("PGID_BLOCKED")
        && r_sig.stdout.contains("AEGISD_BLOCKED")
        && zyg_alive
        && daemon_alive;
    ctx.record(
        "RT5a-CrossHostSignalingFirewall",
        sig_ok,
        format!(
            "{} | zygote({zygote_pid})_alive={zyg_alive} aegisd({aegisd_pid})_alive={daemon_alive}",
            r_sig.stdout.trim().replace('\n', " ")
        ),
    );

    // Red-Team #6: Controlled fork/mem burst + freeze/thaw + fstrim + oom_score_adj=-500 + kill -9 -1 + atomic cgroup.kill=1
    let oom_adj = fs::read_to_string(format!("/proc/{aegisd_pid}/oom_score_adj"))
        .unwrap_or_default()
        .trim()
        .to_string();
    let r_burst = ctx
        .client
        .exec(
            1,
            false,
            &shell_bin,
            "i=0; while [ $i -lt 40 ]; do sleep 30 & i=$((i+1)); done; echo SPAWNED=40",
        )
        .expect("burst spawn");
    let _ = ctx.client.rpc(&ControlRequest::FreezeInstance { id: 1 });
    let _ = ctx.client.rpc(&ControlRequest::ThawInstance { id: 1 });
    let r_trim = ctx
        .client
        .rpc(&ControlRequest::TrimInstance { id: 1 })
        .expect("trim");
    let trim_ok = matches!(r_trim, ControlResponse::Ok { .. });

    // Red-Team #5b: Broadcast `kill -9 -1` inside Lane B
    let _ = ctx
        .client
        .exec(1, true, &shell_bin, "kill -9 -1 2>/dev/null; echo AFTER_KILL_M1");
    let zyg_after_m1 = pid_alive(zygote_pid);
    let daemon_after_m1 = pid_alive(aegisd_pid);
    ctx.record(
        "RT5b-KillMinusOneConfined",
        zyg_after_m1 && daemon_after_m1,
        format!("zygote_alive={zyg_after_m1} aegisd_alive={daemon_after_m1}"),
    );

    let _ = ctx
        .client
        .rpc(&ControlRequest::StopInstance { id: 1 })
        .expect("stop 1");
    thread::sleep(Duration::from_millis(200));
    let cg_gone = !Path::new("/sys/fs/cgroup/aegis/inst_1").exists();
    ctx.record(
        "RT6-BurstFreezeTrimAtomicKill",
        oom_adj == "-500" && r_burst.stdout.contains("SPAWNED=40") && trim_ok && cg_gone,
        format!("oom_adj={oom_adj} trim_ok={trim_ok} cg_inst1_gone={cg_gone}"),
    );

    // Save cross-page portable ext4 -b 4096 image if requested (for Test #12 4KB -> 16KB transfer!)
    if let Some(ref dst_keep) = ctx.keep_img {
        fs::copy(&ctx.img1, dst_keep).expect("copy keep_img");
        println!(">>> Saved portable ext4 -b 4096 image to {dst_keep}");
    }
}
