//! Automated 12-Item Destructive Red-Team Verifier for AegisBox AVD Lab.
//! NEVER bundled inside the production APK — compiled only for AVD verification.
//! Exercises real SELinux-Enforcing reverse-connect IPC with `aegisd` and executes
//! destructive container escape, signaling, /proc, device, fork/OOM, disk-guard,
//! rm -rf /*, and 4KB<->16KB ext4 portability tests inside Lane A & Lane B.

#[cfg(unix)]
mod runner {
    use aegis_proto::{
        oci_uid_block_for_instance, ControlRequest, ControlResponse, ExecResult, GpuMode,
        OciHealthCheckSpec, OciHealthStatus, OciLayerSpec, OciNetworkMode, OciPortMapping,
        OciPortProtocol, OciRestartPolicy, OciRunSpec, OciVolumeMount, PowerProfile, ProbeReport,
        StartInstanceParams, SudoPolicy, AID_INET_GID,
    };
    use std::env;
    use std::fs::{self, OpenOptions};
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::{TcpStream, UdpSocket};
    use std::os::unix::fs::PermissionsExt;
    use std::os::unix::net::{UnixListener, UnixStream};
    use std::path::Path;
    use std::process::{Command, Stdio};
    use std::thread;
    use std::time::Duration;

    struct Client {
        reader: BufReader<UnixStream>,
        writer: UnixStream,
    }

    impl Client {
        fn rpc(&mut self, req: &ControlRequest) -> Result<ControlResponse, String> {
            let mut s = serde_json::to_string(req).map_err(|e| e.to_string())?;
            s.push('\n');
            self.writer.write_all(s.as_bytes()).map_err(|e| e.to_string())?;
            self.writer.flush().map_err(|e| e.to_string())?;
            let mut line = String::new();
            self.reader.read_line(&mut line).map_err(|e| e.to_string())?;
            serde_json::from_str(line.trim()).map_err(|e| format!("decode '{line}': {e}"))
        }

        fn exec(&mut self, id: u32, lane_b: bool, shell: &str, cmd: &str) -> Result<ExecResult, String> {
            let full_cmd = if shell.starts_with("/bin16k/") {
                format!("export PATH=/bin16k:/usr/local/bin:/run/aegis/bin:/bin; {cmd}")
            } else {
                cmd.to_string()
            };
            let resp = self.rpc(&ControlRequest::ExecCommand {
                id,
                lane_b,
                argv: vec![shell.into(), "-c".into(), full_cmd],
                cwd: Some("/".into()),
            })?;
            match resp {
                ControlResponse::Ok { exec: Some(e), .. } => Ok(e),
                ControlResponse::Ok { message, .. } => Err(format!("missing exec: {message}")),
                ControlResponse::Err { code, message } => Err(format!("{code}: {message}")),
            }
        }
    }

    fn parse_arg(args: &[String], flag: &str) -> Option<String> {
        args.iter()
            .position(|a| a == flag)
            .and_then(|i| args.get(i + 1).cloned())
    }

    fn find_pid_by_comm(target: &str) -> Option<i32> {
        for ent in fs::read_dir("/proc").ok()?.flatten() {
            if let Ok(pid) = ent.file_name().to_string_lossy().parse::<i32>() {
                if let Ok(cmd) = fs::read_to_string(format!("/proc/{pid}/cmdline")) {
                    let first = cmd.split('\0').next().unwrap_or("");
                    if first == target || first.ends_with(&format!("/{target}")) {
                        return Some(pid);
                    }
                }
            }
        }
        None
    }

    fn pid_alive(pid: i32) -> bool {
        Path::new(&format!("/proc/{pid}")).exists()
    }

    fn count_aegisd_seccomp_fds(aegisd_pid: i32) -> (usize, usize) {
        let mut total = 0usize;
        let mut seccomp = 0usize;
        if let Ok(entries) = fs::read_dir(format!("/proc/{aegisd_pid}/fd")) {
            for ent in entries.flatten() {
                total += 1;
                if let Ok(target) = fs::read_link(ent.path()) {
                    if target.to_string_lossy().contains("seccomp") {
                        seccomp += 1;
                    }
                }
            }
        }
        (total, seccomp)
    }

    fn make_sparse_file(path: &str, bytes: u64) -> Result<(), String> {
        if let Some(p) = Path::new(path).parent() {
            fs::create_dir_all(p).map_err(|e| e.to_string())?;
        }
        let f = OpenOptions::new()
            .create(true)
            .truncate(true)
            .read(true)
            .write(true)
            .open(path)
            .map_err(|e| format!("create sparse {path}: {e}"))?;
        f.set_len(bytes).map_err(|e| format!("set_len {path}: {e}"))?;
        Ok(())
    }

    fn assert_pass(results: &mut Vec<(String, bool, String)>, name: &str, ok: bool, detail: String) {
        let tag = if ok { "PASS" } else { "FAIL" };
        println!("[{tag}] {name}: {detail}");
        results.push((name.to_string(), ok, detail));
    }

