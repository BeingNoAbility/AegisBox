//! Reverse-Connect Control IPC (SELinux Enforcing Zero-AVC architecture).
//! - Unprivileged Android App (u:r:untrusted_app) creates & listens on `/data/user/0/<pkg>/cache/run/ctrl.sock`.
//! - Privileged aegisd (u:r:ksu:s0 / u:r:su:s0) connects INWARD, verifies SO_PEERCRED == expected_app_uid,
//!   authenticates with 256-bit shared token, and serves ControlRequest JSON lines.
//! - If App is killed by OEM or restarted during APK upgrade (`adb install -r`), containers stay alive
//!   and aegisd seamlessly reconnects as soon as App re-binds ctrl.sock!

use aegis_proto::{ControlRequest, ControlResponse};
use std::io::{BufRead, BufReader, Write};
use std::os::unix::io::AsRawFd;
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::container::{verify_peer_uid, ContainerRuntime};
use crate::dns_fwd::DnsForwarder;
use crate::storage::{
    commit_overlay_delta, extract_rootfs_into_image, format_ext4_image, prepare_overlay_delta,
};

pub fn run_reverse_connect_loop(
    ctrl_sock_path: &str,
    expected_app_uid: u32,
    auth_token: &str,
    runtime: Arc<ContainerRuntime>,
    dns: Option<Arc<DnsForwarder>>,
    shutdown: Arc<AtomicBool>,
) {
    while !shutdown.load(Ordering::Relaxed) {
        match UnixStream::connect(ctrl_sock_path) {
            Ok(mut stream) => {
                if let Err(e) = verify_peer_uid(stream.as_raw_fd(), expected_app_uid) {
                    eprintln!("[aegisd] control socket SO_PEERCRED mismatch: {e}");
                    thread::sleep(Duration::from_millis(500));
                    continue;
                }
                let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

                // Authenticate daemon -> App with 256-bit token
                let auth_msg = serde_json::to_string(&ControlRequest::Auth {
                    token: auth_token.to_string(),
                })
                .unwrap();
                if stream.write_all(format!("{auth_msg}\n").as_bytes()).is_err() {
                    thread::sleep(Duration::from_millis(250));
                    continue;
                }

                // Serve commands until App closes/restarts or ShutdownDaemon requested
                serve_connection(stream, auth_token, &runtime, &dns, &shutdown);
            }
            Err(_) => {
                thread::sleep(Duration::from_millis(300));
            }
        }
    }
}

fn serve_connection(
    mut writer: UnixStream,
    expected_token: &str,
    runtime: &Arc<ContainerRuntime>,
    dns: &Option<Arc<DnsForwarder>>,
    shutdown: &Arc<AtomicBool>,
) {
    let reader_sock = match writer.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = BufReader::new(reader_sock);
    let mut authenticated = false;

    while !shutdown.load(Ordering::Relaxed) {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) => break, // App closed/restarted -> stay alive & reconnect!
            Ok(_) => {
                let trimmed = line.trim();
                if trimmed.is_empty() {
                    continue;
                }
                let req: ControlRequest = match serde_json::from_str(trimmed) {
                    Ok(r) => r,
                    Err(e) => {
                        let _ = send_resp(
                            &mut writer,
                            &ControlResponse::Err {
                                code: "BAD_JSON".into(),
                                message: e.to_string(),
                            },
                        );
                        continue;
                    }
                };

                // Require App -> Daemon token confirmation as first command (mutual auth!)
                if !authenticated {
                    match req {
                        ControlRequest::Auth { token } if constant_time_eq(&token, expected_token) => {
                            authenticated = true;
                            let _ = send_resp(
                                &mut writer,
                                &ControlResponse::Ok {
                                    message: "authenticated".into(),
                                    probe: None,
                                    instances: None,
                                    exec: None,
                                },
                            );
                            continue;
                        }
                        _ => {
                            let _ = send_resp(
                                &mut writer,
                                &ControlResponse::Err {
                                    code: "UNAUTHORIZED".into(),
                                    message: "invalid auth token".into(),
                                },
                            );
                            break;
                        }
                    }
                }

                let resp = handle_request(req, runtime, dns, shutdown);
                if send_resp(&mut writer, &resp).is_err() {
                    break;
                }
            }
            Err(ref e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                continue;
            }
            Err(_) => break,
        }
    }
}

