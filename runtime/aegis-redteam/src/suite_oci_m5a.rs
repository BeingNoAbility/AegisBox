//! M5a (v1.2.0) red-team suite:
//! - Test 7: Non-root (`200_308_000`) `smoltcp` `aegis0` TUN transparent TCP/UDP/anti-SSRF/mutual-auth
//! - Test 8: Opt-In Pod Shared NetNS + Sibling DNS + Command & TCP HEALTHCHECK + Opt-In `oci-ctl` CLI

#![cfg(unix)]

use crate::harness::RedTeamCtx;
use aegis_proto::{
    oci_uid_block_for_instance, ControlRequest, ControlResponse, ExecResult, InstanceState,
    OciHealthCheckSpec, OciHealthStatus, OciNetworkMode, OciRestartPolicy, OciRunSpec,
    PowerProfile, SudoPolicy, AID_INET_GID,
};
use std::fs;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixListener;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

pub fn run(ctx: &mut RedTeamCtx) {
    ctx.ensure_oci_fixture();
    run_test7_smoltcp_tun0(ctx);
    run_test8_pod_healthcheck_and_oci_ctl(ctx);
}

fn run_test7_smoltcp_tun0(ctx: &mut RedTeamCtx) {
    let shell_bin = ctx.shell_bin.clone();
    let work_dir = ctx.work_dir.clone();
    let oci_img1 = ctx.oci_fixture.as_ref().unwrap().oci_img1.clone();

    let app_run_dir = format!("{}/cache/run", ctx.app_data_dir);
    let _ = fs::create_dir_all(&app_run_dir);
    let relay_sock = format!("{app_run_dir}/rt_net_relay.sock");
    let _ = fs::remove_file(&relay_sock);
    let relay_listener = UnixListener::bind(&relay_sock).expect("bind rt_net_relay.sock");
    let _ = fs::set_permissions(&relay_sock, fs::Permissions::from_mode(0o600));
    let _ = relay_listener.set_nonblocking(true);
    let relay_tok = "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff";

    let r_bad_relay = ctx
        .client
        .rpc(&ControlRequest::UpdateNetRelay {
            sock_path: Some("/data/local/tmp/evil_relay.sock".into()),
            token: Some(relay_tok.into()),
        })
        .expect("bad net relay path");
    let bad_relay_rejected = matches!(r_bad_relay, ControlResponse::Err { .. });

    let relay_stop = Arc::new(AtomicBool::new(false));
    let relay_stop_bg = Arc::clone(&relay_stop);
    let relay_tok_s = relay_tok.to_string();

    let relay_thread = thread::spawn(move || {
        while !relay_stop_bg.load(Ordering::Relaxed) {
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
                                    let mut resp = Vec::with_capacity(16 + 16384);
                                    resp.extend_from_slice(b"REPLY_TUN_TCP_OK");
                                    resp.resize(16 + 16384, b'Z');
                                    let _ = s.write_all(&resp);
                                    let _ = s.flush();
                                    let _ = s.shutdown(std::net::Shutdown::Write);
                                }
                            }
                        } else if dst_ip == [198, 51, 100, 77] && op == 0x01 && dst_port == 8082 {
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
    let mut p103 = ctx.oci_params(
        103,
        "oci-m5a-tun",
        &oci_img1,
        &ct103_dir,
        OciRunSpec {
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
        },
    );
    p103.power_profile = PowerProfile::Server;
    p103.net_relay_sock_path = Some(relay_sock.clone());
    p103.net_relay_token = Some(relay_tok.to_string());
    let s_tun = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p103))
        .expect("start oci 103 tun");

    let (tun_reported, leader_103) = match &s_tun {
        ControlResponse::Ok { instances: Some(v), .. } => {
            let i = v.first();
            (
                i.map(|x| x.oci_tun_active).unwrap_or(false),
                i.and_then(|x| x.leader_pid),
            )
        }
        _ => (false, None),
    };

    let r_no_proxy = ctx
        .client
        .exec(
            103,
            true,
            &shell_bin,
            "test -z \"$HTTP_PROXY\" && echo NO_PROXY_OK || echo PROXY=$HTTP_PROXY",
        )
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });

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
                        let t_ssrf = Instant::now();
                        if let Err(e) = TcpStream::connect_timeout(
                            &"169.254.169.254:80".parse().unwrap(),
                            Duration::from_secs(2),
                        ) {
                            ssrf_ok = e.kind() == std::io::ErrorKind::ConnectionRefused
                                && t_ssrf.elapsed() < Duration::from_secs(1);
                        }
                        let t_bt = Instant::now();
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

    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 103 });
    let _ = ctx.client.rpc(&ControlRequest::UpdateNetRelay {
        sock_path: None,
        token: None,
    });
    relay_stop.store(true, Ordering::SeqCst);
    let _ = relay_thread.join();
    let _ = fs::remove_file(&relay_sock);

    let probe_tun = ctx.probe.has_netns_tun;
    ctx.record(
        "M5a-SmoltcpTun0TransparentTcpUdpAndSsrf",
        probe_tun
            && bad_relay_rejected
            && tun_reported
            && r_no_proxy.stdout.contains("NO_PROXY_OK")
            && tun_uid_drop_ok
            && tun_tcp_ok
            && tun_udp_ok
            && tun_ssrf_rst_ok
            && tun_bad_tok_rst_ok,
        format!(
            "probe_tun={probe_tun} bad_relay_blk={bad_relay_rejected} tun_active={tun_reported} no_proxy={} nonroot_uid_drop={tun_uid_drop_ok} raw_tcp_halfclose={tun_tcp_ok} raw_udp={tun_udp_ok} ssrf_rst={tun_ssrf_rst_ok} bad_tok_rst={tun_bad_tok_rst_ok}",
            r_no_proxy.stdout.trim()
        ),
    );
}