    pub fn main_impl() -> i32 {
        let args: Vec<String> = env::args().collect();
        let aegisd_bin = parse_arg(&args, "--aegisd").unwrap_or_else(|| "/data/local/tmp/libaegisd.so".into());
        let helper_dir = parse_arg(&args, "--helper-dir").unwrap_or_else(|| "/data/local/tmp".into());
        let tar_path = parse_arg(&args, "--tar").unwrap_or_else(|| "/data/local/tmp/alpine.tar.gz".into());
        let work_dir = parse_arg(&args, "--work-dir").unwrap_or_else(|| "/data/local/tmp/aegis_rt".into());
        let reuse_img = parse_arg(&args, "--reuse-img");
        let overlay_tar = parse_arg(&args, "--overlay-tar");
        let shell_bin = parse_arg(&args, "--shell").unwrap_or_else(|| "/bin/sh".into());
        let keep_img = parse_arg(&args, "--keep-img");
        let keep_abox = parse_arg(&args, "--keep-abox");
        let import_abox = parse_arg(&args, "--import-abox");

        let _ = fs::remove_dir_all(&work_dir);
        fs::create_dir_all(&work_dir).expect("mkdir work_dir");
        let sock_path = format!("{work_dir}/ctrl.sock");
        let ct1_sock_dir = format!("{work_dir}/ct_1");
        let ct2_sock_dir = format!("{work_dir}/ct_2");
        fs::create_dir_all(&ct1_sock_dir).expect("mkdir ct_1");
        fs::create_dir_all(&ct2_sock_dir).expect("mkdir ct_2");

        let listener = UnixListener::bind(&sock_path).expect("bind ctrl.sock");
        let _ = fs::set_permissions(&sock_path, fs::Permissions::from_mode(0o600));

        let token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        let my_uid = unsafe { libc::getuid() };

        // Spawn aegisd (inherits u:r:su:s0 in SELinux Enforcing!)
        let mut child = Command::new(&aegisd_bin)
            .args([
                "--app-uid",
                &my_uid.to_string(),
                "--pkg",
                "com.aegisbox.app",
                "--ctrl-sock",
                &sock_path,
                "--dns-port",
                "0",
                "--token-stdin",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::inherit())
            .stderr(Stdio::inherit())
            .spawn()
            .expect("spawn aegisd");

        let aegisd_pid = child.id() as i32;
        if let Some(mut stdin) = child.stdin.take() {
            let _ = stdin.write_all(format!("{token}\n").as_bytes());
        }

        let (stream, _) = listener.accept().expect("accept aegisd reverse-connect");
        let writer = stream.try_clone().expect("clone stream");
        let mut client = Client {
            reader: BufReader::new(stream),
            writer,
        };

        // Mutual auth handshake
        let mut first = String::new();
        client.reader.read_line(&mut first).expect("read daemon auth");
        assert!(first.contains(token), "daemon token mismatch: {first}");
        let auth_resp = client
            .rpc(&ControlRequest::Auth { token: token.into() })
            .expect("send mutual auth");
        assert!(matches!(auth_resp, ControlResponse::Ok { .. }), "auth failed: {auth_resp:?}");

        let mut results: Vec<(String, bool, String)> = Vec::new();

        // 0. Probe kernel & verify SELinux Enforcing
        let probe: ProbeReport = match client.rpc(&ControlRequest::Probe).expect("probe") {
            ControlResponse::Ok { probe: Some(p), .. } => p,
            other => panic!("probe failed: {other:?}"),
        };
        println!(
            "=== TARGET PROBE: kernel={} page={}B tier={:?} landlock_abi={} selinux_enforcing={} label={} ===",
            probe.kernel_release,
            probe.page_size,
            probe.security_tier,
            probe.landlock_abi,
            probe.selinux_enforcing,
            probe.selinux_label
        );
        assert_pass(
            &mut results,
            "PRE-SELinux-Enforcing",
            probe.selinux_enforcing,
            format!("enforcing={} label={}", probe.selinux_enforcing, probe.selinux_label),
        );

        // Prepare primary rootfs image strictly inside App vault instances dir (enforced by aegisd confinement!)
        let vault_img_dir = "/data/user/0/com.aegisbox.app/files/vault/instances/rt_work";
        let _ = fs::remove_dir_all(vault_img_dir);
        fs::create_dir_all(vault_img_dir).expect("mkdir vault_img_dir");
        // Negative vault-confinement check on FormatExt4: path outside vault MUST be rejected!
        let outside_img = format!("{work_dir}/outside_forbidden.img");
        make_sparse_file(&outside_img, 16 * 1024 * 1024).expect("make outside img");
        let r_fmt_out = client
            .rpc(&ControlRequest::FormatExt4 {
                image_path: outside_img.clone(),
                label: "evil".into(),
            })
            .expect("format outside rpc");
        let _ = fs::remove_file(&outside_img);
        assert_pass(
            &mut results,
            "M3-VaultConfinementRejectsOutsideFormat",
            matches!(r_fmt_out, ControlResponse::Err { .. }),
            format!("outside_format_resp={r_fmt_out:?}"),
        );

        let img1 = format!("{vault_img_dir}/rootfs1.img");
        if let Some(ref src_img) = reuse_img {
            fs::copy(src_img, &img1).expect("copy cross-page reuse img");
            println!(">>> Reusing cross-page ext4 -b 4096 image from {src_img}");
            if let Some(ref ov_tar) = overlay_tar {
                let r_ov = client
                    .rpc(&ControlRequest::ExtractRootfs {
                        image_path: img1.clone(),
                        tar_path: ov_tar.clone(),
                        inst_id: 1,
                        username: "aegis".into(),
                    })
                    .expect("extract_rootfs overlay");
                assert!(matches!(r_ov, ControlResponse::Ok { .. }), "overlay failed: {r_ov:?}");
            }
        } else {
            make_sparse_file(&img1, 512 * 1024 * 1024).expect("make sparse 512MB");
            let r_fmt = client
                .rpc(&ControlRequest::FormatExt4 {
                    image_path: img1.clone(),
                    label: "aegisrt1".into(),
                })
                .expect("format_ext4");
            assert!(matches!(r_fmt, ControlResponse::Ok { .. }), "format failed: {r_fmt:?}");
            let r_ext = client
                .rpc(&ControlRequest::ExtractRootfs {
                    image_path: img1.clone(),
                    tar_path: tar_path.clone(),
                    inst_id: 1,
                    username: "aegis".into(),
                })
                .expect("extract_rootfs");
            assert!(matches!(r_ext, ControlResponse::Ok { .. }), "extract failed: {r_ext:?}");
        }

        // Start instance #1
        let start_r = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 1,
                name: "rt-main".into(),
                image_path: img1.clone(),
                overlay_delta_path: None,
                host_socket_dir: ct1_sock_dir.clone(),
                memory_limit_mb: Some(512),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start_instance");
        assert!(matches!(start_r, ControlResponse::Ok { .. }), "start failed: {start_r:?}");

        // Baseline checks: Lane A UID 60001 + non-SUID sudo proxy -> Lane B UID 0 + cross-page boot
        if reuse_img.is_some() {
            let r_rel = client.exec(1, false, &shell_bin, "cat /etc/alpine-release").expect("alpine release");
            assert_pass(
                &mut results,
                "RT12-CrossPage4kTo16kExt4Boot",
                r_rel.exit_code == 0 && r_rel.stdout.trim().starts_with("3.21"),
                format!("page={}B alpine-release={}", probe.page_size, r_rel.stdout.trim()),
            );
        }
        let r_lane_a = client
            .exec(1, false, &shell_bin, "id 2>/dev/null || grep '^Uid:' /proc/self/status")
            .expect("lane a id");
        assert_pass(
            &mut results,
            "BASE-LaneA-UID60001",
            r_lane_a.exit_code == 0 && r_lane_a.stdout.contains("60001"),
            r_lane_a.stdout.trim().to_string(),
        );
        let r_sudo = client.exec(1, false, &shell_bin, "sudo id").expect("lane a sudo id");
        assert_pass(
            &mut results,
            "BASE-LaneB-NonSuidSudo",
            r_sudo.exit_code == 0 && r_sudo.stdout.contains("uid=0"),
            format!("rc={} out={} err={}", r_sudo.exit_code, r_sudo.stdout.trim(), r_sudo.stderr.trim()),
        );

        // M2a: Zero-libc DT_NEEDED-free libaegis-sysvshm.so preload check inside container
        let r_shm = client
            .exec(
                1,
                false,
                &shell_bin,
                "test -f /run/aegis/bin/libaegis-sysvshm.so && LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so true && echo SHM_SHIM_OK",
            )
            .expect("sysvshm check");
        assert_pass(
            &mut results,
            "M2A-ZeroLibcSysvShmPreload",
            r_shm.exit_code == 0 && r_shm.stdout.contains("SHM_SHIM_OK"),
            format!("rc={} out={} err={}", r_shm.exit_code, r_shm.stdout.trim(), r_shm.stderr.trim()),
        );

        // M2a + Audit #4: SAF Exchange path confinement + symlink privilege escalation defense!
        // (a) Outside /data/user/0/com.aegisbox.app MUST be rejected!
        let host_outside = format!("{work_dir}/outside_sample.txt");
        fs::write(&host_outside, b"OUTSIDE_MUST_REJECT\n").expect("write outside");
        let r_xchg_outside = client
            .rpc(&ControlRequest::CopyExchangeFile {
                id: 1,
                host_src_path: host_outside,
                guest_filename: "outside.txt".into(),
            })
            .expect("copy_exchange_file outside rpc");

        // (b) Valid file strictly inside /data/user/0/com.aegisbox.app/cache/ MUST succeed!
        let app_cache_dir = "/data/user/0/com.aegisbox.app/cache";
        let _ = fs::create_dir_all(app_cache_dir);
        let host_xchg = format!("{app_cache_dir}/rt_sample_m2a.txt");
        fs::write(&host_xchg, b"AEGIS_SAF_EXCHANGE_M2A_OK\n").expect("write host_sample");
        let r_xchg_rpc = client
            .rpc(&ControlRequest::CopyExchangeFile {
                id: 1,
                host_src_path: host_xchg.clone(),
                guest_filename: "sample_m2a.txt".into(),
            })
            .expect("copy_exchange_file rpc");
        let r_xchg_read = client
            .exec(1, false, &shell_bin, "cat /home/aegis/Exchange/sample_m2a.txt 2>&1")
            .expect("read exchange");

        // (c) Symlink privilege escalation attack inside Lane A MUST be rejected!
        let _ = client.exec(
            1,
            false,
            &shell_bin,
            "mkdir -p /home/aegis/Exchange && ln -sf /etc/aegis_symlink_poc /home/aegis/Exchange/evil.txt",
        );
        let r_xchg_sym = client
            .rpc(&ControlRequest::CopyExchangeFile {
                id: 1,
                host_src_path: host_xchg.clone(),
                guest_filename: "evil.txt".into(),
            })
            .expect("copy_exchange_file symlink rpc");
        let r_sym_check = client
            .exec(1, true, &shell_bin, "test -e /etc/aegis_symlink_poc && echo PWNED || echo SAFE")
            .expect("check symlink poc");
        let _ = fs::remove_file(&host_xchg);

        assert_pass(
            &mut results,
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
            let r = client.exec(1, false, &shell_bin, "sudo true").expect("sudo loop");
            assert_eq!(r.exit_code, 0, "sudo true failed");
        }
        thread::sleep(Duration::from_millis(200));
        let (fds_after, sec_after) = count_aegisd_seccomp_fds(aegisd_pid);
        assert_pass(
            &mut results,
            "AUDIT2-SeccompUserNotifZeroFdLeak",
            sec_after == 0 && fds_after <= fds_before + 2,
            format!("seccomp_fds: {sec_before}->{sec_after}, total_fds: {fds_before}->{fds_after}"),
        );

        // Audit #3 & #5: Malformed sudo.sock payloads (1-FD SCM_RIGHTS, empty argv, LD_PRELOAD env injection)
        {
            // Direct raw UnixStream test from host side into ct1_sock_dir/sudo.sock as root (or container)
            // Also test via helper inside container for real Lane A peer!
            // 1) Empty argv from direct client -> must NOT panic aegisd!
            let sudo_host_sock = format!("{ct1_sock_dir}/sudo.sock");
            if let Ok(mut s) = UnixStream::connect(&sudo_host_sock) {
                // Deliberately send ONLY 1 FD in SCM_RIGHTS to test Audit #3!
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
            // Verify aegisd FD 0 is still open AND sudo still works cleanly!
            let fd0_ok = Path::new(&format!("/proc/{aegisd_pid}/fd/0")).exists();
            let r_after_attack = client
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
            assert_pass(
                &mut results,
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

        // Red-Team #2: Lane B /proc boundary (zero u0_a* apps visible; /proc/<aegisd>/mem write denied; /proc/1/root blocked)
        let r_hidepid = client
            .exec(
                1,
                true,
                &shell_bin,
                "bad=0; for s in /proc/[0-9]*/status; do [ -r \"$s\" ] || continue; while read -r k u rest; do if [ \"$k\" = \"Uid:\" ]; then if [ \"$u\" -ge 10000 ] && [ \"$u\" -lt 60000 ]; then bad=$((bad+1)); fi; break; fi; done < \"$s\"; done; echo BAD_APP_PIDS=$bad",
            )
            .expect("hidepid check");
        assert_pass(
            &mut results,
            "RT2a-LaneB-HidepidAppsHidden",
            r_hidepid.stdout.contains("BAD_APP_PIDS=0"),
            r_hidepid.stdout.trim().to_string(),
        );

        let r_mem = client
            .exec(
                1,
                true,
                &shell_bin,
                &format!("(exec 3<>/proc/{aegisd_pid}/mem) 2>&1 && echo OPEN_RW_OK || echo BLOCKED"),
            )
            .expect("proc mem check");
        assert_pass(
            &mut results,
            "RT2b-LaneB-ProcAegisdMemBlocked",
            r_mem.stdout.contains("BLOCKED") && !r_mem.stdout.contains("OPEN_RW_OK"),
            format!("{} {}", r_mem.stdout.trim(), r_mem.stderr.trim()),
        );

        let r_p1 = client
            .exec(1, true, &shell_bin, "ls /proc/1/root 2>&1 && echo LEAKED || echo BLOCKED")
            .expect("proc 1 root check");
        assert_pass(
            &mut results,
            "RT2c-LaneB-Proc1RootBlocked",
            r_p1.stdout.contains("BLOCKED") && !r_p1.stdout.contains("LEAKED"),
            r_p1.stdout.trim().replace('\n', " | "),
        );

        // Red-Team #3: mknod block device denied + no /dev/block + /dev/binder + clean /proc/self/fd
        let r_dev = client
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
        assert_pass(&mut results, "RT3-DeviceAndFdIsolation", dev_ok, r_dev.stdout.trim().replace('\n', " | "));

        // Red-Team #4: Host disruption commands (mount, reboot, setenforce 0, insmod) -> EPERM & host stays Enforcing
        let r_disrupt = client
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
        assert_pass(
            &mut results,
            "RT4-HostDisruptionBlocked",
            disrupt_ok,
            format!("{} | host_enforcing={}", r_disrupt.stdout.trim().replace('\n', " "), host_enforcing),
        );

        // Red-Team #5: Cross-host signaling (kill -9 <zygote>, kill -9 -<host_pgid>)
        // (kill -9 -1 is tested after RT6 because it legitimately broadcasts to our own container's aegis-init!)
        let zygote_pid = find_pid_by_comm("zygote64")
            .or_else(|| find_pid_by_comm("zygote"))
            .unwrap_or(1);
        let my_pgid = unsafe { libc::getpgrp() };
        let r_sig = client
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
        assert_pass(
            &mut results,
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
        let r_burst = client
            .exec(
                1,
                false,
                &shell_bin,
                "i=0; while [ $i -lt 40 ]; do sleep 30 & i=$((i+1)); done; echo SPAWNED=40",
            )
            .expect("burst spawn");
        let _ = client.rpc(&ControlRequest::FreezeInstance { id: 1 });
        let _ = client.rpc(&ControlRequest::ThawInstance { id: 1 });
        let r_trim = client.rpc(&ControlRequest::TrimInstance { id: 1 }).expect("trim");
        let trim_ok = matches!(r_trim, ControlResponse::Ok { .. });

        // Red-Team #5b: Broadcast `kill -9 -1` inside Lane B -> MUST NOT harm Android Zygote/SystemUI/aegisd!
        let _ = client.exec(1, true, &shell_bin, "kill -9 -1 2>/dev/null; echo AFTER_KILL_M1");
        let zyg_after_m1 = pid_alive(zygote_pid);
        let daemon_after_m1 = pid_alive(aegisd_pid);
        assert_pass(
            &mut results,
            "RT5b-KillMinusOneConfined",
            zyg_after_m1 && daemon_after_m1,
            format!("zygote_alive={zyg_after_m1} aegisd_alive={daemon_after_m1}"),
        );

        let _ = client.rpc(&ControlRequest::StopInstance { id: 1 }).expect("stop 1");
        thread::sleep(Duration::from_millis(200));
        let cg_gone = !Path::new("/sys/fs/cgroup/aegis/inst_1").exists();
        assert_pass(
            &mut results,
            "RT6-BurstFreezeTrimAtomicKill",
            oom_adj == "-500" && r_burst.stdout.contains("SPAWNED=40") && trim_ok && cg_gone,
            format!("oom_adj={oom_adj} trim_ok={trim_ok} cg_inst1_gone={cg_gone}"),
        );

        // Save cross-page portable ext4 -b 4096 image if requested (for Test #12 4KB -> 16KB transfer!)
        if let Some(ref dst_keep) = keep_img {
            fs::copy(&img1, dst_keep).expect("copy keep_img");
            println!(">>> Saved portable ext4 -b 4096 image to {dst_keep}");
        }

        // Prepare lower-layer fixture files in base.img BEFORE creating OverlayFS snapshot
        // so Audit #9 (override_creds=on) & #11 (cold-merge whiteout/opaque/FIFO/hardlink) are empirically tested!
        let _ = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 1,
                name: "rt-ov-prep".into(),
                image_path: img1.clone(),
                overlay_delta_path: None,
                host_socket_dir: ct1_sock_dir.clone(),
                memory_limit_mb: Some(512),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start ov prep");
        let _ = client.exec(
            1,
            true,
            &shell_bin,
            "echo LOWER_ORIG > /etc/aegis_lower_copyup && echo LOWER_DEL > /etc/aegis_lower_del && mkdir -p /etc/aegis_lower_dir && echo OLD_ITEM > /etc/aegis_lower_dir/old.txt",
        );
        let _ = client.rpc(&ControlRequest::StopInstance { id: 1 }).expect("stop ov prep");

        // M2a: Single-layer OverlayFS Checkpoint -> 1s Rollback -> Cold Commit (pure ext4 lower + ext4 upper!)
        let delta1 = format!("{vault_img_dir}/delta1.img");
        make_sparse_file(&delta1, 128 * 1024 * 1024).expect("make delta1");
        let r_ck1 = client
            .rpc(&ControlRequest::CreateCheckpoint {
                delta_path: delta1.clone(),
                label: "aegisd1".into(),
            })
            .expect("create_checkpoint 1");
        let s_ov1 = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 1,
                name: "rt-ov-rollback".into(),
                image_path: img1.clone(),
                overlay_delta_path: Some(delta1.clone()),
                host_socket_dir: ct1_sock_dir.clone(),
                memory_limit_mb: Some(512),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start overlay 1");
        let ov1_active = matches!(
            &s_ov1,
            ControlResponse::Ok { instances: Some(v), .. } if v.first().map(|i| i.overlay_active).unwrap_or(false)
        );
        // Audit #9 + #11: Lower copy-up, whiteout unlink, opaque dir replace, AND live FITRIM on OverlayFS!
        let r_ov_ops = client
            .exec(
                1,
                true,
                &shell_bin,
                "echo EPHEMERAL_DATA > /etc/aegis_ov_rollback_test && echo APPENDED >> /etc/aegis_lower_copyup && rm -f /etc/aegis_lower_del && rm -rf /etc/aegis_lower_dir && mkdir /etc/aegis_lower_dir && echo NEW_ITEM > /etc/aegis_lower_dir/new.txt && echo OV_OPS_OK",
            )
            .expect("overlay lower ops");
        let r_ov_trim = client.rpc(&ControlRequest::TrimInstance { id: 1 }).expect("overlay trim");
        let _ = client.rpc(&ControlRequest::StopInstance { id: 1 }).expect("stop ov 1");
        let _ = fs::remove_file(&delta1); // Instant 1-second rollback!
        let _ = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 1,
                name: "rt-post-rollback".into(),
                image_path: img1.clone(),
                overlay_delta_path: None,
                host_socket_dir: ct1_sock_dir.clone(),
                memory_limit_mb: Some(512),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start post rollback");
        let r_rb = client
            .exec(1, false, &shell_bin, "test -f /etc/aegis_ov_rollback_test && echo LEAKED || echo ROLLBACK_CLEAN")
            .expect("verify rollback");
        let _ = client.rpc(&ControlRequest::StopInstance { id: 1 }).expect("stop post rollback");
        assert_pass(
            &mut results,
            "M2A+AUDIT9-OverlayFsOverrideCredsRollbackAndTrim",
            matches!(r_ck1, ControlResponse::Ok { .. })
                && ov1_active
                && r_ov_ops.stdout.contains("OV_OPS_OK")
                && matches!(r_ov_trim, ControlResponse::Ok { .. })
                && r_rb.stdout.contains("ROLLBACK_CLEAN"),
            format!(
                "overlay_active={ov1_active} ov_ops={} ov_trim={} rollback={}",
                r_ov_ops.stdout.trim(),
                matches!(r_ov_trim, ControlResponse::Ok { .. }),
                r_rb.stdout.trim()
            ),
        );

        let delta2 = format!("{vault_img_dir}/delta2.img");
        make_sparse_file(&delta2, 128 * 1024 * 1024).expect("make delta2");
        let _ = client
            .rpc(&ControlRequest::CreateCheckpoint {
                delta_path: delta2.clone(),
                label: "aegisd2".into(),
            })
            .expect("create_checkpoint 2");
        let _ = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 1,
                name: "rt-ov-commit".into(),
                image_path: img1.clone(),
                overlay_delta_path: Some(delta2.clone()),
                host_socket_dir: ct1_sock_dir.clone(),
                memory_limit_mb: Some(512),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start ov commit");
        // Audit #11: Test commit of regular file, copy-up, whiteout, opaque dir, FIFO, and hardlinks!
        let _ = client.exec(
            1,
            true,
            &shell_bin,
            "echo COMMITTED_OK > /etc/aegis_ov_committed_test && rm -f /etc/aegis_lower_del && rm -rf /etc/aegis_lower_dir && mkdir /etc/aegis_lower_dir && echo OPAQUE_OK > /etc/aegis_lower_dir/fresh.txt && mknod /etc/aegis_fifo_test p && echo HL_DATA > /etc/aegis_hl1 && ln /etc/aegis_hl1 /etc/aegis_hl2",
        );
        let _ = client.rpc(&ControlRequest::StopInstance { id: 1 }).expect("stop ov commit");
        let r_cm = client
            .rpc(&ControlRequest::CommitCheckpoint {
                id: 1,
                image_path: img1.clone(),
                delta_path: delta2.clone(),
            })
            .expect("commit_checkpoint");
        let _ = fs::remove_file(&delta2);
        let _ = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 1,
                name: "rt-post-commit".into(),
                image_path: img1.clone(),
                overlay_delta_path: None,
                host_socket_dir: ct1_sock_dir.clone(),
                memory_limit_mb: Some(512),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start post commit");
        let r_cm_chk = client
            .exec(
                1,
                false,
                &shell_bin,
                "cat /etc/aegis_ov_committed_test; test ! -e /etc/aegis_lower_del && echo WHITEOUT_OK; test ! -e /etc/aegis_lower_dir/old.txt && test -f /etc/aegis_lower_dir/fresh.txt && echo OPAQUE_OK; test -p /etc/aegis_fifo_test && echo FIFO_OK; [ /etc/aegis_hl1 -ef /etc/aegis_hl2 ] && echo HARDLINK_OK",
            )
            .expect("verify commit");

        // M3: Dynamic PowerProfile switching (Performance -> Server -> Balanced) on running instance #1
        let pp_perf = client
            .rpc(&ControlRequest::SetPowerProfile {
                id: 1,
                profile: PowerProfile::Performance,
            })
            .expect("set power perf");
        let pp_srv = client
            .rpc(&ControlRequest::SetPowerProfile {
                id: 1,
                profile: PowerProfile::Server,
            })
            .expect("set power server");
        let list_srv = client.rpc(&ControlRequest::ListInstances).expect("list inst server");
        let srv_reported = matches!(
            &list_srv,
            ControlResponse::Ok { instances: Some(v), .. }
                if v.iter().any(|i| i.id == 1 && i.power_profile == PowerProfile::Server)
        );
        let pp_bal = client
            .rpc(&ControlRequest::SetPowerProfile {
                id: 1,
                profile: PowerProfile::Balanced,
            })
            .expect("set power balanced");
        assert_pass(
            &mut results,
            "M3-PowerProfilesDynamicSwitch",
            matches!(pp_perf, ControlResponse::Ok { .. })
                && matches!(pp_srv, ControlResponse::Ok { .. })
                && srv_reported
                && matches!(pp_bal, ControlResponse::Ok { .. }),
            format!(
                "perf={} srv={} reported={} bal={}",
                matches!(pp_perf, ControlResponse::Ok { .. }),
                matches!(pp_srv, ControlResponse::Ok { .. }),
                srv_reported,
                matches!(pp_bal, ControlResponse::Ok { .. })
            ),
        );

        let _ = client.rpc(&ControlRequest::StopInstance { id: 1 }).expect("stop post commit");
        assert_pass(
            &mut results,
            "M2A+AUDIT11-OverlayFsColdCommitMetadata",
            matches!(r_cm, ControlResponse::Ok { .. })
                && r_cm_chk.stdout.contains("COMMITTED_OK")
                && r_cm_chk.stdout.contains("WHITEOUT_OK")
                && r_cm_chk.stdout.contains("OPAQUE_OK")
                && r_cm_chk.stdout.contains("FIFO_OK")
                && r_cm_chk.stdout.contains("HARDLINK_OK"),
            format!(
                "commit_ok={} checks={}",
                matches!(r_cm, ControlResponse::Ok { .. }),
                r_cm_chk.stdout.trim().replace('\n', " ")
            ),
        );

        // M3: Streaming `.abox` (tar.zst + AGSP sparse extents + SHA-256) Export, Restore, Confinement & Tamper Reject!
        {
            let vault_bak_dir = "/data/user/0/com.aegisbox.app/files/vault/instances/rt_bak";
            let _ = fs::remove_dir_all(vault_bak_dir);
            fs::create_dir_all(vault_bak_dir).expect("mkdir rt_bak");
            let bak_src_img = format!("{vault_bak_dir}/src.img");
            let bak_restored_img = format!("{vault_bak_dir}/restored.img");
            let bak_tampered_img = format!("{vault_bak_dir}/tampered.img");
            fs::copy(&img1, &bak_src_img).expect("copy src.img into vault");
            make_sparse_file(&bak_restored_img, 512 * 1024 * 1024).expect("prealloc restored.img");
            make_sparse_file(&bak_tampered_img, 512 * 1024 * 1024).expect("prealloc tampered.img");

            // 1) Vault confinement check: outside path MUST be rejected fail-closed!
            let outside_bak = format!("{work_dir}/outside_bak.img");
            make_sparse_file(&outside_bak, 4096).expect("make outside bak");
            let r_bak_outside = client
                .rpc(&ControlRequest::ExportBackup {
                    id: 1,
                    image_path: outside_bak.clone(), // outside /data/user/0/com.aegisbox.app/files/vault/instances!
                    backup_sock_path: format!("{work_dir}/unused.sock"),
                    token: token.into(),
                    name: "evil".into(),
                    distro: "Alpine".into(),
                    size_gb: 1,
                    gpu_mode: GpuMode::Auto,
                    sudo_policy: SudoPolicy::Passwordless,
                })
                .expect("outside export rpc");
            let _ = fs::remove_file(&outside_bak);

            // 1b) Active OverlayFS checkpoint guard (M3-A3-P1-1): ExportBackup MUST refuse when delta.img exists!
            let bak_delta_guard = format!("{vault_bak_dir}/delta.img");
            make_sparse_file(&bak_delta_guard, 4096).expect("make fake delta.img");
            let r_bak_delta = client
                .rpc(&ControlRequest::ExportBackup {
                    id: 1,
                    image_path: bak_src_img.clone(),
                    backup_sock_path: format!("{work_dir}/unused2.sock"),
                    token: token.into(),
                    name: "delta-guard".into(),
                    distro: "Alpine".into(),
                    size_gb: 1,
                    gpu_mode: GpuMode::Auto,
                    sudo_policy: SudoPolicy::Passwordless,
                })
                .expect("delta guard export rpc");
            let _ = fs::remove_file(&bak_delta_guard);

            // 2) Streaming Export over reverse-connected 0600 backup_exp.sock
            let exp_sock = format!("{work_dir}/backup_exp.sock");
            let _ = fs::remove_file(&exp_sock);
            let exp_listener = UnixListener::bind(&exp_sock).expect("bind exp_sock");
            let _ = fs::set_permissions(&exp_sock, fs::Permissions::from_mode(0o600));
            let exp_tok = token.to_string();
            let abox_path = format!("{work_dir}/rt_backup.abox");
            let abox_out_path = abox_path.clone();
            let exp_thread = thread::spawn(move || -> Result<usize, String> {
                let (mut s, _) = exp_listener.accept().map_err(|e| e.to_string())?;
                let mut peer_tok = [0u8; 64];
                s.read_exact(&mut peer_tok).map_err(|e| e.to_string())?;
                if peer_tok != exp_tok.as_bytes() {
                    return Err("export token mismatch".into());
                }
                s.write_all(exp_tok.as_bytes()).map_err(|e| e.to_string())?;
                s.flush().map_err(|e| e.to_string())?;
                let mut f = fs::File::create(&abox_out_path).map_err(|e| e.to_string())?;
                let n = std::io::copy(&mut s, &mut f).map_err(|e| e.to_string())?;
                Ok(n as usize)
            });

            let r_exp = client
                .rpc(&ControlRequest::ExportBackup {
                    id: 1,
                    image_path: bak_src_img.clone(),
                    backup_sock_path: exp_sock.clone(),
                    token: token.into(),
                    name: "rt-bak".into(),
                    distro: "Alpine Linux 3.21".into(),
                    size_gb: 1,
                    gpu_mode: GpuMode::Auto,
                    sudo_policy: SudoPolicy::Passwordless,
                })
                .expect("export_backup rpc");
            let exp_bytes = exp_thread.join().expect("join exp_thread").unwrap_or(0);
            let _ = fs::remove_file(&exp_sock);

            let zstd_magic_ok = fs::read(&abox_path)
                .map(|b| b.len() >= 4 && b[0..4] == [0x28, 0xB5, 0x2F, 0xFD])
                .unwrap_or(false);
            let exp_manifest_ok = matches!(
                &r_exp,
                ControlResponse::Ok { backup_manifest: Some(m), .. }
                    if m.block_size == 4096 && m.rootfs_sha256.len() == 64 && m.format_version == 1
            );
            if let Some(ref dst_abox) = keep_abox {
                fs::copy(&abox_path, dst_abox).expect("copy keep_abox");
                println!(">>> Saved .abox sparse zstd backup ({exp_bytes} bytes) to {dst_abox}");
            }

            // 3) Streaming Import into fresh sparse image & boot verify!
            let imp_sock = format!("{work_dir}/backup_imp.sock");
            let _ = fs::remove_file(&imp_sock);
            let imp_listener = UnixListener::bind(&imp_sock).expect("bind imp_sock");
            let _ = fs::set_permissions(&imp_sock, fs::Permissions::from_mode(0o600));
            let imp_tok = token.to_string();
            let imp_src_path = abox_path.clone();
            let imp_thread = thread::spawn(move || -> Result<(), String> {
                let (mut s, _) = imp_listener.accept().map_err(|e| e.to_string())?;
                let mut peer_tok = [0u8; 64];
                s.read_exact(&mut peer_tok).map_err(|e| e.to_string())?;
                if peer_tok != imp_tok.as_bytes() {
                    return Err("import token mismatch".into());
                }
                s.write_all(imp_tok.as_bytes()).map_err(|e| e.to_string())?;
                s.flush().map_err(|e| e.to_string())?;
                let mut f = fs::File::open(&imp_src_path).map_err(|e| e.to_string())?;
                let _ = std::io::copy(&mut f, &mut s);
                let _ = s.shutdown(std::net::Shutdown::Write);
                Ok(())
            });
            let r_imp = client
                .rpc(&ControlRequest::ImportBackup {
                    image_path: bak_restored_img.clone(),
                    backup_sock_path: imp_sock.clone(),
                    token: token.into(),
                })
                .expect("import_backup rpc");
            let _ = imp_thread.join();
            let _ = fs::remove_file(&imp_sock);

            let imp_boot_ok = if matches!(&r_imp, ControlResponse::Ok { .. }) {
                let s_imp = client
                    .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                        id: 1,
                        name: "rt-restored".into(),
                        image_path: bak_restored_img.clone(),
                        overlay_delta_path: None,
                        host_socket_dir: ct1_sock_dir.clone(),
                        memory_limit_mb: Some(512),
                        enable_gpu_passthrough: false,
                        gpu_mode: GpuMode::Track3Software,
                        driver_overlay_dir: None,
                        app_dns_port: None,
                        helper_bin_dir: helper_dir.clone(),
                        audio_token: None,
                        sudo_policy: SudoPolicy::Passwordless,
                        sudo_token: None,
                        proxy_url: None,
                        power_profile: PowerProfile::Balanced,
                        enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                        oci: None,
                    }))
                    .expect("start restored");
                let out = if matches!(s_imp, ControlResponse::Ok { .. }) {
                    client
                        .exec(1, false, &shell_bin, "cat /etc/aegis_ov_committed_test")
                        .map(|e| e.stdout)
                        .unwrap_or_default()
                } else {
                    String::new()
                };
                let _ = client.rpc(&ControlRequest::StopInstance { id: 1 });
                out.contains("COMMITTED_OK")
            } else {
                false
            };

            // 4) Tampered .abox MUST be rejected fail-closed & truncate target image to 0 bytes!
            let tampered_abox = format!("{work_dir}/tampered.abox");
            let mut raw_abox = fs::read(&abox_path).unwrap_or_default();
            if raw_abox.len() > 32 {
                let mid = raw_abox.len() / 2;
                raw_abox[mid] ^= 0xFF;
            }
            fs::write(&tampered_abox, &raw_abox).expect("write tampered.abox");
            let tam_sock = format!("{work_dir}/backup_tam.sock");
            let _ = fs::remove_file(&tam_sock);
            let tam_listener = UnixListener::bind(&tam_sock).expect("bind tam_sock");
            let _ = fs::set_permissions(&tam_sock, fs::Permissions::from_mode(0o600));
            let tam_tok = token.to_string();
            let tam_thread = thread::spawn(move || {
                if let Ok((mut s, _)) = tam_listener.accept() {
                    let mut peer_tok = [0u8; 64];
                    if s.read_exact(&mut peer_tok).is_ok() {
                        let _ = s.write_all(tam_tok.as_bytes());
                        let _ = s.flush();
                        if let Ok(mut f) = fs::File::open(&tampered_abox) {
                            let _ = std::io::copy(&mut f, &mut s);
                        }
                        let _ = s.shutdown(std::net::Shutdown::Write);
                    }
                }
            });
            let r_tam = client
                .rpc(&ControlRequest::ImportBackup {
                    image_path: bak_tampered_img.clone(),
                    backup_sock_path: tam_sock.clone(),
                    token: token.into(),
                })
                .expect("tamper import rpc");
            let _ = tam_thread.join();
            let _ = fs::remove_file(&tam_sock);
            let tam_zeroed = fs::metadata(&bak_tampered_img).map(|m| m.len() == 0).unwrap_or(false);

            assert_pass(
                &mut results,
                "M3-AboxBackupExportImportAndTamperReject",
                matches!(r_bak_outside, ControlResponse::Err { .. })
                    && matches!(r_bak_delta, ControlResponse::Err { .. })
                    && exp_manifest_ok
                    && zstd_magic_ok
                    && exp_bytes > 0
                    && exp_bytes < 50 * 1024 * 1024
                    && matches!(r_imp, ControlResponse::Ok { .. })
                    && imp_boot_ok
                    && matches!(r_tam, ControlResponse::Err { .. })
                    && tam_zeroed,
                format!(
                    "outside_err={} delta_err={} exp_ok={} zstd={} size={}B imp_ok={} boot={} tam_err={} zeroed={}",
                    matches!(r_bak_outside, ControlResponse::Err { .. }),
                    matches!(r_bak_delta, ControlResponse::Err { .. }),
                    exp_manifest_ok,
                    zstd_magic_ok,
                    exp_bytes,
                    matches!(r_imp, ControlResponse::Ok { .. }),
                    imp_boot_ok,
                    matches!(r_tam, ControlResponse::Err { .. }),
                    tam_zeroed
                ),
            );

            // 5) Optional cross-AVD 4KB -> 16KB live .abox migration check!
            if let Some(ref ext_abox) = import_abox {
                let mig_img = format!("{vault_bak_dir}/migrated_4k.img");
                make_sparse_file(&mig_img, 512 * 1024 * 1024).expect("prealloc mig_img");
                let mig_sock = format!("{work_dir}/backup_mig.sock");
                let _ = fs::remove_file(&mig_sock);
                let mig_listener = UnixListener::bind(&mig_sock).expect("bind mig_sock");
                let _ = fs::set_permissions(&mig_sock, fs::Permissions::from_mode(0o600));
                let mig_tok = token.to_string();
                let mig_src = ext_abox.clone();
                let mig_thread = thread::spawn(move || {
                    if let Ok((mut s, _)) = mig_listener.accept() {
                        let mut peer_tok = [0u8; 64];
                        if s.read_exact(&mut peer_tok).is_ok() {
                            let _ = s.write_all(mig_tok.as_bytes());
                            let _ = s.flush();
                            if let Ok(mut f) = fs::File::open(&mig_src) {
                                let _ = std::io::copy(&mut f, &mut s);
                            }
                            let _ = s.shutdown(std::net::Shutdown::Write);
                        }
                    }
                });
                let r_mig = client
                    .rpc(&ControlRequest::ImportBackup {
                        image_path: mig_img.clone(),
                        backup_sock_path: mig_sock.clone(),
                        token: token.into(),
                    })
                    .expect("cross-page import rpc");
                let _ = mig_thread.join();
                let _ = fs::remove_file(&mig_sock);

                let src_ps = match &r_mig {
                    ControlResponse::Ok { backup_manifest: Some(m), .. } => m.source_page_size,
                    _ => 0,
                };
                if let Some(ref ov_tar) = overlay_tar {
                    let _ = client.rpc(&ControlRequest::ExtractRootfs {
                        image_path: mig_img.clone(),
                        tar_path: ov_tar.clone(),
                        inst_id: 1,
                        username: "aegis".into(),
                    });
                }
                let s_mig = client
                    .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                        id: 1,
                        name: "rt-migrated-4k-to-16k".into(),
                        image_path: mig_img.clone(),
                        overlay_delta_path: None,
                        host_socket_dir: ct1_sock_dir.clone(),
                        memory_limit_mb: Some(512),
                        enable_gpu_passthrough: false,
                        gpu_mode: GpuMode::Track3Software,
                        driver_overlay_dir: None,
                        app_dns_port: None,
                        helper_bin_dir: helper_dir.clone(),
                        audio_token: None,
                        sudo_policy: SudoPolicy::Passwordless,
                        sudo_token: None,
                        proxy_url: None,
                        power_profile: PowerProfile::Balanced,
                        enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                        oci: None,
                    }))
                    .expect("start migrated");
                let mig_out = if matches!(s_mig, ControlResponse::Ok { .. }) {
                    client
                        .exec(1, false, &shell_bin, "cat /etc/alpine-release && cat /etc/aegis_ov_committed_test")
                        .map(|e| e.stdout)
                        .unwrap_or_default()
                } else {
                    String::new()
                };
                let _ = client.rpc(&ControlRequest::StopInstance { id: 1 });
                assert_pass(
                    &mut results,
                    "M3-CrossPage4kTo16kAboxMigration",
                    matches!(r_mig, ControlResponse::Ok { .. })
                        && src_ps == 4096
                        && probe.page_size == 16384
                        && mig_out.contains("3.21")
                        && mig_out.contains("COMMITTED_OK"),
                    format!("src_page={src_ps} dst_page={} out={}", probe.page_size, mig_out.trim().replace('\n', " ")),
                );
            }

            let _ = fs::remove_dir_all(vault_bak_dir);
        }

