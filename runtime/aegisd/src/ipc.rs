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

use crate::backup::{export_abox_backup, import_abox_backup, validate_confined_vault_image_path};
use crate::container::{zeroize_start_params, ContainerRuntime};
use crate::dns_fwd::DnsForwarder;
use crate::oci::{
    apply_oci_layers_into_image, format_volume_image, validate_confined_volume_image_path,
};
use crate::storage::{
    commit_overlay_delta, extract_rootfs_into_image, format_ext4_image_with_opts,
    prepare_overlay_delta,
};
use crate::unix_util::{constant_time_eq, verify_peer_uid, zeroize_string};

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
                let auth_req = ControlRequest::Auth { token: auth_token.to_string() };
                let Ok(auth_msg) = serde_json::to_string(&auth_req) else {
                    thread::sleep(Duration::from_millis(250));
                    continue;
                };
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

fn ok_msg(message: impl Into<String>) -> ControlResponse {
    ControlResponse::Ok {
        message: message.into(),
        probe: None,
        instances: None,
        exec: None,
        backup_manifest: None,
        pods: None,
        storage_result: None,
        exchange_files: None,
        exchange_export: None,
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
                let req_res: Result<ControlRequest, _> = serde_json::from_str(trimmed);
                // Zeroize raw JSON line immediately (may contain Keystore OCI secret `-e` values!)
                zeroize_string(&mut line);
                let req: ControlRequest = match req_res {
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
                            let _ = send_resp(&mut writer, &ok_msg("authenticated"));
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
        ControlRequest::Auth { .. } => ok_msg("already authenticated"),
        ControlRequest::Ping => ok_msg("pong"),
        ControlRequest::Probe => ControlResponse::Ok {
            message: "ok".into(),
            probe: Some(runtime.fresh_probe_report()),
            instances: None,
            exec: None,
            backup_manifest: None,
            pods: None,
            storage_result: None,
            exchange_files: None,
            exchange_export: None,
        },
        ControlRequest::ListInstances => ControlResponse::Ok {
            message: "ok".into(),
            probe: None,
            instances: Some(runtime.list_instances()),
            exec: None,
            backup_manifest: None,
            pods: None,
            storage_result: None,
            exchange_files: None,
            exchange_export: None,
        },
        ControlRequest::UpdateDnsPort { port } => {
            if let Some(d) = dns {
                d.update_app_port(port);
            }
            runtime
                .dns_app_port
                .store(port, std::sync::atomic::Ordering::SeqCst);
            ok_msg(format!("dns port updated to {port}"))
        }
        ControlRequest::FormatExt4 {
            image_path,
            label,
            reserved_blocks_pct,
        } => {
            let canon = match validate_confined_vault_image_path(&runtime.app_data_dir, &image_path) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    return ControlResponse::Err {
                        code: "FORMAT_ERR".into(),
                        message: e,
                    };
                }
            };
            if runtime.is_image_in_use(&canon) {
                return ControlResponse::Err {
                    code: "FORMAT_ERR".into(),
                    message: "cannot format an image currently mounted by a running instance".into(),
                };
            }
            match format_ext4_image_with_opts(&canon, &label, reserved_blocks_pct) {
                Ok(()) => ok_msg("formatted ext4 -b 4096"),
                Err(e) => ControlResponse::Err {
                    code: "FORMAT_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::ResizeImage {
            target,
            new_size_gb,
        } => match runtime.resize_image_target(&target, new_size_gb) {
            Ok(res) => ControlResponse::Ok {
                message: format!("resized to {new_size_gb} GiB"),
                probe: None,
                instances: None,
                exec: None,
                backup_manifest: None,
                pods: None,
                storage_result: Some(res),
                exchange_files: None,
                exchange_export: None,
            },
            Err(e) => ControlResponse::Err {
                code: "RESIZE_ERR".into(),
                message: e,
            },
        },
        ControlRequest::TrimImage { target } => match runtime.trim_offline_target(&target) {
            Ok(res) => ControlResponse::Ok {
                message: format!("reclaimed {} bytes", res.reclaimed_bytes),
                probe: None,
                instances: None,
                exec: None,
                backup_manifest: None,
                pods: None,
                storage_result: Some(res),
                exchange_files: None,
                exchange_export: None,
            },
            Err(e) => ControlResponse::Err {
                code: "TRIM_ERR".into(),
                message: e,
            },
        },
        ControlRequest::ExtractRootfs {
            image_path,
            tar_path,
            inst_id,
            username,
        } => {
            let canon = match validate_confined_vault_image_path(&runtime.app_data_dir, &image_path) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    return ControlResponse::Err {
                        code: "EXTRACT_ERR".into(),
                        message: e,
                    };
                }
            };
            if runtime.is_image_in_use(&canon) {
                return ControlResponse::Err {
                    code: "EXTRACT_ERR".into(),
                    message: "cannot extract into an image currently mounted by a running instance".into(),
                };
            }
            match extract_rootfs_into_image(&canon, &tar_path, inst_id, &username) {
                Ok(()) => ok_msg("extracted rootfs"),
                Err(e) => ControlResponse::Err {
                    code: "EXTRACT_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::StartInstance(mut params) => {
            if let Some(port) = params.app_dns_port {
                if let Some(d) = dns {
                    d.update_app_port(port);
                }
                runtime
                    .dns_app_port
                    .store(port, std::sync::atomic::Ordering::SeqCst);
            }
            match runtime.validate_helper_bin_dir(&params.helper_bin_dir) {
                Ok(canon_dir) => {
                    params.helper_bin_dir = canon_dir.to_string_lossy().into_owned();
                }
                Err(e) => {
                    zeroize_start_params(&mut params);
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
                    backup_manifest: None,
                    pods: None,
                    storage_result: None,
                    exchange_files: None,
                    exchange_export: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "START_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::StopInstance { id } => match runtime.stop_instance_with_trim(id, 2500, true) {
            Ok(()) => ok_msg("stopped"),
            Err(e) => ControlResponse::Err {
                code: "STOP_ERR".into(),
                message: e,
            },
        },
        ControlRequest::FreezeInstance { id } => match runtime.freeze_instance(id) {
            Ok(()) => ok_msg("frozen"),
            Err(e) => ControlResponse::Err {
                code: "FREEZE_ERR".into(),
                message: e,
            },
        },
        ControlRequest::ThawInstance { id } => match runtime.thaw_instance(id) {
            Ok(()) => ok_msg("thawed"),
            Err(e) => ControlResponse::Err {
                code: if e.starts_with("STORAGE_GUARD_LOW_SPACE") {
                    "STORAGE_GUARD_LOW_SPACE".into()
                } else {
                    "THAW_ERR".into()
                },
                message: e,
            },
        },
        ControlRequest::TrimInstance { id } => match runtime.trim_instance(id) {
            Ok(res) => ControlResponse::Ok {
                message: format!("reclaimed {} bytes", res.reclaimed_bytes),
                probe: None,
                instances: None,
                exec: None,
                backup_manifest: None,
                pods: None,
                storage_result: Some(res),
                exchange_files: None,
                exchange_export: None,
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
                backup_manifest: None,
                pods: None,
                storage_result: None,
                exchange_files: None,
                exchange_export: None,
            },
            Err(e) => ControlResponse::Err {
                code: "EXEC_ERR".into(),
                message: e,
            },
        },
        ControlRequest::ExecStream {
            id,
            lane_b,
            argv,
            cwd,
            stream_socket_path,
            token,
            exclusive,
        } => match runtime.exec_stream(
            id,
            lane_b,
            argv,
            cwd,
            stream_socket_path,
            token,
            exclusive,
        ) {
            Ok(()) => ok_msg("exec stream started"),
            Err(e) => ControlResponse::Err {
                code: if e.starts_with("TASK_BUSY") {
                    "TASK_BUSY".into()
                } else {
                    "EXEC_STREAM_ERR".into()
                },
                message: e,
            },
        },
        ControlRequest::RefreshXlorieXkb { id } => match runtime.refresh_xlorie_xkb(id) {
            Ok(restarted) => ok_msg(if restarted {
                "xlorie_xkb_restarted"
            } else {
                "xlorie_xkb_unchanged"
            }),
            Err(e) => ControlResponse::Err {
                code: "XLORIE_XKB_ERR".into(),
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
            Ok(()) => ok_msg("pty attached"),
            Err(e) => ControlResponse::Err {
                code: "PTY_ERR".into(),
                message: e,
            },
        },
        ControlRequest::CreateCheckpoint { delta_path, label } => {
            let canon = match validate_confined_vault_image_path(&runtime.app_data_dir, &delta_path) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    return ControlResponse::Err {
                        code: "CHECKPOINT_ERR".into(),
                        message: e,
                    };
                }
            };
            if runtime.is_image_in_use(&canon) {
                return ControlResponse::Err {
                    code: "CHECKPOINT_ERR".into(),
                    message: "cannot initialize checkpoint over an actively mounted delta image".into(),
                };
            }
            match prepare_overlay_delta(&canon, &label) {
                Ok(()) => ok_msg("checkpoint delta.img initialized"),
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
            let canon_img = match validate_confined_vault_image_path(&runtime.app_data_dir, &image_path) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    return ControlResponse::Err {
                        code: "COMMIT_ERR".into(),
                        message: e,
                    };
                }
            };
            let canon_delta = match validate_confined_vault_image_path(&runtime.app_data_dir, &delta_path) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    return ControlResponse::Err {
                        code: "COMMIT_ERR".into(),
                        message: e,
                    };
                }
            };
            if runtime.is_running(id) {
                let _ = runtime.stop_instance(id, 2500);
            }
            if runtime.is_image_in_use(&canon_img) || runtime.is_image_in_use(&canon_delta) {
                return ControlResponse::Err {
                    code: "COMMIT_ERR".into(),
                    message: "cannot commit checkpoint while base or delta image is still mounted".into(),
                };
            }
            match commit_overlay_delta(&canon_img, &canon_delta) {
                Ok(()) => ok_msg("checkpoint committed cleanly to base.img"),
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
            Ok(guest_path) => ok_msg(format!("copied to {guest_path}")),
            Err(e) => ControlResponse::Err {
                code: "EXCHANGE_ERR".into(),
                message: e,
            },
        },
        ControlRequest::ListExchangeFiles { id } => match runtime.list_exchange_files(id) {
            Ok(files) => ControlResponse::Ok {
                message: format!("listed {} exchange files", files.len()),
                probe: None,
                instances: None,
                exec: None,
                backup_manifest: None,
                pods: None,
                storage_result: None,
                exchange_files: Some(files),
                exchange_export: None,
            },
            Err(e) => ControlResponse::Err {
                code: if e.starts_with("INSTANCE_FROZEN") {
                    "INSTANCE_FROZEN".into()
                } else {
                    "EXCHANGE_ERR".into()
                },
                message: e,
            },
        },
        ControlRequest::ExportExchangeFile {
            id,
            guest_filename,
            export_sock_path,
            token,
        } => match runtime.export_exchange_file(id, &guest_filename, &export_sock_path, token) {
            Ok(res) => ControlResponse::Ok {
                message: format!("exported {} ({} bytes)", res.guest_filename, res.bytes_exported),
                probe: None,
                instances: None,
                exec: None,
                backup_manifest: None,
                pods: None,
                storage_result: None,
                exchange_files: None,
                exchange_export: Some(res),
            },
            Err(e) => ControlResponse::Err {
                code: if e.starts_with("INSTANCE_FROZEN") {
                    "INSTANCE_FROZEN".into()
                } else {
                    "EXCHANGE_ERR".into()
                },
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
            dpi,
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
                dpi,
            ) {
                Ok(pid) => ok_msg(format!("presenter started (pid={pid})")),
                Err(e) => ControlResponse::Err {
                    code: "PRESENTER_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::StopPresenter { id } => match runtime.stop_presenter(id) {
            Ok(()) => ok_msg("presenter stopped"),
            Err(e) => ControlResponse::Err {
                code: "PRESENTER_ERR".into(),
                message: e,
            },
        },
        ControlRequest::UpdateProxyUrl { id, proxy_url } => {
            match runtime.update_proxy_url(id, proxy_url) {
                Ok(()) => ok_msg("proxy updated"),
                Err(e) => ControlResponse::Err {
                    code: "PROXY_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::UpdateInstanceLocale { id, locale } => match runtime.update_instance_locale(id, locale) {
            Ok(()) => ok_msg("locale updated"),
            Err(e) => ControlResponse::Err { code: "LOCALE_ERR".into(), message: e },
        },
        ControlRequest::SetPowerProfile { id, profile } => {
            match runtime.set_power_profile(id, profile) {
                Ok(()) => ok_msg(format!("power profile set to {profile:?}")),
                Err(e) => ControlResponse::Err {
                    code: "POWER_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::ExportBackup {
            id,
            image_path,
            backup_sock_path,
            token,
            name,
            distro,
            size_gb,
            gpu_mode,
            sudo_policy,
        } => {
            if runtime.is_running(id) || runtime.is_image_in_use(&image_path) {
                return ControlResponse::Err {
                    code: "BACKUP_ERR".into(),
                    message: format!("instance {id} / image must be stopped before .abox backup export"),
                };
            }
            match export_abox_backup(
                &runtime.app_data_dir,
                runtime.expected_app_uid,
                &runtime.probe.arch,
                runtime.probe.page_size,
                &image_path,
                &backup_sock_path,
                &token,
                &name,
                &distro,
                size_gb,
                gpu_mode,
                sudo_policy,
            ) {
                Ok(manifest) => ControlResponse::Ok {
                    message: format!(
                        "exported .abox backup (sha256={}...)",
                        &manifest.rootfs_sha256[..manifest.rootfs_sha256.len().min(12)]
                    ),
                    probe: None,
                    instances: None,
                    exec: None,
                    backup_manifest: Some(manifest),
                    pods: None,
                    storage_result: None,
                    exchange_files: None,
                    exchange_export: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "BACKUP_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::ImportBackup {
            image_path,
            backup_sock_path,
            token,
        } => {
            if runtime.is_image_in_use(&image_path) {
                return ControlResponse::Err {
                    code: "BACKUP_ERR".into(),
                    message: "cannot import .abox over an actively mounted instance image".into(),
                };
            }
            match import_abox_backup(
                &runtime.app_data_dir,
                runtime.expected_app_uid,
                &runtime.probe.arch,
                &image_path,
                &backup_sock_path,
                &token,
            ) {
                Ok(manifest) => ControlResponse::Ok {
                    message: format!("imported .abox backup '{}'", manifest.name),
                    probe: None,
                    instances: None,
                    exec: None,
                    backup_manifest: Some(manifest),
                    pods: None,
                    storage_result: None,
                    exchange_files: None,
                    exchange_export: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "BACKUP_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::ApplyOciLayers {
            image_path,
            layers,
            inst_id: _,
            oci_uid_base,
        } => {
            let canon = match validate_confined_vault_image_path(&runtime.app_data_dir, &image_path) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    return ControlResponse::Err {
                        code: "OCI_APPLY_ERR".into(),
                        message: e,
                    };
                }
            };
            if runtime.is_image_in_use(&canon) {
                return ControlResponse::Err {
                    code: "OCI_APPLY_ERR".into(),
                    message: "cannot apply OCI layers onto an image currently mounted by a running instance".into(),
                };
            }
            match apply_oci_layers_into_image(&runtime.app_data_dir, &canon, &layers, oci_uid_base) {
                Ok(()) => ok_msg(format!("applied {} OCI layers cleanly", layers.len())),
                Err(e) => ControlResponse::Err {
                    code: "OCI_APPLY_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::FormatVolume {
            volume_name,
            volume_image_path,
        } => {
            let canon = match validate_confined_volume_image_path(
                &runtime.app_data_dir,
                &volume_image_path,
            ) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    return ControlResponse::Err {
                        code: "VOLUME_ERR".into(),
                        message: e,
                    };
                }
            };
            if runtime.is_volume_in_use(&canon) {
                return ControlResponse::Err {
                    code: "VOLUME_BUSY".into(),
                    message: format!("volume '{volume_name}' is currently mounted by a running container"),
                };
            }
            match format_volume_image(&canon, &volume_name) {
                Ok(()) => ok_msg(format!("formatted named volume '{volume_name}' (ext4 -b 4096)")),
                Err(e) => ControlResponse::Err {
                    code: "VOLUME_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::CreatePod {
            pod_id,
            name,
            net_relay_sock_path,
            mut net_relay_token,
            mut proxy_url,
            app_dns_port,
        } => {
            if let Some(port) = app_dns_port {
                if port > 0 {
                    if let Some(d) = dns {
                        d.update_app_port(port);
                    }
                    runtime
                        .dns_app_port
                        .store(port, std::sync::atomic::Ordering::SeqCst);
                }
            }
            let res = runtime.create_pod(
                pod_id,
                name,
                net_relay_sock_path,
                net_relay_token.clone(),
                proxy_url.clone(),
                app_dns_port,
            );
            if let Some(ref mut t) = net_relay_token {
                zeroize_string(t);
            }
            if let Some(ref mut p) = proxy_url {
                zeroize_string(p);
            }
            match res {
                Ok(pod) => ControlResponse::Ok {
                    message: format!("pod '{}' created", pod.pod_id),
                    probe: None,
                    instances: None,
                    exec: None,
                    backup_manifest: None,
                    pods: Some(vec![pod]),
                    storage_result: None,
                    exchange_files: None,
                    exchange_export: None,
                },
                Err(e) => ControlResponse::Err {
                    code: "POD_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::StopPod { pod_id } => match runtime.stop_pod(&pod_id) {
            Ok(()) => ok_msg(format!("pod '{pod_id}' stopped")),
            Err(e) => ControlResponse::Err {
                code: "POD_ERR".into(),
                message: e,
            },
        },
        ControlRequest::ListPods => ControlResponse::Ok {
            message: "ok".into(),
            probe: None,
            instances: None,
            exec: None,
            backup_manifest: None,
            pods: Some(runtime.list_pods()),
            storage_result: None,
            exchange_files: None,
            exchange_export: None,
        },
        ControlRequest::UpdateNetRelay {
            sock_path,
            mut token,
        } => {
            let res = runtime.update_net_relay(sock_path, token.clone());
            if let Some(ref mut t) = token {
                zeroize_string(t);
            }
            match res {
                Ok(()) => ok_msg("net relay updated"),
                Err(e) => ControlResponse::Err {
                    code: "NET_RELAY_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::UpdateVpnProxyBridge {
            sock_path,
            mut token,
        } => {
            let res = runtime.update_vpn_proxy_bridge(sock_path, token.clone());
            if let Some(ref mut t) = token {
                zeroize_string(t);
            }
            match res {
                Ok(()) => ok_msg("vpn proxy bridge updated"),
                Err(e) => ControlResponse::Err {
                    code: "VPN_BRIDGE_ERR".into(),
                    message: e,
                },
            }
        }
        ControlRequest::ShutdownDaemon => {
            runtime.stop_all(2500);
            runtime.cgroups.cleanup_all_root_slices();
            shutdown.store(true, Ordering::SeqCst);
            ok_msg("daemon shutting down cleanly")
        }
    }
}

fn send_resp(writer: &mut UnixStream, resp: &ControlResponse) -> std::io::Result<()> {
    let mut s = serde_json::to_string(resp).unwrap_or_else(|_| "{\"status\":\"err\"}".into());
    s.push('\n');
    writer.write_all(s.as_bytes())
}