fn run_test8_pod_healthcheck_and_oci_ctl(ctx: &mut RedTeamCtx) {
    let shell_bin = ctx.shell_bin.clone();
    let work_dir = ctx.work_dir.clone();
    let img1 = ctx.img1.clone();
    let oci_img1 = ctx.oci_fixture.as_ref().unwrap().oci_img1.clone();

    let pod_id = "pod_m5a_rt".to_string();
    let r_pod = ctx
        .client
        .rpc(&ControlRequest::CreatePod {
            pod_id: pod_id.clone(),
            name: "M5a RedTeam Pod".into(),
            net_relay_sock_path: None,
            net_relay_token: None,
            proxy_url: None,
            app_dns_port: None,
        })
        .expect("create_pod rpc");
    let r_pods = ctx.client.rpc(&ControlRequest::ListPods).expect("list_pods rpc");
    let pod_listed = match &r_pods {
        ControlResponse::Ok { pods: Some(ps), .. } => ps.iter().any(|p| p.pod_id == pod_id),
        _ => false,
    };

    let ct104_dir = format!("{work_dir}/ct_104");
    let ct105_dir = format!("{work_dir}/ct_105");
    let _ = fs::create_dir_all(&ct104_dir);
    let _ = fs::create_dir_all(&ct105_dir);

    let oci_img2 = format!("{}/oci_105.img", ctx.vault_img_dir);
    fs::copy(&oci_img1, &oci_img2).expect("copy oci_img1 -> oci_105.img");

    let mut p104 = ctx.oci_params(
        104,
        "pod-backend",
        &oci_img1,
        &ct104_dir,
        OciRunSpec {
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
        },
    );
    p104.power_profile = PowerProfile::Server;
    let s_pod_a = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p104))
        .expect("start pod backend 104");

    let mut p105 = ctx.oci_params(
        105,
        "pod-frontend",
        &oci_img2,
        &ct105_dir,
        OciRunSpec {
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
        },
    );
    p105.power_profile = PowerProfile::Server;
    let s_pod_b = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p105))
        .expect("start pod frontend 105");

    let leader_104 = match &s_pod_a {
        ControlResponse::Ok { instances: Some(v), .. } => v.first().and_then(|i| i.leader_pid),
        _ => None,
    };
    let leader_105 = match &s_pod_b {
        ControlResponse::Ok { instances: Some(v), .. } => v.first().and_then(|i| i.leader_pid),
        _ => None,
    };

    let same_netns = match (leader_104, leader_105) {
        (Some(p4), Some(p5)) => {
            let n4 = fs::read_link(format!("/proc/{p4}/ns/net")).ok();
            let n5 = fs::read_link(format!("/proc/{p5}/ns/net")).ok();
            n4.is_some() && n4 == n5
        }
        _ => false,
    };
    let r_mnt_sep = ctx
        .client
        .exec(
            105,
            true,
            &shell_bin,
            "test ! -e /tmp/only_in_104 && echo MNT_ISOLATED || echo MNT_LEAK",
        )
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });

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
                    if let Ok(listener) = TcpListener::bind("127.0.0.1:18099") {
                        let _ = listener.set_nonblocking(true);
                        let deadline = Instant::now() + Duration::from_secs(12);
                        while Instant::now() < deadline {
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

    let mut became_healthy = false;
    let mut tcp_hc_healthy = false;
    for _ in 0..18 {
        thread::sleep(Duration::from_millis(500));
        if let Ok(ControlResponse::Ok { instances: Some(v), .. }) =
            ctx.client.rpc(&ControlRequest::ListInstances)
        {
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

    let _ = ctx.client.exec(104, true, &shell_bin, "rm -f /tmp/healthy");
    let mut became_unhealthy_still_running = false;
    for _ in 0..26 {
        thread::sleep(Duration::from_millis(500));
        if let Ok(ControlResponse::Ok { instances: Some(v), .. }) =
            ctx.client.rpc(&ControlRequest::ListInstances)
        {
            if v.iter().any(|i| {
                i.id == 104
                    && i.state == InstanceState::Running
                    && i.oci_health_status == Some(OciHealthStatus::Unhealthy)
                    && i.oci_health_failing_streak >= 2
            }) {
                became_unhealthy_still_running = true;
                break;
            }
        }
    }

    // Opt-In oci-ctl.sock: OFF by default on desktop #3, then ON with token!
    let ct3_dir = format!("{work_dir}/ct_3");
    let _ = fs::create_dir_all(&ct3_dir);
    let mut p3_off = ctx.desktop_params(3, "desktop-oci-ctl-off", &img1, &ct3_dir);
    p3_off.memory_limit_mb = Some(256);
    p3_off.sudo_policy = SudoPolicy::Disabled;
    let _ = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p3_off))
        .expect("start desktop 3 off");
    let r_ctl_off = ctx
        .client
        .exec(
            3,
            false,
            &shell_bin,
            "test ! -e /run/aegis/host/oci-ctl.sock && test ! -e /run/aegis/bin/aegis-oci && echo CTL_OFF_OK",
        )
        .unwrap_or(ExecResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: String::new(),
        });
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 3 });

    let ctl_tok = "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899";
    let mut p3_on = ctx.desktop_params(3, "desktop-oci-ctl-on", &img1, &ct3_dir);
    p3_on.memory_limit_mb = Some(256);
    p3_on.sudo_policy = SudoPolicy::Disabled;
    p3_on.enable_oci_ctl = true;
    p3_on.oci_ctl_token = Some(ctl_tok.into());
    let _ = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p3_on))
        .expect("start desktop 3 on");

    let r_ctl_ps = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci ps")
        .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
    let r_ctl_insp = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci inspect 104")
        .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
    let r_ctl_health = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci health 104")
        .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
    let r_ctl_logs = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci logs 104 --tail 20")
        .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
    let r_ctl_badtok = ctx
        .client
        .exec(3, false, &shell_bin, "AEGIS_OCI_CTL_TOKEN=wrongtoken /run/aegis/bin/aegis-oci ps")
        .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });
    let r_ctl_desktop_insp = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci inspect 3")
        .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });
    let r_ctl_desktop_stop = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci stop 3")
        .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });

    let log105_path = format!("{ct105_dir}/oci.log");
    let _ = fs::remove_file(&log105_path);
    let _ = std::os::unix::fs::symlink("/proc/version", &log105_path);
    let r_ctl_log_sym = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci logs 105 --tail 5")
        .unwrap_or(ExecResult { exit_code: 0, stdout: String::new(), stderr: String::new() });
    let _ = fs::remove_file(&log105_path);

    let r_ctl_restart104 = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci restart 104")
        .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });
    let restarted_104_running = match ctx.client.rpc(&ControlRequest::ListInstances) {
        Ok(ControlResponse::Ok { instances: Some(v), .. }) => v
            .iter()
            .any(|i| i.id == 104 && i.state == InstanceState::Running),
        _ => false,
    };
    let r_ctl_stop105 = ctx
        .client
        .exec(3, false, &shell_bin, "/run/aegis/bin/aegis-oci stop 105")
        .unwrap_or(ExecResult { exit_code: -1, stdout: String::new(), stderr: String::new() });

    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 3 });
    let r_stop_pod = ctx
        .client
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

    ctx.record(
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