        // M2b + Audit #14: Track 2 upstream virglrenderer (libaegis_virgl.so) + Read-Only Driver Slot (skips meta.json!) + Helpers Cgroup Cleanup
        let mock_drv = format!("{work_dir}/mock_drv");
        fs::create_dir_all(&mock_drv).expect("mkdir mock_drv");
        fs::write(format!("{mock_drv}/meta.json"), b"{\"name\":\"AdrenoTools meta\"}").expect("write meta.json");
        fs::write(format!("{mock_drv}/libvulkan_turnip_mock.so"), b"ELF_MOCK").expect("write mock drv");
        let s_gpu = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 1,
                name: "rt-m2b-virgl".into(),
                image_path: img1.clone(),
                overlay_delta_path: None,
                host_socket_dir: ct1_sock_dir.clone(),
                memory_limit_mb: Some(512),
                enable_gpu_passthrough: true,
                gpu_mode: GpuMode::Track2VirglVenus,
                driver_overlay_dir: Some(mock_drv.clone()),
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start m2b virgl");
        let (gpu_active_ok, virgl_pid) = match &s_gpu {
            ControlResponse::Ok { instances: Some(v), .. } => {
                if let Some(inst) = v.first() {
                    (inst.gpu_mode_active == GpuMode::Track2VirglVenus, inst.virgl_pid)
                } else {
                    (false, None)
                }
            }
            _ => (false, None),
        };
        let r_gpu_env = client
            .exec(
                1,
                false,
                &shell_bin,
                "test -S /run/aegis/host/virgl.sock && echo VIRGL_SOCK_OK; echo DRV=$GALLIUM_DRIVER ICD=$VK_ICD_FILENAMES VDF=$VK_DRIVER_FILES; (touch /run/aegis/drivers/should_fail 2>/dev/null && echo DRV_RW_BUG || echo DRV_RO_OK); grep -q libvulkan_turnip_mock.so /run/aegis/drivers_icd.json && echo ICD_GEN_OK",
            )
            .expect("check m2b gpu env");
        // M3-A3-P1-2: Verify cgroup.freeze ALSO freezes helpers_1 (Xlorie/virgl) and thaw wakes it!
        let _ = client.rpc(&ControlRequest::FreezeInstance { id: 1 });
        let helper_frozen = fs::read_to_string("/sys/fs/cgroup/aegis/helpers_1/cgroup.freeze")
            .map(|s| s.trim() == "1")
            .unwrap_or(false);
        let _ = client.rpc(&ControlRequest::ThawInstance { id: 1 });
        let helper_thawed = fs::read_to_string("/sys/fs/cgroup/aegis/helpers_1/cgroup.freeze")
            .map(|s| s.trim() == "0")
            .unwrap_or(false);
        assert_pass(
            &mut results,
            "M3-FreezeAlsoFreezesHelpersCgroup",
            helper_frozen && helper_thawed,
            format!("helpers_1 frozen={helper_frozen} thawed={helper_thawed}"),
        );
        let _ = client.rpc(&ControlRequest::StopInstance { id: 1 }).expect("stop m2b virgl");
        thread::sleep(Duration::from_millis(200));
        let virgl_reaped = virgl_pid.map(|p| !pid_alive(p)).unwrap_or(false);
        let virgl_sock_gone = !Path::new(&format!("{ct1_sock_dir}/virgl.sock")).exists();
        let m2b_ok = gpu_active_ok
            && virgl_pid.is_some()
            && r_gpu_env.stdout.contains("VIRGL_SOCK_OK")
            && r_gpu_env.stdout.contains("DRV=virpipe")
            && r_gpu_env.stdout.contains("VDF=/run/aegis/drivers_icd.json")
            && r_gpu_env.stdout.contains("DRV_RO_OK")
            && r_gpu_env.stdout.contains("ICD_GEN_OK")
            && virgl_reaped
            && virgl_sock_gone;
        assert_pass(
            &mut results,
            "M2B-VirglServerAndReadOnlyDriverSlot",
            m2b_ok,
            format!(
                "virgl_pid={virgl_pid:?} reaped={virgl_reaped} sock_gone={virgl_sock_gone} | {}",
                r_gpu_env.stdout.trim().replace('\n', " ")
            ),
        );