pub fn handle_request(
    req: ControlRequest,
    runtime: &Arc<ContainerRuntime>,
    dns: &Option<Arc<DnsForwarder>>,
    shutdown: &Arc<AtomicBool>,
) -> ControlResponse {
    match req {
        ControlRequest::Auth { .. } => ControlResponse::Ok {
            message: "already authenticated".into(),
            probe: None,
            instances: None,
            exec: None,
        },
        ControlRequest::Ping => ControlResponse::Ok {
            message: "pong".into(),
            probe: None,
            instances: None,
            exec: None,
        },
        ControlRequest::Probe => ControlResponse::Ok {
            message: "ok".into(),
            probe: Some(runtime.probe.clone()),
            instances: None,
            exec: None,
        },
        ControlRequest::ListInstances => ControlResponse::Ok {
            message: "ok".into(),
            probe: None,
            instances: Some(runtime.list_instances()),
            exec: None,
        },
        ControlRequest::UpdateDnsPort { port } => {
            if let Some(d) = dns {
                d.update_app_port(port);
            }
            ControlResponse::Ok {
                message: format!("dns port updated to {port}"),
                probe: None,
                instances: None,
                exec: None,
            }
        }
        ControlRequest::FormatExt4 { image_path, label } => {
            match format_ext4_image(&image_path, &label) {
                Ok(()) => ControlResponse::Ok {
                    message: "formatted ext4 -b 4096".into(),
                    probe: None,
                    instances: None,
                    exec: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "FORMAT_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::ExtractRootfs {
            image_path,
            tar_path,
            inst_id,
            username,
        } => match extract_rootfs_into_image(&image_path, &tar_path, inst_id, &username) {
            Ok(()) => ControlResponse::Ok {
                message: "extracted rootfs".into(),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "EXTRACT_ERR".into(),
                message: e,
            },
        },
        ControlRequest::StartInstance(mut params) => {
            if let Some(port) = params.app_dns_port {
                if let Some(d) = dns {
                    d.update_app_port(port);
                }
            }
            match runtime.validate_helper_bin_dir(&params.helper_bin_dir) {
                Ok(canon_dir) => {
                    params.helper_bin_dir = canon_dir.to_string_lossy().into_owned();
                }
                Err(e) => {
                    return ControlResponse::Err {
                        code: "INVALID_HELPER_DIR".into(),
                        message: e,
                    };
                }
            }
            match runtime.start_instance(params) {
                Ok(summary) => ControlResponse::Ok {
                    message: "started".into(),
                    probe: None,
                    instances: Some(vec![summary]),
                    exec: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "START_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::StopInstance { id } => match runtime.stop_instance(id, 2500) {
            Ok(()) => ControlResponse::Ok {
                message: "stopped".into(),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "STOP_ERR".into(),
                message: e,
            },
        },
        ControlRequest::FreezeInstance { id } => match runtime.freeze_instance(id) {
            Ok(()) => ControlResponse::Ok {
                message: "frozen".into(),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "FREEZE_ERR".into(),
                message: e,
            },
        },
        ControlRequest::ThawInstance { id } => match runtime.thaw_instance(id) {
            Ok(()) => ControlResponse::Ok {
                message: "thawed".into(),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "THAW_ERR".into(),
                message: e,
            },
        },
        ControlRequest::TrimInstance { id } => match runtime.trim_instance(id) {
            Ok(trimmed) => ControlResponse::Ok {
                message: format!("trimmed {trimmed} bytes"),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "TRIM_ERR".into(),
                message: e,
            },
        },
        ControlRequest::ExecCommand {
            id,
            lane_b,
            argv,
            cwd,
        } => match runtime.exec_command(id, lane_b, argv, cwd) {
            Ok(exec) => ControlResponse::Ok {
                message: "executed".into(),
                probe: None,
                instances: None,
                exec: Some(exec),
            },
            Err(e) => ControlResponse::Err {
                code: "EXEC_ERR".into(),
                message: e,
            },
        },
        ControlRequest::OpenPty {
            id,
            pty_socket_path,
            cols,
            rows,
            shell,
        } => match runtime.open_pty(id, pty_socket_path, cols, rows, shell) {
            Ok(()) => ControlResponse::Ok {
                message: "pty attached".into(),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "PTY_ERR".into(),
                message: e,
            },
        },
        ControlRequest::CreateCheckpoint { delta_path, label } => {
            match prepare_overlay_delta(&delta_path, &label) {
                Ok(()) => ControlResponse::Ok {
                    message: "checkpoint delta.img initialized".into(),
                    probe: None,
                    instances: None,
                    exec: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "CHECKPOINT_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::CommitCheckpoint {
            id,
            image_path,
            delta_path,
        } => {
            if runtime.is_running(id) {
                let _ = runtime.stop_instance(id, 2500);
            }
            match commit_overlay_delta(&image_path, &delta_path) {
                Ok(()) => ControlResponse::Ok {
                    message: "checkpoint committed cleanly to base.img".into(),
                    probe: None,
                    instances: None,
                    exec: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "COMMIT_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::CopyExchangeFile {
            id,
            host_src_path,
            guest_filename,
        } => match runtime.copy_exchange_file(id, &host_src_path, &guest_filename) {
            Ok(guest_path) => ControlResponse::Ok {
                message: format!("copied to {guest_path}"),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "EXCHANGE_ERR".into(),
                message: e,
            },
        },
        ControlRequest::LaunchPresenter {
            id,
            display_sock_path,
            presenter_bin,
            width,
            height,
            token,
            test_pattern,
            refresh_hz,
        } => {
            let canon_presenter = match runtime.validate_presenter_bin(&presenter_bin) {
                Ok(p) => p,
                Err(e) => {
                    return ControlResponse::Err {
                        code: "INVALID_PRESENTER_BIN".into(),
                        message: e,
                    };
                }
            };
            match runtime.launch_presenter(
                id,
                &display_sock_path,
                &canon_presenter.to_string_lossy(),
                width,
                height,
                &token,
                test_pattern,
                refresh_hz.unwrap_or(60),
            ) {
            Ok(pid) => ControlResponse::Ok {
                message: format!("presenter started (pid={pid})"),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "PRESENTER_ERR".into(),
                message: e,
            },
            }
        }
        ControlRequest::StopPresenter { id } => match runtime.stop_presenter(id) {
            Ok(()) => ControlResponse::Ok {
                message: "presenter stopped".into(),
                probe: None,
                instances: None,
                exec: None,
            },
            Err(e) => ControlResponse::Err {
                code: "PRESENTER_ERR".into(),
                message: e,
            },
        },
        ControlRequest::UpdateProxyUrl { id, proxy_url } => {
            match runtime.update_proxy_url(id, proxy_url) {
                Ok(()) => ControlResponse::Ok {
                    message: "proxy updated".into(),
                    probe: None,
                    instances: None,
                    exec: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "PROXY_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::ShutdownDaemon => {
            runtime.stop_all(2500);
            runtime.cgroups.cleanup_all_root_slices();
            shutdown.store(true, Ordering::SeqCst);
            ControlResponse::Ok {
                message: "daemon shutting down cleanly".into(),
                probe: None,
                instances: None,
                exec: None,
            }
        }
    }
}

fn send_resp(writer: &mut UnixStream, resp: &ControlResponse) -> std::io::Result<()> {
    let mut s = serde_json::to_string(resp).unwrap_or_else(|_| "{\"status\":\"err\"}".into());
    s.push('\n');
    writer.write_all(s.as_bytes())
}

fn constant_time_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    if ab.len() != bb.len() {
        return false;
    }
    let mut diff: u8 = 0;
    for (&x, &y) in ab.iter().zip(bb.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}