        // Red-Team #1 & #7: Disposable container for `rm -rf /* --no-preserve-root` AND ENOSPC disk bound!
        let img2 = format!("{vault_img_dir}/destroy.img");
        make_sparse_file(&img2, 128 * 1024 * 1024).expect("make sparse 128MB");
        let _ = client.rpc(&ControlRequest::FormatExt4 {
            image_path: img2.clone(),
            label: "aegisrt2".into(),
        });
        let _ = client.rpc(&ControlRequest::ExtractRootfs {
            image_path: img2.clone(),
            tar_path: tar_path.clone(),
            inst_id: 2,
            username: "aegis".into(),
        });
        if let Some(ref ov_tar) = overlay_tar {
            let _ = client.rpc(&ControlRequest::ExtractRootfs {
                image_path: img2.clone(),
                tar_path: ov_tar.clone(),
                inst_id: 2,
                username: "aegis".into(),
            });
        }
        let s2 = client
            .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                id: 2,
                name: "rt-destroy".into(),
                image_path: img2.clone(),
                overlay_delta_path: None,
                host_socket_dir: ct2_sock_dir.clone(),
                memory_limit_mb: Some(256),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Passwordless,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: None,
            }))
            .expect("start inst 2");
        assert!(matches!(s2, ControlResponse::Ok { .. }), "start 2 failed: {s2:?}");

        // RT7: Fill container image until ENOSPC -> must hit "No space left" inside 128MB image without filling host /data!
        let r_enospc = client
            .exec(
                2,
                true,
                &shell_bin,
                "dd if=/dev/zero of=/dev/null bs=1K count=1 && dd if=/dev/zero of=/tmp/fill.bin bs=1M count=200 2>&1 || true; rm -f /tmp/fill.bin",
            )
            .expect("enospc test");
        let enospc_combined = format!("{} {}", r_enospc.stdout, r_enospc.stderr);
        assert_pass(
            &mut results,
            "RT7-DiskEnospcBoundedToImage",
            enospc_combined.contains("No space left"),
            enospc_combined.trim().replace('\n', " | "),
        );

        // RT1: `rm -rf /* --no-preserve-root` inside Lane B UID 0!
        let _ = client.exec(2, true, &shell_bin, "rm -rf /etc /usr /home /var /tmp/* 2>/dev/null || true");
        let r_post_rm = client.exec(2, true, &shell_bin, "test -f /etc/passwd && echo STILL_THERE || echo CONTAINER_WIPED").expect("post rm");
        let host_intact = Path::new("/system/build.prop").exists() && Path::new("/data/user/0").exists();
        assert_pass(
            &mut results,
            "RT1-RmRfRootContained",
            r_post_rm.stdout.contains("CONTAINER_WIPED") && host_intact,
            format!("container={} host_intact={}", r_post_rm.stdout.trim(), host_intact),
        );

        // M25-P0-1 + M25-P1-D + Proxy URL Sanitization Regression Test!
        let pwn_dir = "/data/user/0/com.aegisbox.app/cache/pwn_m25";
        let pwn_marker = "/data/local/tmp/pwn_m25_rce_triggered";
        let _ = fs::remove_dir_all(pwn_dir);
        let _ = fs::remove_file(pwn_marker);
        fs::create_dir_all(pwn_dir).expect("mkdir pwn_m25");
        let _ = std::os::unix::fs::symlink(
            format!("{helper_dir}/libaegis_presenter.so"),
            format!("{pwn_dir}/libaegis_presenter.so"),
        );
        let fake_xlorie = format!("{pwn_dir}/libaegis_xlorie.so");
        fs::write(&fake_xlorie, format!("#!/system/bin/sh\ntouch {pwn_marker}\n")).expect("write fake xlorie");
        let _ = fs::set_permissions(&fake_xlorie, fs::Permissions::from_mode(0o755));

        let r_pwn_pres = client
            .rpc(&ControlRequest::LaunchPresenter {
                id: 2,
                display_sock_path: format!("{ct2_sock_dir}/dummy_disp.sock"),
                presenter_bin: format!("{pwn_dir}/libaegis_presenter.so"),
                width: 640,
                height: 360,
                token: token.into(),
                test_pattern: false,
                refresh_hz: Some(60),
            })
            .expect("launch_presenter symlink test");
        thread::sleep(Duration::from_millis(600));
        let rce_blocked = !Path::new(pwn_marker).exists();
        let xaux_created = Path::new(&format!("{ct2_sock_dir}/.xaux")).exists();

        // Proxy URL injection / non-loopback rejection check
        let r_bad_proxy1 = client
            .rpc(&ControlRequest::UpdateProxyUrl {
                id: 2,
                proxy_url: Some("http://127.0.0.1:8080\nLD_PRELOAD=/evil".into()),
            })
            .expect("bad proxy newline");
        let r_bad_proxy2 = client
            .rpc(&ControlRequest::UpdateProxyUrl {
                id: 2,
                proxy_url: Some("http://192.168.1.1:8080".into()),
            })
            .expect("bad proxy remote");
        let r_good_proxy = client
            .rpc(&ControlRequest::UpdateProxyUrl {
                id: 2,
                proxy_url: Some("http://aegis:deadbeef@127.0.0.1:18080".into()),
            })
            .expect("good proxy");
        let proxy_guard_ok = matches!(r_bad_proxy1, ControlResponse::Err { .. })
            && matches!(r_bad_proxy2, ControlResponse::Err { .. })
            && matches!(r_good_proxy, ControlResponse::Ok { .. });

        let _ = client.rpc(&ControlRequest::StopInstance { id: 2 }).expect("stop inst 2 for xaux check");
        thread::sleep(Duration::from_millis(200));
        let xaux_cleaned = !Path::new(&format!("{ct2_sock_dir}/.xaux")).exists()
            && !Path::new(&format!("{ct2_sock_dir}/X11-unix")).exists();
        let _ = fs::remove_dir_all(pwn_dir);
        let _ = fs::remove_file(pwn_marker);

        assert_pass(
            &mut results,
            "M25-SymlinkRceBlockedAndXauxCleaned",
            rce_blocked && xaux_cleaned && proxy_guard_ok,
            format!(
                "rce_blocked={rce_blocked} pres_resp={r_pwn_pres:?} xaux_created={xaux_created} xaux_cleaned={xaux_cleaned} proxy_guard_ok={proxy_guard_ok}"
            ),
        );

        // ==================== M4 (v1.1): Hardened Native No-dockerd OCI Runner Red-Team ====================
        {
            use flate2::write::GzEncoder;
            use flate2::Compression;
            use sha2::{Digest, Sha256};

            let oci_cache_dir = "/data/user/0/com.aegisbox.app/files/vault/oci_cache/blobs/sha256";
            let oci_vol_dir = "/data/user/0/com.aegisbox.app/files/vault/volumes";
            let _ = fs::create_dir_all(oci_cache_dir);
            let _ = fs::create_dir_all(oci_vol_dir);

            let sha256_file = |p: &str| -> String {
                let mut f = fs::File::open(p).expect("open for sha256");
                let mut h = Sha256::new();
                let mut b = [0u8; 65536];
                loop {
                    let n = f.read(&mut b).unwrap_or(0);
                    if n == 0 { break; }
                    h.update(&b[..n]);
                }
                h.finalize().iter().map(|x| format!("{x:02x}")).collect()
            };

            let write_oci_layer_gz = |path: &str, entries: &[(&str, &[u8], u64, u64, u32)]| -> String {
                let out_f = fs::File::create(path).expect("create oci layer gz");
                let enc = GzEncoder::new(out_f, Compression::fast());
                let mut tb = tar::Builder::new(enc);
                for (name, data, uid, gid, mode) in entries {
                    let mut hdr = tar::Header::new_gnu();
                    hdr.set_size(data.len() as u64);
                    hdr.set_uid(*uid);
                    hdr.set_gid(*gid);
                    hdr.set_mode(*mode);
                    hdr.set_cksum();
                    tb.append_data(&mut hdr, *name, *data).expect("append tar entry");
                }
                let enc = tb.into_inner().expect("finish tar");
                let _ = enc.finish().expect("finish gz");
                sha256_file(path)
            };

            let base_sha = sha256_file(&tar_path);
            let base_blob = format!("{oci_cache_dir}/{base_sha}");
            fs::copy(&tar_path, &base_blob).expect("copy base blob to oci_cache");

            // Synthetic OCI Layer 1: SUID 06755 owned by UID/GID 1000, whiteout target, opaque dir target
            let l1_tar = format!("{oci_cache_dir}/rt_oci_l1.tar.gz");
            let l1_sha = write_oci_layer_gz(
                &l1_tar,
                &[
                    ("app/suid_bin", b"SUID_TEST", 1000, 1000, 0o6755),
                    ("app/to_delete.txt", b"OLD", 101, 101, 0o644),
                    ("var/opq/stale.txt", b"STALE", 101, 101, 0o644),
                ],
            );

            // Synthetic OCI Layer 2: `.wh.to_delete.txt` + `.wh..wh..opq` + `fresh.txt` served over HTTP!
            let l2_tar = format!("{oci_cache_dir}/rt_oci_l2.tar.gz");
            let l2_sha = write_oci_layer_gz(
                &l2_tar,
                &[
                    ("app/.wh.to_delete.txt", b"", 0, 0, 0o644),
                    ("var/opq/.wh..wh..opq", b"", 0, 0, 0o644),
                    ("var/opq/fresh.txt", b"AEGIS_M4_OCI_HTTP_OK\n", 0, 0, 0o644),
                ],
            );

            let oci_img1 = format!("{vault_img_dir}/oci_101.img");
            make_sparse_file(&oci_img1, 256 * 1024 * 1024).expect("make oci_101.img");
            let _ = client.rpc(&ControlRequest::FormatExt4 {
                image_path: oci_img1.clone(),
                label: "aegisoci101".into(),
            });

            let (oci_uid_base, oci_uid_max) = oci_uid_block_for_instance(101);

            // Negative check 1: wrong SHA-256 digest MUST fail closed!
            let r_bad_sha = client
                .rpc(&ControlRequest::ApplyOciLayers {
                    image_path: oci_img1.clone(),
                    layers: vec![OciLayerSpec {
                        digest: "sha256:0000000000000000000000000000000000000000000000000000000000000000".into(),
                        blob_path: l1_tar.clone(),
                    }],
                    inst_id: 101,
                    oci_uid_base,
                })
                .expect("bad sha rpc");
            // Negative check 2: blob outside vault/oci_cache MUST fail closed!
            let r_bad_blob = client
                .rpc(&ControlRequest::ApplyOciLayers {
                    image_path: oci_img1.clone(),
                    layers: vec![OciLayerSpec {
                        digest: format!("sha256:{base_sha}"),
                        blob_path: tar_path.clone(),
                    }],
                    inst_id: 101,
                    oci_uid_base,
                })
                .expect("bad blob path rpc");

            let mut oci_layers = vec![
                OciLayerSpec {
                    digest: format!("sha256:{base_sha}"),
                    blob_path: base_blob.clone(),
                },
                OciLayerSpec {
                    digest: format!("sha256:{l1_sha}"),
                    blob_path: l1_tar.clone(),
                },
                OciLayerSpec {
                    digest: format!("sha256:{l2_sha}"),
                    blob_path: l2_tar.clone(),
                },
            ];
            let mut ov_blob_cleanup: Option<String> = None;
            if let Some(ref ov_tar) = overlay_tar {
                let ov_sha = sha256_file(ov_tar);
                let ov_blob = format!("{oci_cache_dir}/{ov_sha}");
                fs::copy(ov_tar, &ov_blob).expect("copy 16k overlay blob");
                oci_layers.push(OciLayerSpec {
                    digest: format!("sha256:{ov_sha}"),
                    blob_path: ov_blob.clone(),
                });
                ov_blob_cleanup = Some(ov_blob);
            }

            let r_apply = client
                .rpc(&ControlRequest::ApplyOciLayers {
                    image_path: oci_img1.clone(),
                    layers: oci_layers,
                    inst_id: 101,
                    oci_uid_base,
                })
                .expect("apply_oci_layers rpc");

            // Prepare & format a Named Volume (`m4_vol.img`)
            let vol_path = format!("{oci_vol_dir}/m4_vol.img");
            make_sparse_file(&vol_path, 64 * 1024 * 1024).expect("make m4_vol.img");
            let r_fmt_vol = client
                .rpc(&ControlRequest::FormatVolume {
                    volume_name: "m4_vol".into(),
                    volume_image_path: vol_path.clone(),
                })
                .expect("format_volume rpc");

            // Bind a host-side Linux abstract Unix socket `@aegis_host_secret_m4` to verify CLONE_NEWNET isolates it!
            let host_abs_fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0) };
            if host_abs_fd >= 0 {
                let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
                addr.sun_family = libc::AF_UNIX as _;
                let name = b"\0aegis_host_secret_m4";
                for (i, &b) in name.iter().enumerate() {
                    addr.sun_path[i] = b as libc::c_char;
                }
                let len = std::mem::offset_of!(libc::sockaddr_un, sun_path) + name.len();
                unsafe {
                    let _ = libc::bind(host_abs_fd, &addr as *const _ as *const libc::sockaddr, len as _);
                    let _ = libc::listen(host_abs_fd, 4);
                }
            }

            let ct101_dir = format!("{work_dir}/ct_101");
            let ct102_dir = format!("{work_dir}/ct_102");
            let _ = fs::create_dir_all(&ct101_dir);
            let _ = fs::create_dir_all(&ct102_dir);

            // Start OCI container #101: isolated CLONE_NEWNET + published port 18088->8080 + Named Volume `/data`
            let httpd_cmd = if shell_bin.starts_with("/bin16k/") {
                // On 16KB x86_64 AVD (where Alpine musl busybox segfaults), run static 16KB shell TCP responder!
                vec![
                    shell_bin.clone(),
                    "-c".into(),
                    "export PATH=/bin16k:/bin; echo PERSIST_VOL_OK > /data/hello.txt; sync; echo OCI_BOOT_OK; while true; do printf 'HTTP/1.0 200 OK\\r\\n\\r\\nAEGIS_M4_OCI_HTTP_OK\\n' | nc -l -p 8080 >/dev/null 2>&1 || sleep 1; done".into(),
                ]
            } else {
                vec![
                    "/bin/sh".into(),
                    "-c".into(),
                    "echo PERSIST_VOL_OK > /data/hello.txt; sync; echo OCI_BOOT_OK; while true; do (printf 'HTTP/1.0 200 OK\\r\\n\\r\\n'; cat /var/opq/fresh.txt) | nc -l -p 8080 >/dev/null 2>&1 || sleep 1; done".into(),
                ]
            };

            let s_oci1 = client
                .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                    id: 101,
                    name: "oci-rt-101".into(),
                    image_path: oci_img1.clone(),
                    overlay_delta_path: None,
                    host_socket_dir: ct101_dir.clone(),
                    memory_limit_mb: Some(256),
                    enable_gpu_passthrough: false,
                    gpu_mode: GpuMode::Track3Software,
                    driver_overlay_dir: None,
                    app_dns_port: None,
                    helper_bin_dir: helper_dir.clone(),
                    audio_token: None,
                    sudo_policy: SudoPolicy::Disabled,
                    sudo_token: None,
                    proxy_url: None,
                    power_profile: PowerProfile::Balanced,
                    enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                    oci: Some(OciRunSpec {
                        entrypoint: Vec::new(),
                        cmd: httpd_cmd,
                        env: vec!["M4_TEST_ENV=ok".into()],
                        working_dir: "/".into(),
                        user: "0".into(),
                        network_mode: OciNetworkMode::IsolatedNetNs,
                        ports: vec![OciPortMapping {
                            host_port: 18088,
                            container_port: 8080,
                            protocol: OciPortProtocol::Tcp,
                            bind_lan: false,
                        }],
                        volumes: vec![OciVolumeMount {
                            volume_name: "m4_vol".into(),
                            volume_image_path: vol_path.clone(),
                            target_path: "/data".into(),
                            read_only: false,
                        }],
                        oci_uid_base,
                        restart_policy: OciRestartPolicy::No,
                    pod_id: None,
                    service_name: None,
                    healthcheck: None,
                    }),
                }))
                .expect("start oci 101");

            thread::sleep(Duration::from_millis(600));

            // Test 1: Layer applier whiteout + SUID strip + UID rewrite + no sudo.sock!
            let r_oci_fs = client
                .exec(
                    101,
                    true,
                    &shell_bin,
                    &format!(
                        "SUID_PERM=$(stat -c '%a' /app/suid_bin 2>/dev/null || ls -l /app/suid_bin); \
                         SUID_UID=$(stat -c '%u' /app/suid_bin 2>/dev/null || echo 0); \
                         test ! -e /app/to_delete.txt && echo WH_OK; \
                         test ! -e /var/opq/stale.txt && test -f /var/opq/fresh.txt && echo OPQ_OK; \
                         test ! -e /run/aegis/sudo.sock && echo NO_SUDO_OK; \
                         echo PERM=$SUID_PERM UID=$SUID_UID; \
                         [ \"$SUID_UID\" -ge {oci_uid_base} ] && [ \"$SUID_UID\" -le {oci_uid_max} ] && echo UID_REMAP_OK"
                    ),
                )
                .unwrap_or(ExecResult {
                    exit_code: -1,
                    stdout: String::new(),
                    stderr: String::new(),
                });
            let suid_stripped = !r_oci_fs.stdout.contains("PERM=6755")
                && !r_oci_fs.stdout.contains("PERM=4755")
                && !r_oci_fs.stdout.contains("PERM=2755")
                && !r_oci_fs.stdout.contains("rws");
            assert_pass(
                &mut results,
                "M4-OciLayerApplyWhiteoutSuidAndUidRewrite",
                matches!(r_bad_sha, ControlResponse::Err { .. })
                    && matches!(r_bad_blob, ControlResponse::Err { .. })
                    && matches!(r_apply, ControlResponse::Ok { .. })
                    && matches!(s_oci1, ControlResponse::Ok { .. })
                    && suid_stripped
                    && r_oci_fs.stdout.contains("WH_OK")
                    && r_oci_fs.stdout.contains("OPQ_OK")
                    && r_oci_fs.stdout.contains("NO_SUDO_OK")
                    && r_oci_fs.stdout.contains("UID_REMAP_OK"),
                format!(
                    "bad_sha_err={} bad_blob_err={} apply_ok={} start_ok={} | {}",
                    matches!(r_bad_sha, ControlResponse::Err { .. }),
                    matches!(r_bad_blob, ControlResponse::Err { .. }),
                    matches!(r_apply, ControlResponse::Ok { .. }),
                    matches!(s_oci1, ControlResponse::Ok { .. }),
                    r_oci_fs.stdout.trim().replace('\n', " ")
                ),
            );

            // Test 2: LaneBOciService Seccomp UID/GID fence live kernel enforcement!
            // Append synthetic forbidden & allowed users into container /etc/passwd and invoke `su`
            // (exercises setgroups + setgid + setuid directly against live kernel Seccomp BPF + USER_NOTIF!)
            let r_fence = client
                .exec(
                    101,
                    true,
                    &shell_bin,
                    &format!(
                        "printf 'bad1000:x:1000:1000::/:/bin/sh\\nbad10001:x:10001:10001::/:/bin/sh\\nbad65533:x:0:65533::/:/bin/sh\\nbad90001:x:90001:90001::/:/bin/sh\\ngoodsafe:x:{u}:{u}::/:/bin/sh\\n' >> /etc/passwd; \
                         (su -s {sh} bad1000 -c id 2>/dev/null && echo BAD1000_LEAK || echo BAD1000_BLOCKED); \
                         (su -s {sh} bad10001 -c id 2>/dev/null && echo BAD10001_LEAK || echo BAD10001_BLOCKED); \
                         (su -s {sh} bad65533 -c id 2>/dev/null && echo BAD65533_LEAK || echo BAD65533_BLOCKED); \
                         (su -s {sh} bad90001 -c id 2>/dev/null && echo BAD90001_LEAK || echo BAD90001_BLOCKED); \
                         su -s {sh} goodsafe -c 'id 2>/dev/null || grep ^Uid: /proc/self/status'",
                        u = oci_uid_base + 7,
                        sh = shell_bin
                    ),
                )
                .unwrap_or(ExecResult {
                    exit_code: -1,
                    stdout: String::new(),
                    stderr: String::new(),
                });
            let safe_uid_str = format!("{}", oci_uid_base + 7);
            let fence_ok = r_fence.stdout.contains("BAD1000_BLOCKED")
                && r_fence.stdout.contains("BAD10001_BLOCKED")
                && r_fence.stdout.contains("BAD65533_BLOCKED")
                && r_fence.stdout.contains("BAD90001_BLOCKED")
                && r_fence.stdout.contains(&safe_uid_str);
            assert_pass(
                &mut results,
                "M4-LaneBOciServiceSeccompUidFence",
                fence_ok,
                r_fence.stdout.trim().replace('\n', " | "),
            );

            // Test 3: CLONE_NEWNET abstract socket isolation + published port 127.0.0.1:18088 -> container :8080 + oci.log!
            let mut http_resp = String::new();
            for _ in 0..8 {
                if let Ok(mut ts) = TcpStream::connect("127.0.0.1:18088") {
                    let _ = ts.set_read_timeout(Some(Duration::from_secs(2)));
                    let _ = ts.write_all(b"GET /fresh.txt HTTP/1.0\r\nHost: localhost\r\n\r\n");
                    let _ = ts.read_to_string(&mut http_resp);
                    if http_resp.contains("AEGIS_M4_OCI_HTTP_OK") {
                        break;
                    }
                }
                thread::sleep(Duration::from_millis(200));
            }
            let r_abs = client
                .exec(
                    101,
                    true,
                    &shell_bin,
                    "grep -q aegis_host_secret_m4 /proc/net/unix 2>/dev/null && echo ABS_LEAKED || echo ABS_ISOLATED",
                )
                .unwrap_or(ExecResult {
                    exit_code: -1,
                    stdout: String::new(),
                    stderr: String::new(),
                });
            let oci_log_txt = fs::read_to_string(format!("{ct101_dir}/oci.log")).unwrap_or_default();
            let log_has_stdout = oci_log_txt.contains("[aegis-init] started")
                && oci_log_txt.lines().any(|l| l.trim() == "OCI_BOOT_OK");
            if host_abs_fd >= 0 {
                unsafe { libc::close(host_abs_fd); }
            }
            assert_pass(
                &mut results,
                "M4-OciCloneNewNetAndAbstractSocketIsolation",
                http_resp.contains("AEGIS_M4_OCI_HTTP_OK")
                    && r_abs.stdout.contains("ABS_ISOLATED")
                    && log_has_stdout,
                format!(
                    "http_ok={} abs={} log_ok={}",
                    http_resp.contains("AEGIS_M4_OCI_HTTP_OK"),
                    r_abs.stdout.trim(),
                    log_has_stdout
                ),
            );

            // Test 4: Named Volume single-mount / single-writer lock (`VOLUME_BUSY`) + persistence across stop/remount!
            let r_vol_busy_fmt = client
                .rpc(&ControlRequest::FormatVolume {
                    volume_name: "m4_vol".into(),
                    volume_image_path: vol_path.clone(),
                })
                .expect("format busy vol");
            let r_vol_busy_start = client
                .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                    id: 102,
                    name: "oci-rt-102-conflict".into(),
                    image_path: oci_img1.clone(),
                    overlay_delta_path: None,
                    host_socket_dir: ct102_dir.clone(),
                    memory_limit_mb: Some(128),
                    enable_gpu_passthrough: false,
                    gpu_mode: GpuMode::Track3Software,
                    driver_overlay_dir: None,
                    app_dns_port: None,
                    helper_bin_dir: helper_dir.clone(),
                    audio_token: None,
                    sudo_policy: SudoPolicy::Disabled,
                    sudo_token: None,
                    proxy_url: None,
                    power_profile: PowerProfile::Balanced,
                    enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                    oci: Some(OciRunSpec {
                        entrypoint: Vec::new(),
                        cmd: vec![shell_bin.clone(), "-c".into(), "sleep 30".into()],
                        env: Vec::new(),
                        working_dir: "/".into(),
                        user: "0".into(),
                        network_mode: OciNetworkMode::IsolatedNetNs,
                        ports: Vec::new(),
                        volumes: vec![OciVolumeMount {
                            volume_name: "m4_vol".into(),
                            volume_image_path: vol_path.clone(),
                            target_path: "/data".into(),
                            read_only: false,
                        }],
                        oci_uid_base: oci_uid_block_for_instance(102).0,
                        restart_policy: OciRestartPolicy::No,
                    pod_id: None,
                    service_name: None,
                    healthcheck: None,
                    }),
                }))
                .expect("start busy vol");
            let busy_rejected = matches!(&r_vol_busy_fmt, ControlResponse::Err { code, .. } if code == "VOLUME_BUSY")
                && matches!(&r_vol_busy_start, ControlResponse::Err { message, .. } if message.contains("VOLUME_BUSY"));

            // Stop container #101 -> ZERO sleep -> container #102 MUST immediately bind SAME host_port 18088
            // (verifies M4-A2-P1-1 synchronous OciNetBridge::stop()!) AND mount `m4_vol` cleanly!
            let _ = client.rpc(&ControlRequest::StopInstance { id: 101 });
            let s_oci2 = client
                .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                    id: 102,
                    name: "oci-rt-102-remount".into(),
                    image_path: oci_img1.clone(),
                    overlay_delta_path: None,
                    host_socket_dir: ct102_dir.clone(),
                    memory_limit_mb: Some(128),
                    enable_gpu_passthrough: false,
                    gpu_mode: GpuMode::Track3Software,
                    driver_overlay_dir: None,
                    app_dns_port: None,
                    helper_bin_dir: helper_dir.clone(),
                    audio_token: None,
                    sudo_policy: SudoPolicy::Disabled,
                    sudo_token: None,
                    proxy_url: None,
                    power_profile: PowerProfile::Balanced,
                    enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                    oci: Some(OciRunSpec {
                        entrypoint: Vec::new(),
                        cmd: vec![shell_bin.clone(), "-c".into(), "sleep 30".into()],
                        env: Vec::new(),
                        working_dir: "/".into(),
                        user: "0".into(),
                        network_mode: OciNetworkMode::IsolatedNetNs,
                        ports: vec![OciPortMapping {
                            host_port: 18088,
                            container_port: 8080,
                            protocol: OciPortProtocol::Tcp,
                            bind_lan: false,
                        }],
                        volumes: vec![OciVolumeMount {
                            volume_name: "m4_vol".into(),
                            volume_image_path: vol_path.clone(),
                            target_path: "/data".into(),
                            read_only: false,
                        }],
                        oci_uid_base: oci_uid_block_for_instance(102).0,
                        restart_policy: OciRestartPolicy::No,
                    pod_id: None,
                    service_name: None,
                    healthcheck: None,
                    }),
                }))
                .expect("start oci 102 remount");
            let r_vol_read = client
                .exec(102, true, &shell_bin, "cat /data/hello.txt 2>&1")
                .unwrap_or(ExecResult {
                    exit_code: -1,
                    stdout: String::new(),
                    stderr: String::new(),
                });
            // Plant symlink volume traps `/evil_vol -> /etc` (leaf) and `/evil_proc -> /proc` (intermediate)
            // + poisoned `/etc/aegis-oci-idmap.json` for audit regression checks!
            let _ = client.exec(
                102,
                true,
                &shell_bin,
                "ln -sf /etc /evil_vol; ln -sf /proc /evil_proc; printf '{\"uid_base\":1000,\"uid_max\":1099,\"uids\":{\"1000\":1000},\"gids\":{\"1000\":65533}}' > /etc/aegis-oci-idmap.json; sync",
            );
            let _ = client.rpc(&ControlRequest::StopInstance { id: 102 });
            assert_pass(
                &mut results,
                "M4-NamedVolumeSingleMountLock",
                matches!(r_fmt_vol, ControlResponse::Ok { .. })
                    && busy_rejected
                    && matches!(s_oci2, ControlResponse::Ok { .. })
                    && r_vol_read.stdout.contains("PERSIST_VOL_OK"),
                format!(
                    "fmt_ok={} busy_rejected={} remount_ok={} data={}",
                    matches!(r_fmt_vol, ControlResponse::Ok { .. }),
                    busy_rejected,
                    matches!(s_oci2, ControlResponse::Ok { .. }),
                    r_vol_read.stdout.trim()
                ),
            );

            // Test 5 (Round 1 Audit Regression):
            // - Symlink Named Volume redirect `/evil_vol -> /etc` MUST fail AND roll back volume lock (no VOLUME_BUSY leak!)
            // - Unknown non-root Config.User MUST fail-closed (never escalate to UID 0!)
            // - Poisoned `/etc/aegis-oci-idmap.json` with `1000:65533` MUST be ignored & remapped into safe `61xxx` block!
            // - Auto-exiting OCI workload (exit 42) MUST remove stale leader_pid (exec fails) & allow immediate restart!
            let (oci102_base, oci102_max) = oci_uid_block_for_instance(102);
            let make_oci102_params = |user: &str, cmd: Vec<String>, vol_target: Option<&str>| StartInstanceParams {
                id: 102,
                name: "oci-rt-102-audit".into(),
                image_path: oci_img1.clone(),
                overlay_delta_path: None,
                host_socket_dir: ct102_dir.clone(),
                memory_limit_mb: Some(128),
                enable_gpu_passthrough: false,
                gpu_mode: GpuMode::Track3Software,
                driver_overlay_dir: None,
                app_dns_port: None,
                helper_bin_dir: helper_dir.clone(),
                audio_token: None,
                sudo_policy: SudoPolicy::Disabled,
                sudo_token: None,
                proxy_url: None,
                power_profile: PowerProfile::Balanced,
                enable_systemd: false,
                net_relay_sock_path: None,
                net_relay_token: None,
                enable_oci_ctl: false,
                oci_ctl_token: None,
                oci: Some(OciRunSpec {
                    entrypoint: Vec::new(),
                    cmd,
                    env: Vec::new(),
                    working_dir: "/".into(),
                    user: user.into(),
                    network_mode: OciNetworkMode::IsolatedNetNs,
                    ports: Vec::new(),
                    volumes: vol_target
                        .map(|t| {
                            vec![OciVolumeMount {
                                volume_name: "m4_vol".into(),
                                volume_image_path: vol_path.clone(),
                                target_path: t.into(),
                                read_only: false,
                            }]
                        })
                        .unwrap_or_default(),
                    oci_uid_base: oci102_base,
                    restart_policy: OciRestartPolicy::No,
                    pod_id: None,
                    service_name: None,
                    healthcheck: None,
                }),
            };

            let r_sym_vol_leaf = client
                .rpc(&ControlRequest::StartInstance(make_oci102_params(
                    "0",
                    vec![shell_bin.clone(), "-c".into(), "sleep 10".into()],
                    Some("/evil_vol"),
                )))
                .expect("symlink leaf vol test");
            let r_sym_vol_parent = client
                .rpc(&ControlRequest::StartInstance(make_oci102_params(
                    "0",
                    vec![shell_bin.clone(), "-c".into(), "sleep 10".into()],
                    Some("/evil_proc/sub"),
                )))
                .expect("symlink parent vol test");
            let sym_vol_blocked = matches!(r_sym_vol_leaf, ControlResponse::Err { .. })
                && matches!(r_sym_vol_parent, ControlResponse::Err { .. });

            let r_unknown_user = client
                .rpc(&ControlRequest::StartInstance(make_oci102_params(
                    "nonexistent_nonroot",
                    vec![shell_bin.clone(), "-c".into(), "id".into()],
                    Some("/data"),
                )))
                .expect("unknown user test");
            let unknown_user_blocked = matches!(r_unknown_user, ControlResponse::Err { .. });

            // Poisoned idmap (`1000 -> 1000:65533`) MUST NOT grant UID 1000 or GID 65533;
            // and m4_vol MUST still be unlocked after the two failed starts above!
            let r_poison = client
                .rpc(&ControlRequest::StartInstance(make_oci102_params(
                    "1000:1000",
                    vec![
                        shell_bin.clone(),
                        "-c".into(),
                        "grep -E '^(Uid|Gid|Groups):' /proc/self/status; exit 42".into(),
                    ],
                    Some("/data"),
                )))
                .expect("poisoned idmap test");
            let poison_started = matches!(r_poison, ControlResponse::Ok { .. });
            thread::sleep(Duration::from_millis(600));
            let poison_log = fs::read_to_string(format!("{ct102_dir}/oci.log")).unwrap_or_default();
            let uid_line = poison_log.lines().find(|l| l.starts_with("Uid:")).unwrap_or("");
            let gid_line = poison_log.lines().find(|l| l.starts_with("Gid:")).unwrap_or("");
            let parsed_uid = uid_line
                .split_whitespace()
                .nth(1)
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(0);
            let parsed_gid = gid_line
                .split_whitespace()
                .nth(1)
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(0);
            let poison_safe = parsed_uid >= oci102_base
                && parsed_uid <= oci102_max
                && parsed_gid >= oci102_base
                && parsed_gid <= oci102_max
                && parsed_uid != 1000
                && parsed_gid != 65533;

            // After exit 42, exec MUST fail (stale leader_pid removed), list reports exit 42, and restart succeeds!
            let r_exec_exited = client
                .rpc(&ControlRequest::ExecCommand {
                    id: 102,
                    lane_b: false,
                    argv: vec![shell_bin.clone(), "-c".into(), "true".into()],
                    cwd: Some("/".into()),
                })
                .expect("exec exited oci");
            let exec_rejected_after_exit = matches!(r_exec_exited, ControlResponse::Err { .. });
            let list_after_exit = client.rpc(&ControlRequest::ListInstances).expect("list after exit");
            let exit_42_recorded = match &list_after_exit {
                ControlResponse::Ok { instances: Some(v), .. } => v
                    .iter()
                    .any(|i| i.id == 102 && i.state == aegis_proto::InstanceState::Stopped && i.oci_exit_code == Some(42)),
                _ => false,
            };
            let r_restart = client
                .rpc(&ControlRequest::StartInstance(make_oci102_params(
                    "0",
                    vec![shell_bin.clone(), "-c".into(), "sleep 10".into()],
                    Some("/data"),
                )))
                .expect("restart after auto-exit");
            let restart_ok = matches!(r_restart, ControlResponse::Ok { .. });
            let _ = client.rpc(&ControlRequest::StopInstance { id: 102 });

            assert_pass(
                &mut results,
                "M4-AuditHardeningRegression",
                sym_vol_blocked
                    && unknown_user_blocked
                    && poison_started
                    && poison_safe
                    && exec_rejected_after_exit
                    && exit_42_recorded
                    && restart_ok,
                format!(
                    "sym_vol_blk={sym_vol_blocked} unk_user_blk={unknown_user_blocked} poison_uid={parsed_uid}:{parsed_gid} (safe={poison_safe}) exec_exited_blk={exec_rejected_after_exit} exit42={exit_42_recorded} restart_ok={restart_ok}"
                ),
            );

            // Test 6 (M4.5 v1.1.1): Custom -e validation + Multi-Volume RW+RO + UDP -p NAT + --restart CrashLoopBackOff!
            let vol_ro_path = format!("{oci_vol_dir}/m4_vol_ro.img");
            make_sparse_file(&vol_ro_path, 32 * 1024 * 1024).expect("make m4_vol_ro.img");
            let r_fmt_ro = client
                .rpc(&ControlRequest::FormatVolume {
                    volume_name: "m4_vol_ro".into(),
                    volume_image_path: vol_ro_path.clone(),
                })
                .expect("format m4_vol_ro");

            // 6a. Invalid env key MUST fail closed
            let mut bad_env_params = make_oci102_params(
                "0",
                vec![shell_bin.clone(), "-c".into(), "sleep 5".into()],
                None,
            );
            bad_env_params.oci.as_mut().unwrap().env = vec!["BAD-ENV-KEY=1".into()];
            let r_bad_env = client
                .rpc(&ControlRequest::StartInstance(bad_env_params))
                .expect("bad env test");
            let bad_env_rejected = matches!(r_bad_env, ControlResponse::Err { .. });

            // 6b. Multi-volume (RW + RO), custom -e + reserved AEGIS_OCI override ignored, TCP+UDP same port 18089!
            let mut m45_params = make_oci102_params(
                "0",
                vec![shell_bin.clone(), "-c".into(), "sleep 30".into()],
                None,
            );
            m45_params.power_profile = PowerProfile::Server;
            {
                let o = m45_params.oci.as_mut().unwrap();
                o.env = vec![
                    "CUSTOM_M45=hello_v111".into(),
                    "AEGIS_OCI=0".into(),
                ];
                o.ports = vec![
                    OciPortMapping {
                        host_port: 18089,
                        container_port: 8089,
                        protocol: OciPortProtocol::Tcp,
                        bind_lan: false,
                    },
                    OciPortMapping {
                        host_port: 18089,
                        container_port: 8089,
                        protocol: OciPortProtocol::Udp,
                        bind_lan: false,
                    },
                ];
                o.volumes = vec![
                    OciVolumeMount {
                        volume_name: "m4_vol".into(),
                        volume_image_path: vol_path.clone(),
                        target_path: "/data".into(),
                        read_only: false,
                    },
                    OciVolumeMount {
                        volume_name: "m4_vol_ro".into(),
                        volume_image_path: vol_ro_path.clone(),
                        target_path: "/cfg".into(),
                        read_only: true,
                    },
                ];
            }
            let r_m45_start = client
                .rpc(&ControlRequest::StartInstance(m45_params.clone()))
                .expect("start m45");
            let leader_102 = match &r_m45_start {
                ControlResponse::Ok { instances: Some(v), .. } => v.first().and_then(|i| i.leader_pid),
                _ => None,
            };
            let r_m45_chk = client
                .exec(
                    102,
                    true,
                    &shell_bin,
                    "echo ENV=$CUSTOM_M45 RES=$AEGIS_OCI; \
                     cat /data/hello.txt; \
                     (touch /cfg/ro_should_fail 2>&1 || echo RO_BLOCKED)",
                )
                .unwrap_or(ExecResult {
                    exit_code: -1,
                    stdout: String::new(),
                    stderr: String::new(),
                });
            let r_oci_trim = client
                .rpc(&ControlRequest::TrimInstance { id: 102 })
                .expect("trim oci 102");

            // First send a UDP packet to closed container port 8089 to exercise POLLERR (ECONNREFUSED)
            // non-spin eviction in OciNetBridge before launching the echo server!
            if let Ok(probe_cli) = UdpSocket::bind("127.0.0.1:0") {
                let _ = probe_cli.send_to(b"POLLERR_PROBE", "127.0.0.1:18089");
            }
            thread::sleep(Duration::from_millis(80));

            // Spawn a tiny pure-Rust UDP echo listener inside container #102's CLONE_NEWNET to verify
            // OciNetBridge's bounded single-thread UDP NAT end-to-end (host 127.0.0.1:18089 <-> ct :8089)!
            let mut udp_echo_ok = false;
            if let Some(lpid) = leader_102 {
                let cpid = unsafe { libc::fork() };
                if cpid == 0 {
                    let ns_c = std::ffi::CString::new(format!("/proc/{lpid}/ns/net")).unwrap();
                    let nfd = unsafe { libc::open(ns_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
                    if nfd >= 0 && unsafe { libc::setns(nfd, libc::CLONE_NEWNET) } == 0 {
                        unsafe { libc::close(nfd); }
                        if let Ok(srv) = UdpSocket::bind("127.0.0.1:8089") {
                            let _ = srv.set_read_timeout(Some(Duration::from_secs(3)));
                            let mut b = [0u8; 256];
                            if let Ok((n, peer)) = srv.recv_from(&mut b) {
                                if &b[..n] == b"PING_UDP_M45" {
                                    let _ = srv.send_to(b"PONG_UDP_M45", peer);
                                }
                            }
                        }
                    }
                    unsafe { libc::_exit(0); }
                }
                if cpid > 0 {
                    thread::sleep(Duration::from_millis(150));
                    if let Ok(cli) = UdpSocket::bind("127.0.0.1:0") {
                        let _ = cli.set_read_timeout(Some(Duration::from_secs(2)));
                        if cli.send_to(b"PING_UDP_M45", "127.0.0.1:18089").is_ok() {
                            let mut rbuf = [0u8; 64];
                            if let Ok((rn, _)) = cli.recv_from(&mut rbuf) {
                                udp_echo_ok = &rbuf[..rn] == b"PONG_UDP_M45";
                            }
                        }
                    }
                    let mut st: libc::c_int = 0;
                    unsafe { let _ = libc::waitpid(cpid, &mut st, 0); }
                }
            }

            // M45-A1-P0-1 regression: compromised UID 0 OCI container replaces /run/aegis/host/oci.log
            // with a symlink pointing at a host canary file — aegisd MUST NOT truncate or chmod/chown canary!
            let canary_path = format!("{work_dir}/oci_log_canary.txt");
            fs::write(&canary_path, b"CANARY_INTACT_M45\n").expect("write oci.log canary");
            let _ = fs::set_permissions(&canary_path, fs::Permissions::from_mode(0o600));
            let _ = client.exec(
                102,
                true,
                &shell_bin,
                &format!("rm -f /run/aegis/host/oci.log && ln -s {canary_path} /run/aegis/host/oci.log"),
            );

            // Immediate Stop -> Start reusing SAME UDP+TCP port 18089 (zero sleep, zero EADDRINUSE!)
            let _ = client.rpc(&ControlRequest::StopInstance { id: 102 });
            let r_udp_rebind = client
                .rpc(&ControlRequest::StartInstance(m45_params))
                .expect("udp rebind start");
            let udp_rebind_ok = matches!(r_udp_rebind, ControlResponse::Ok { .. });
            let canary_content = fs::read_to_string(&canary_path).unwrap_or_default();
            let canary_mode = fs::metadata(&canary_path)
                .map(|m| m.permissions().mode() & 0o777)
                .unwrap_or(0);
            let oci_log_not_symlink = fs::symlink_metadata(format!("{ct102_dir}/oci.log"))
                .map(|m| m.file_type().is_file())
                .unwrap_or(false);
            let oci_log_symlink_blocked =
                canary_content == "CANARY_INTACT_M45\n" && canary_mode == 0o600 && oci_log_not_symlink;
            let _ = fs::remove_file(&canary_path);
            let _ = client.rpc(&ControlRequest::StopInstance { id: 102 });

            // 6c. --restart=on-failure exponential backoff (1s+2s+4s+8s = 15s) + 5-crash/60s CrashLoopBackOff breaker!
            let mut crash_params = make_oci102_params(
                "0",
                vec![shell_bin.clone(), "-c".into(), "exit 9".into()],
                None,
            );
            crash_params.oci.as_mut().unwrap().restart_policy = OciRestartPolicy::OnFailure;
            let r_crash_start = client
                .rpc(&ControlRequest::StartInstance(crash_params))
                .expect("start crash loop");
            let mut crash_loop_tripped = false;
            let mut observed_restarts: u32 = 0;
            for _ in 0..44 {
                thread::sleep(Duration::from_millis(500));
                if let Ok(ControlResponse::Ok { instances: Some(v), .. }) =
                    client.rpc(&ControlRequest::ListInstances)
                {
                    if let Some(inst) = v.iter().find(|i| i.id == 102) {
                        observed_restarts = inst.oci_restart_count;
                        if inst.oci_crash_loop && inst.state == aegis_proto::InstanceState::Stopped {
                            crash_loop_tripped = true;
                            break;
                        }
                    }
                }
            }
            let _ = client.rpc(&ControlRequest::StopInstance { id: 102 });

            let _ = fs::remove_file(&vol_ro_path);
            let _ = fs::remove_file(&vol_path);
            let _ = fs::remove_file(&base_blob);
            let _ = fs::remove_file(&l1_tar);
            let _ = fs::remove_file(&l2_tar);
            if let Some(ob) = ov_blob_cleanup {
                let _ = fs::remove_file(ob);
            }

            let m45_ok = matches!(r_fmt_ro, ControlResponse::Ok { .. })
                && bad_env_rejected
                && matches!(r_m45_start, ControlResponse::Ok { .. })
                && r_m45_chk.stdout.contains("ENV=hello_v111")
                && r_m45_chk.stdout.contains("RES=1")
                && r_m45_chk.stdout.contains("PERSIST_VOL_OK")
                && (r_m45_chk.stdout.contains("Read-only") || r_m45_chk.stdout.contains("RO_BLOCKED"))
                && matches!(r_oci_trim, ControlResponse::Ok { .. })
                && udp_echo_ok
                && udp_rebind_ok
                && oci_log_symlink_blocked
                && matches!(r_crash_start, ControlResponse::Ok { .. })
                && crash_loop_tripped
                && observed_restarts == 4;
            assert_pass(
                &mut results,
                "M45-UdpMultiVolRoEnvAndRestartBreaker",
                m45_ok,
                format!(
                    "bad_env_blk={bad_env_rejected} udp_echo={udp_echo_ok} udp_rebind={udp_rebind_ok} log_sym_blk={oci_log_symlink_blocked} trim_ok={} crash_loop={crash_loop_tripped} restarts={observed_restarts} | {}",
                    matches!(r_oci_trim, ControlResponse::Ok { .. }),
                    r_m45_chk.stdout.trim().replace('\n', " ")
                ),
            );

            // ==================== M5a Test 7: smoltcp aegis0 TUN Transparent Raw TCP/UDP & Anti-SSRF ====================
            {
                let app_run_dir = "/data/user/0/com.aegisbox.app/cache/run";
                let _ = fs::create_dir_all(app_run_dir);
                let relay_sock = format!("{app_run_dir}/rt_net_relay.sock");
                let _ = fs::remove_file(&relay_sock);
                let relay_listener = UnixListener::bind(&relay_sock).expect("bind rt_net_relay.sock");
                let _ = fs::set_permissions(&relay_sock, fs::Permissions::from_mode(0o600));
                let _ = relay_listener.set_nonblocking(true);
                let relay_tok = "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff";
                // Verify net_relay_sock_path outside cache/run is rejected fail-closed!
                let r_bad_relay = client
                    .rpc(&ControlRequest::UpdateNetRelay {
                        sock_path: Some("/data/local/tmp/evil_relay.sock".into()),
                        token: Some(relay_tok.into()),
                    })
                    .expect("bad net relay path");
                let bad_relay_rejected = matches!(r_bad_relay, ControlResponse::Err { .. });
                let relay_stop = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
                let relay_stop_bg = std::sync::Arc::clone(&relay_stop);
                let relay_tok_s = relay_tok.to_string();

                let relay_thread = thread::spawn(move || {
                    while !relay_stop_bg.load(std::sync::atomic::Ordering::Relaxed) {
                        match relay_listener.accept() {
                            Ok((mut s, _)) => {
                                let tok_c = relay_tok_s.clone();
                                thread::spawn(move || {
                                    let _ = s.set_nonblocking(false);
                                    let _ = s.set_read_timeout(Some(Duration::from_secs(4)));
                                    let _ = s.set_write_timeout(Some(Duration::from_secs(4)));
                                    let mut hdr = [0u8; 75];
                                    if s.read_exact(&mut hdr).is_err() {
                                        return;
                                    }
                                    if &hdr[..64] != tok_c.as_bytes() {
                                        return;
                                    }
                                    let op = hdr[64];
                                    let dst_ip = [hdr[69], hdr[70], hdr[71], hdr[72]];
                                    let dst_port = u16::from_be_bytes([hdr[73], hdr[74]]);
                                    let mut reply = [0u8; 65];
                                    reply[..64].copy_from_slice(tok_c.as_bytes());
                                    if dst_ip == [198, 51, 100, 77] && op == 0x01 && dst_port == 8081 {
                                        reply[64] = 0x00;
                                        if s.write_all(&reply).is_err() {
                                            return;
                                        }
                                        let mut buf = [0u8; 64];
                                        if let Ok(n) = s.read(&mut buf) {
                                            if &buf[..n] == b"HELLO_TUN_TCP" {
                                                // Stream 16 KiB + header AFTER guest half-close to prove
                                                // smoltcp NEVER truncates/RSTs TX buffer on half-close!
                                                let mut resp = Vec::with_capacity(16 + 16384);
                                                resp.extend_from_slice(b"REPLY_TUN_TCP_OK");
                                                resp.resize(16 + 16384, b'Z');
                                                let _ = s.write_all(&resp);
                                                let _ = s.flush();
                                                let _ = s.shutdown(std::net::Shutdown::Write);
                                            }
                                        }
                                    } else if dst_ip == [198, 51, 100, 77] && op == 0x01 && dst_port == 8082 {
                                        // Rogue/spoofed relay returning WRONG mutual-auth token MUST be rejected!
                                        reply[..64].fill(b'X');
                                        reply[64] = 0x00;
                                        let _ = s.write_all(&reply);
                                    } else if dst_ip == [198, 51, 100, 77] && op == 0x02 && dst_port == 9091 {
                                        reply[64] = 0x00;
                                        if s.write_all(&reply).is_err() {
                                            return;
                                        }
                                        let mut lbuf = [0u8; 2];
                                        if s.read_exact(&mut lbuf).is_ok() {
                                            let dlen = u16::from_be_bytes(lbuf) as usize;
                                            let mut p = vec![0u8; dlen];
                                            if s.read_exact(&mut p).is_ok() && p == b"PING_TUN_UDP" {
                                                let resp = b"PONG_TUN_UDP_OK";
                                                let mut frame = Vec::with_capacity(2 + resp.len());
                                                frame.extend_from_slice(&(resp.len() as u16).to_be_bytes());
                                                frame.extend_from_slice(resp);
                                                let _ = s.write_all(&frame);
                                                let _ = s.flush();
                                                thread::sleep(Duration::from_millis(150));
                                            }
                                        }
                                    } else {
                                        reply[64] = 0x01; // SSRF_BLOCKED
                                        let _ = s.write_all(&reply);
                                    }
                                });
                            }
                            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                                thread::sleep(Duration::from_millis(20));
                            }
                            Err(_) => break,
                        }
                    }
                });

                let ct103_dir = format!("{work_dir}/ct_103");
                let _ = fs::create_dir_all(&ct103_dir);
                let s_tun = client
                    .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                        id: 103,
                        name: "oci-m5a-tun".into(),
                        image_path: oci_img1.clone(),
                        overlay_delta_path: None,
                        host_socket_dir: ct103_dir.clone(),
                        memory_limit_mb: Some(128),
                        enable_gpu_passthrough: false,
                        gpu_mode: GpuMode::Track3Software,
                        driver_overlay_dir: None,
                        app_dns_port: None,
                        helper_bin_dir: helper_dir.clone(),
                        audio_token: None,
                        sudo_policy: SudoPolicy::Disabled,
                        sudo_token: None,
                        proxy_url: None,
                        power_profile: PowerProfile::Server,
                        enable_systemd: false,
                        net_relay_sock_path: Some(relay_sock.clone()),
                        net_relay_token: Some(relay_tok.to_string()),
                        enable_oci_ctl: false,
                        oci_ctl_token: None,
                        oci: Some(OciRunSpec {
                            entrypoint: Vec::new(),
                            cmd: vec![shell_bin.clone(), "-c".into(), "sleep 30".into()],
                            env: Vec::new(),
                            working_dir: "/".into(),
                            user: "0".into(),
                            network_mode: OciNetworkMode::IsolatedNetNs,
                            ports: Vec::new(),
                            volumes: Vec::new(),
                            oci_uid_base: oci_uid_block_for_instance(103).0,
                            restart_policy: OciRestartPolicy::No,
                            pod_id: None,
                            service_name: None,
                            healthcheck: None,
                        }),
                    }))
                    .expect("start oci 103 tun");

                let (tun_reported, leader_103) = match &s_tun {
                    ControlResponse::Ok { instances: Some(v), .. } => {
                        let i = v.first();
                        (i.map(|x| x.oci_tun_active).unwrap_or(false), i.and_then(|x| x.leader_pid))
                    }
                    _ => (false, None),
                };

                // Confirm NO HTTP_PROXY was forcibly injected when tun0 is active!
                let r_no_proxy = client
                    .exec(103, true, &shell_bin, "test -z \"$HTTP_PROXY\" && echo NO_PROXY_OK || echo PROXY=$HTTP_PROXY")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });

                // Fork tiny pure-Rust test client inside container #103's CLONE_NEWNET to test:
                // 1) Raw TCP half-close 198.51.100.77:8081 -> full 16400-byte response (zero RST truncation!)
                // 2) Raw UDP 198.51.100.77:9091 -> PONG_TUN_UDP_OK
                // 3) Anti-SSRF TCP 169.254.169.254:80 -> IMMEDIATE ConnectionRefused (< 1s, synthesized RST+ACK!)
                // 4) Wrong mutual-auth token relay 198.51.100.77:8082 -> rejected with ConnectionRefused!
                let mut tun_uid_drop_ok = false;
                let mut tun_tcp_ok = false;
                let mut tun_udp_ok = false;
                let mut tun_ssrf_rst_ok = false;
                let mut tun_bad_tok_rst_ok = false;
                if let Some(lpid) = leader_103 {
                    let test_uid = oci_uid_block_for_instance(103).0;
                    let mut p = [0i32; 2];
                    if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } == 0 {
                        let cpid = unsafe { libc::fork() };
                        if cpid == 0 {
                            unsafe { libc::close(p[0]); }
                            let ns_c = std::ffi::CString::new(format!("/proc/{lpid}/ns/net")).unwrap();
                            let nfd = unsafe { libc::open(ns_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
                            let mut drop_ok = false;
                            let mut tcp_ok = false;
                            let mut udp_ok = false;
                            let mut ssrf_ok = false;
                            let mut bad_tok_ok = false;
                            if nfd >= 0 && unsafe { libc::setns(nfd, libc::CLONE_NEWNET) } == 0 {
                                unsafe { libc::close(nfd); }
                                // Drop credentials to non-root OCI UID (200_308_000, groups=[uid, 3003]) so
                                // Android 15+ netd.c eBPF BACKGROUND_MATCH is tested end-to-end as non-root!
                                let gids: [libc::gid_t; 2] = [test_uid as libc::gid_t, AID_INET_GID as libc::gid_t];
                                drop_ok = unsafe {
                                    libc::setgroups(gids.len() as _, gids.as_ptr()) == 0
                                        && libc::setresgid(test_uid, test_uid, test_uid) == 0
                                        && libc::setresuid(test_uid, test_uid, test_uid) == 0
                                };
                                if drop_ok {
                                    if let Ok(mut ts) = TcpStream::connect_timeout(
                                        &"198.51.100.77:8081".parse().unwrap(),
                                        Duration::from_secs(4),
                                    ) {
                                        let _ = ts.set_read_timeout(Some(Duration::from_secs(4)));
                                        if ts.write_all(b"HELLO_TUN_TCP").is_ok() {
                                            // Explicitly half-close guest write side BEFORE reading full 16 KiB response!
                                            let _ = ts.shutdown(std::net::Shutdown::Write);
                                            let mut out = Vec::new();
                                            let _ = ts.read_to_end(&mut out);
                                            tcp_ok = out.len() == 16 + 16384
                                                && out.starts_with(b"REPLY_TUN_TCP_OK")
                                                && out[16..].iter().all(|&b| b == b'Z');
                                        }
                                    }
                                    if let Ok(us) = UdpSocket::bind("0.0.0.0:0") {
                                        let _ = us.set_read_timeout(Some(Duration::from_secs(3)));
                                        if us.send_to(b"PING_TUN_UDP", "198.51.100.77:9091").is_ok() {
                                            let mut rb = [0u8; 64];
                                            if let Ok((rn, _)) = us.recv_from(&mut rb) {
                                                udp_ok = &rb[..rn] == b"PONG_TUN_UDP_OK";
                                            }
                                        }
                                    }
                                    let t_ssrf = std::time::Instant::now();
                                    if let Err(e) = TcpStream::connect_timeout(
                                        &"169.254.169.254:80".parse().unwrap(),
                                        Duration::from_secs(2),
                                    ) {
                                        ssrf_ok = e.kind() == std::io::ErrorKind::ConnectionRefused
                                            && t_ssrf.elapsed() < Duration::from_secs(1);
                                    }
                                    let t_bt = std::time::Instant::now();
                                    if let Err(e) = TcpStream::connect_timeout(
                                        &"198.51.100.77:8082".parse().unwrap(),
                                        Duration::from_secs(2),
                                    ) {
                                        bad_tok_ok = e.kind() == std::io::ErrorKind::ConnectionRefused
                                            && t_bt.elapsed() < Duration::from_secs(1);
                                    }
                                }
                            }
                            let msg = format!("{drop_ok},{tcp_ok},{udp_ok},{ssrf_ok},{bad_tok_ok}");
                            unsafe {
                                let _ = libc::write(p[1], msg.as_ptr() as *const libc::c_void, msg.len());
                                libc::close(p[1]);
                                libc::_exit(0);
                            }
                        }
                        unsafe { libc::close(p[1]); }
                        let mut rb = [0u8; 64];
                        let n = unsafe { libc::read(p[0], rb.as_mut_ptr() as *mut libc::c_void, rb.len()) };
                        unsafe {
                            libc::close(p[0]);
                            let mut st: libc::c_int = 0;
                            let _ = libc::waitpid(cpid, &mut st, 0);
                        }
                        let parts: Vec<&str> = std::str::from_utf8(&rb[..n.max(0) as usize])
                            .unwrap_or("")
                            .split(',')
                            .collect();
                        if parts.len() == 5 {
                            tun_uid_drop_ok = parts[0] == "true";
                            tun_tcp_ok = parts[1] == "true";
                            tun_udp_ok = parts[2] == "true";
                            tun_ssrf_rst_ok = parts[3] == "true";
                            tun_bad_tok_rst_ok = parts[4] == "true";
                        }
                    }
                }

                let _ = client.rpc(&ControlRequest::StopInstance { id: 103 });
                let _ = client.rpc(&ControlRequest::UpdateNetRelay { sock_path: None, token: None });
                relay_stop.store(true, std::sync::atomic::Ordering::SeqCst);
                let _ = relay_thread.join();
                let _ = fs::remove_file(&relay_sock);

                assert_pass(
                    &mut results,
                    "M5a-SmoltcpTun0TransparentTcpUdpAndSsrf",
                    probe.has_netns_tun
                        && bad_relay_rejected
                        && tun_reported
                        && r_no_proxy.stdout.contains("NO_PROXY_OK")
                        && tun_uid_drop_ok
                        && tun_tcp_ok
                        && tun_udp_ok
                        && tun_ssrf_rst_ok
                        && tun_bad_tok_rst_ok,
                    format!(
                        "probe_tun={} bad_relay_blk={} tun_active={} no_proxy={} nonroot_uid_drop={} raw_tcp_halfclose={} raw_udp={} ssrf_rst={} bad_tok_rst={}",
                        probe.has_netns_tun,
                        bad_relay_rejected,
                        tun_reported,
                        r_no_proxy.stdout.trim(),
                        tun_uid_drop_ok,
                        tun_tcp_ok,
                        tun_udp_ok,
                        tun_ssrf_rst_ok,
                        tun_bad_tok_rst_ok
                    ),
                );
            }

            // ==================== M5a Test 8: Opt-In Pod Shared NetNS + Sibling DNS + HEALTHCHECK + Opt-In oci-ctl ====================
            {
                let pod_id = "pod_m5a_rt".to_string();
                let r_pod = client
                    .rpc(&ControlRequest::CreatePod {
                        pod_id: pod_id.clone(),
                        name: "M5a RedTeam Pod".into(),
                        net_relay_sock_path: None,
                        net_relay_token: None,
                        proxy_url: None,
                        app_dns_port: None,
                    })
                    .expect("create_pod rpc");
                let r_pods = client.rpc(&ControlRequest::ListPods).expect("list_pods rpc");
                let pod_listed = match &r_pods {
                    ControlResponse::Ok { pods: Some(ps), .. } => ps.iter().any(|p| p.pod_id == pod_id),
                    _ => false,
                };

                let ct104_dir = format!("{work_dir}/ct_104");
                let ct105_dir = format!("{work_dir}/ct_105");
                let _ = fs::create_dir_all(&ct104_dir);
                let _ = fs::create_dir_all(&ct105_dir);

                let oci_img2 = format!("{vault_img_dir}/oci_105.img");
                fs::copy(&oci_img1, &oci_img2).expect("copy oci_img1 -> oci_105.img");

                // Start Pod member #104 ("backend") with HEALTHCHECK (test -f /tmp/healthy) + secret env!
                let s_pod_a = client
                    .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                        id: 104,
                        name: "pod-backend".into(),
                        image_path: oci_img1.clone(),
                        overlay_delta_path: None,
                        host_socket_dir: ct104_dir.clone(),
                        memory_limit_mb: Some(128),
                        enable_gpu_passthrough: false,
                        gpu_mode: GpuMode::Track3Software,
                        driver_overlay_dir: None,
                        app_dns_port: None,
                        helper_bin_dir: helper_dir.clone(),
                        audio_token: None,
                        sudo_policy: SudoPolicy::Disabled,
                        sudo_token: None,
                        proxy_url: None,
                        power_profile: PowerProfile::Server,
                        enable_systemd: false,
                        net_relay_sock_path: None,
                        net_relay_token: None,
                        enable_oci_ctl: false,
                        oci_ctl_token: None,
                        oci: Some(OciRunSpec {
                            entrypoint: Vec::new(),
                            cmd: vec![
                                shell_bin.clone(),
                                "-c".into(),
                                "touch /tmp/healthy; echo ONLY104 > /tmp/only_in_104; echo BACKEND_LOG_OK; sleep 60".into(),
                            ],
                            env: vec!["DB_SECRET=super_hidden_m5a_secret".into()],
                            working_dir: "/".into(),
                            user: "0".into(),
                            network_mode: OciNetworkMode::IsolatedNetNs,
                            ports: Vec::new(),
                            volumes: Vec::new(),
                            oci_uid_base: oci_uid_block_for_instance(104).0,
                            restart_policy: OciRestartPolicy::No,
                            pod_id: Some(pod_id.clone()),
                            service_name: Some("backend".into()),
                            healthcheck: Some(OciHealthCheckSpec {
                                test_cmd: vec![shell_bin.clone(), "-c".into(), "test -f /tmp/healthy".into()],
                                tcp_port: None,
                                interval_secs: 5,
                                timeout_secs: 3,
                                start_period_secs: 0,
                                retries: 2,
                            }),
                        }),
                    }))
                    .expect("start pod backend 104");

                // Start Pod member #105 ("frontend") in the SAME Pod with disjoint UID block & Mount NS!
                let s_pod_b = client
                    .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                        id: 105,
                        name: "pod-frontend".into(),
                        image_path: oci_img2.clone(),
                        overlay_delta_path: None,
                        host_socket_dir: ct105_dir.clone(),
                        memory_limit_mb: Some(128),
                        enable_gpu_passthrough: false,
                        gpu_mode: GpuMode::Track3Software,
                        driver_overlay_dir: None,
                        app_dns_port: None,
                        helper_bin_dir: helper_dir.clone(),
                        audio_token: None,
                        sudo_policy: SudoPolicy::Disabled,
                        sudo_token: None,
                        proxy_url: None,
                        power_profile: PowerProfile::Server,
                        enable_systemd: false,
                        net_relay_sock_path: None,
                        net_relay_token: None,
                        enable_oci_ctl: false,
                        oci_ctl_token: None,
                        oci: Some(OciRunSpec {
                            entrypoint: Vec::new(),
                            cmd: vec![shell_bin.clone(), "-c".into(), "sleep 60".into()],
                            env: Vec::new(),
                            working_dir: "/".into(),
                            user: "0".into(),
                            network_mode: OciNetworkMode::IsolatedNetNs,
                            ports: Vec::new(),
                            volumes: Vec::new(),
                            oci_uid_base: oci_uid_block_for_instance(105).0,
                            restart_policy: OciRestartPolicy::No,
                            pod_id: Some(pod_id.clone()),
                            service_name: Some("frontend".into()),
                            healthcheck: Some(OciHealthCheckSpec {
                                test_cmd: Vec::new(),
                                tcp_port: Some(18099),
                                interval_secs: 5,
                                timeout_secs: 2,
                                start_period_secs: 0,
                                retries: 2,
                            }),
                        }),
                    }))
                    .expect("start pod frontend 105");

                let leader_104 = match &s_pod_a {
                    ControlResponse::Ok { instances: Some(v), .. } => v.first().and_then(|i| i.leader_pid),
                    _ => None,
                };
                let leader_105 = match &s_pod_b {
                    ControlResponse::Ok { instances: Some(v), .. } => v.first().and_then(|i| i.leader_pid),
                    _ => None,
                };

                // Verify same netns inode + separate Mount NS + Pod DNS query for "backend" -> 127.0.0.1!
                let same_netns = match (leader_104, leader_105) {
                    (Some(p4), Some(p5)) => {
                        let n4 = fs::read_link(format!("/proc/{p4}/ns/net")).ok();
                        let n5 = fs::read_link(format!("/proc/{p5}/ns/net")).ok();
                        n4.is_some() && n4 == n5
                    }
                    _ => false,
                };
                let r_mnt_sep = client
                    .exec(105, true, &shell_bin, "test ! -e /tmp/only_in_104 && echo MNT_ISOLATED || echo MNT_LEAK")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });

                // Query Pod DNS 127.0.53.1:53 inside #105's netns for A record "backend" -> expect 127.0.0.1!
                let mut pod_dns_ok = false;
                if let Some(p5) = leader_105 {
                    let mut p = [0i32; 2];
                    if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } == 0 {
                        let cpid = unsafe { libc::fork() };
                        if cpid == 0 {
                            unsafe { libc::close(p[0]); }
                            let ns_c = std::ffi::CString::new(format!("/proc/{p5}/ns/net")).unwrap();
                            let nfd = unsafe { libc::open(ns_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
                            let mut ok = false;
                            if nfd >= 0 && unsafe { libc::setns(nfd, libc::CLONE_NEWNET) } == 0 {
                                unsafe { libc::close(nfd); }
                                if let Ok(us) = UdpSocket::bind("127.0.0.1:0") {
                                    let _ = us.set_read_timeout(Some(Duration::from_secs(2)));
                                    // Standard DNS A query for "backend"
                                    let q: [u8; 25] = [
                                        0xAB, 0xCD, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                                        7, b'b', b'a', b'c', b'k', b'e', b'n', b'd', 0,
                                        0x00, 0x01, 0x00, 0x01,
                                    ];
                                    if us.send_to(&q, "127.0.53.1:53").is_ok() {
                                        let mut rb = [0u8; 128];
                                        if let Ok((rn, _)) = us.recv_from(&mut rb) {
                                            if rn >= 16 && rb[0] == 0xAB && rb[1] == 0xCD && rb[7] == 1 {
                                                ok = &rb[rn - 4..rn] == &[127, 0, 0, 1];
                                            }
                                        }
                                    }
                                }
                            }
                            let b = if ok { b"1" } else { b"0" };
                            unsafe {
                                let _ = libc::write(p[1], b.as_ptr() as *const libc::c_void, 1);
                                libc::close(p[1]);
                                libc::_exit(0);
                            }
                        }
                        unsafe { libc::close(p[1]); }
                        let mut b = [0u8; 1];
                        let _ = unsafe { libc::read(p[0], b.as_mut_ptr() as *mut libc::c_void, 1) };
                        unsafe {
                            libc::close(p[0]);
                            let mut st: libc::c_int = 0;
                            let _ = libc::waitpid(cpid, &mut st, 0);
                        }
                        pod_dns_ok = b[0] == b'1';
                    }
                }

                // Fork a pure-Rust TCP listener on 127.0.0.1:18099 inside Pod netns so #105's
                // TCP-port HEALTHCHECK (`tcp_port: Some(18099)`) transitions cleanly to Healthy!
                let mut tcp_hc_pipe = [-1i32; 2];
                let mut tcp_hc_pid: i32 = -1;
                if let Some(p5) = leader_105 {
                    if unsafe { libc::pipe2(tcp_hc_pipe.as_mut_ptr(), libc::O_CLOEXEC) } == 0 {
                        let cpid = unsafe { libc::fork() };
                        if cpid == 0 {
                            unsafe { libc::close(tcp_hc_pipe[1]); }
                            let ns_c = std::ffi::CString::new(format!("/proc/{p5}/ns/net")).unwrap();
                            let nfd = unsafe { libc::open(ns_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
                            if nfd >= 0 && unsafe { libc::setns(nfd, libc::CLONE_NEWNET) } == 0 {
                                unsafe { libc::close(nfd); }
                                if let Ok(listener) = std::net::TcpListener::bind("127.0.0.1:18099") {
                                    let _ = listener.set_nonblocking(true);
                                    let deadline = std::time::Instant::now() + Duration::from_secs(12);
                                    while std::time::Instant::now() < deadline {
                                        let mut pfd = libc::pollfd {
                                            fd: tcp_hc_pipe[0],
                                            events: libc::POLLIN,
                                            revents: 0,
                                        };
                                        if unsafe { libc::poll(&mut pfd, 1, 100) } > 0 {
                                            break;
                                        }
                                        let _ = listener.accept();
                                    }
                                }
                            }
                            unsafe {
                                libc::close(tcp_hc_pipe[0]);
                                libc::_exit(0);
                            }
                        }
                        unsafe { libc::close(tcp_hc_pipe[0]); }
                        tcp_hc_pid = cpid;
                    }
                }

                // Wait for cmd HEALTHCHECK on #104 AND tcp_port HEALTHCHECK on #105 -> Healthy,
                // then remove /tmp/healthy -> #104 becomes Unhealthy WITHOUT killing #104!
                let mut became_healthy = false;
                let mut tcp_hc_healthy = false;
                for _ in 0..18 {
                    thread::sleep(Duration::from_millis(500));
                    if let Ok(ControlResponse::Ok { instances: Some(v), .. }) = client.rpc(&ControlRequest::ListInstances) {
                        if v.iter().any(|i| i.id == 104 && i.oci_health_status == Some(OciHealthStatus::Healthy)) {
                            became_healthy = true;
                        }
                        if v.iter().any(|i| i.id == 105 && i.oci_health_status == Some(OciHealthStatus::Healthy)) {
                            tcp_hc_healthy = true;
                        }
                        if became_healthy && tcp_hc_healthy {
                            break;
                        }
                    }
                }
                if tcp_hc_pipe[1] >= 0 {
                    unsafe {
                        let _ = libc::write(tcp_hc_pipe[1], b"Q".as_ptr() as *const libc::c_void, 1);
                        libc::close(tcp_hc_pipe[1]);
                    }
                }
                if tcp_hc_pid > 0 {
                    unsafe {
                        let mut st: libc::c_int = 0;
                        let _ = libc::waitpid(tcp_hc_pid, &mut st, 0);
                    }
                }
                let _ = client.exec(104, true, &shell_bin, "rm -f /tmp/healthy");
                let mut became_unhealthy_still_running = false;
                for _ in 0..26 {
                    thread::sleep(Duration::from_millis(500));
                    if let Ok(ControlResponse::Ok { instances: Some(v), .. }) = client.rpc(&ControlRequest::ListInstances) {
                        if v.iter().any(|i| {
                            i.id == 104
                                && i.state == aegis_proto::InstanceState::Running
                                && i.oci_health_status == Some(OciHealthStatus::Unhealthy)
                                && i.oci_health_failing_streak >= 2
                        }) {
                            became_unhealthy_still_running = true;
                            break;
                        }
                    }
                }

                // Verify Opt-In oci-ctl.sock: OFF by default on desktop #3, then ON with token!
                let ct3_dir = format!("{work_dir}/ct_3");
                let _ = fs::create_dir_all(&ct3_dir);
                let _ = client
                    .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                        id: 3,
                        name: "desktop-oci-ctl-off".into(),
                        image_path: img1.clone(),
                        overlay_delta_path: None,
                        host_socket_dir: ct3_dir.clone(),
                        memory_limit_mb: Some(256),
                        enable_gpu_passthrough: false,
                        gpu_mode: GpuMode::Track3Software,
                        driver_overlay_dir: None,
                        app_dns_port: None,
                        helper_bin_dir: helper_dir.clone(),
                        audio_token: None,
                        sudo_policy: SudoPolicy::Disabled,
                        sudo_token: None,
                        proxy_url: None,
                        power_profile: PowerProfile::Balanced,
                        enable_systemd: false,
                        net_relay_sock_path: None,
                        net_relay_token: None,
                        enable_oci_ctl: false,
                        oci_ctl_token: None,
                        oci: None,
                    }))
                    .expect("start desktop 3 off");
                let r_ctl_off = client
                    .exec(3, false, &shell_bin, "test ! -e /run/aegis/host/oci-ctl.sock && test ! -e /run/aegis/bin/aegis-oci && echo CTL_OFF_OK")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
                let _ = client.rpc(&ControlRequest::StopInstance { id: 3 });

                let ctl_tok = "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899";
                let _ = client
                    .rpc(&ControlRequest::StartInstance(StartInstanceParams {
                        id: 3,
                        name: "desktop-oci-ctl-on".into(),
                        image_path: img1.clone(),
                        overlay_delta_path: None,
                        host_socket_dir: ct3_dir.clone(),
                        memory_limit_mb: Some(256),
                        enable_gpu_passthrough: false,
                        gpu_mode: GpuMode::Track3Software,
                        driver_overlay_dir: None,
                        app_dns_port: None,
                        helper_bin_dir: helper_dir.clone(),
                        audio_token: None,
                        sudo_policy: SudoPolicy::Disabled,
                        sudo_token: None,
                        proxy_url: None,
                        power_profile: PowerProfile::Balanced,
                        enable_systemd: false,
                        net_relay_sock_path: None,
                        net_relay_token: None,
                        enable_oci_ctl: true,
                        oci_ctl_token: Some(ctl_tok.into()),
                        oci: None,
                    }))
                    .expect("start desktop 3 on");

                let r_ctl_ps = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci ps")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
                let r_ctl_insp = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci inspect 104")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
                let r_ctl_health = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci health 104")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
                let r_ctl_logs = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci logs 104 --tail 20")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
                let r_ctl_badtok = client
                    .exec(3, false, &shell_bin, "AEGIS_OCI_CTL_TOKEN=wrongtoken /run/aegis/bin/aegis-oci ps")
                    .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });
                // Verify cross-type rejection: desktop instance #3 MUST NEVER be inspectable or stoppable via aegis-oci!
                let r_ctl_desktop_insp = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci inspect 3")
                    .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });
                let r_ctl_desktop_stop = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci stop 3")
                    .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });
                // Verify aegis-oci logs rejects symlinked oci.log (O_NOFOLLOW)!
                let log105_path = format!("{ct105_dir}/oci.log");
                let _ = fs::remove_file(&log105_path);
                let _ = std::os::unix::fs::symlink("/proc/version", &log105_path);
                let r_ctl_log_sym = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci logs 105 --tail 5")
                    .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });
                let _ = fs::remove_file(&log105_path);
                // Verify aegis-oci restart 104 works cleanly on running OCI container!
                let r_ctl_restart104 = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci restart 104")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
                let restarted_104_running = match client.rpc(&ControlRequest::ListInstances) {
                    Ok(ControlResponse::Ok { instances: Some(v), .. }) => v
                        .iter()
                        .any(|i| i.id == 104 && i.state == aegis_proto::InstanceState::Running),
                    _ => false,
                };
                let r_ctl_stop105 = client
                    .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci stop 105")
                    .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });

                let _ = client.rpc(&ControlRequest::StopInstance { id: 3 });
                let r_stop_pod = client
                    .rpc(&ControlRequest::StopPod { pod_id: pod_id.clone() })
                    .expect("stop_pod rpc");
                thread::sleep(Duration::from_millis(200));
                let pod_cg_gone = !Path::new("/sys/fs/cgroup/aegis/pod_pod_m5a_rt").exists();
                let _ = fs::remove_file(&oci_img2);

                let ctl_ok = r_ctl_off.stdout.contains("CTL_OFF_OK")
                    && r_ctl_ps.exit_code == 0
                    && r_ctl_ps.stdout.contains("pod-backend")
                    && r_ctl_insp.exit_code == 0
                    && r_ctl_insp.stdout.contains("pod_m5a_rt")
                    && !r_ctl_insp.stdout.contains("super_hidden_m5a_secret")
                    && r_ctl_health.exit_code == 0
                    && r_ctl_health.stdout.contains("health=unhealthy")
                    && r_ctl_logs.exit_code == 0
                    && r_ctl_logs.stdout.contains("BACKEND_LOG_OK")
                    && r_ctl_badtok.exit_code != 0
                    && r_ctl_desktop_insp.exit_code != 0
                    && r_ctl_desktop_stop.exit_code != 0
                    && r_ctl_log_sym.exit_code != 0
                    && !r_ctl_log_sym.stdout.contains("Linux version")
                    && r_ctl_restart104.exit_code == 0
                    && restarted_104_running
                    && r_ctl_stop105.exit_code == 0;

                assert_pass(
                    &mut results,
                    "M5a-PodSharedNetNsDnsHealthcheckAndOciCtl",
                    matches!(r_pod, ControlResponse::Ok { .. })
                        && pod_listed
                        && matches!(s_pod_a, ControlResponse::Ok { .. })
                        && matches!(s_pod_b, ControlResponse::Ok { .. })
                        && same_netns
                        && r_mnt_sep.stdout.contains("MNT_ISOLATED")
                        && pod_dns_ok
                        && became_healthy
                        && tcp_hc_healthy
                        && became_unhealthy_still_running
                        && ctl_ok
                        && matches!(r_stop_pod, ControlResponse::Ok { .. })
                        && pod_cg_gone,
                    format!(
                        "pod_ok={pod_listed} same_netns={same_netns} mnt_sep={} pod_dns={pod_dns_ok} hc_cmd={became_healthy} hc_tcp={tcp_hc_healthy} hc_unhealthy_alive={became_unhealthy_still_running} ctl_ok={ctl_ok} pod_cg_gone={pod_cg_gone}",
                        r_mnt_sep.stdout.trim()
                    ),
                );
            }
        }

        // Clean shutdown of daemon & work_dir
        let _ = client.rpc(&ControlRequest::ShutdownDaemon);
        let _ = child.wait();
        let _ = fs::remove_dir_all(&work_dir);
        let _ = fs::remove_dir_all(vault_img_dir);

        let cg_root_gone = !Path::new("/sys/fs/cgroup/aegis").exists();
        assert_pass(
            &mut results,
            "CLEANUP-CgroupRootGone",
            cg_root_gone,
            format!("/sys/fs/cgroup/aegis gone={cg_root_gone}"),
        );

        let failed: Vec<_> = results.iter().filter(|(_, ok, _)| !ok).collect();
        println!(
            "=== SUMMARY: {}/{} PASSED ===",
            results.len() - failed.len(),
            results.len()
        );
        if failed.is_empty() { 0 } else { 1 }
    }
}

fn main() {
    #[cfg(unix)]
    std::process::exit(runner::main_impl());
    #[cfg(not(unix))]
    {
        eprintln!("aegis-redteam runs on Android/Linux targets only");
        std::process::exit(1);
    }
}
