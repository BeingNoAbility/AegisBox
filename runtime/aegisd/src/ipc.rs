//! Reverse-Connect Control IPC (SELinux Enforcing Zero-AVC architecture).
//! - Unprivileged Android App (u:r:untrusted_app) creates & listens on `/data/user/0/<pkg>/cache/run/ctrl.sock`.
//! - Privileged aegisd (u:r:ksu:s0 / u:r:su:s0) connects INWARD, verifies SO_PEERCRED == expected_app_uid,
//!   authenticates with 256-bit shared token, and serves ControlRequest JSON lines.
//! - If App is killed by OEM or restarted during APK upgrade (`adb install -r`), containers stay alive
//!   and aegisd seamlessly reconnects as soon as App re-binds ctrl.sock!

use aegis_proto::{
    BackupManifest, ControlRequest, ControlResponse, ExchangeExportResult, ExchangeFileEntry,
    ExecResult, ExternalInputStatus, InstanceSummary, PodSummary, ProbeReport, StorageOpResult,
    UsbDetachOutcome, UsbDevicesSnapshot,
};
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
                let auth_req = ControlRequest::Auth {
                    token: auth_token.to_string(),
                };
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
                // Never leave exclusive hardware EVIOCGRAB active after App ctrl.sock disconnect/EOF!
                runtime.external_input.release_all_urgent();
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
        external_input: None,
        usb: None,
        usb_detach: None,
        usb_generation: None,
        usb_eligible_count: None,
    }
}

fn err_resp(code: &str, message: impl Into<String>) -> ControlResponse {
    ControlResponse::Err {
        code: code.into(),
        message: message.into(),
    }
}

fn res_ok_msg(res: Result<(), String>, ok: impl Into<String>, code: &str) -> ControlResponse {
    match res {
        Ok(()) => ok_msg(ok),
        Err(e) => err_resp(code, e),
    }
}

fn ok_probe(probe: ProbeReport) -> ControlResponse {
    let mut r = ok_msg("ok");
    if let ControlResponse::Ok { probe: ref mut p, .. } = r {
        *p = Some(probe);
    }
    r
}

fn ok_instances(msg: impl Into<String>, list: Vec<InstanceSummary>) -> ControlResponse {
    let mut r = ok_msg(msg);
    if let ControlResponse::Ok { instances: ref mut v, .. } = r {
        *v = Some(list);
    }
    r
}

fn ok_storage(msg: impl Into<String>, res: StorageOpResult) -> ControlResponse {
    let mut r = ok_msg(msg);
    if let ControlResponse::Ok { storage_result: ref mut s, .. } = r {
        *s = Some(res);
    }
    r
}

fn ok_exec(exec: ExecResult) -> ControlResponse {
    let mut r = ok_msg("executed");
    if let ControlResponse::Ok { exec: ref mut ex, .. } = r {
        *ex = Some(exec);
    }
    r
}

fn ok_backup(msg: impl Into<String>, manifest: BackupManifest) -> ControlResponse {
    let mut r = ok_msg(msg);
    if let ControlResponse::Ok { backup_manifest: ref mut b, .. } = r {
        *b = Some(manifest);
    }
    r
}

fn ok_pods(msg: impl Into<String>, pods: Vec<PodSummary>) -> ControlResponse {
    let mut r = ok_msg(msg);
    if let ControlResponse::Ok { pods: ref mut p, .. } = r {
        *p = Some(pods);
    }
    r
}

fn ok_exchange_files(files: Vec<ExchangeFileEntry>) -> ControlResponse {
    let mut r = ok_msg(format!("listed {} exchange files", files.len()));
    if let ControlResponse::Ok { exchange_files: ref mut ef, .. } = r {
        *ef = Some(files);
    }
    r
}

fn ok_exchange_export(res: ExchangeExportResult) -> ControlResponse {
    let mut r = ok_msg(format!(
        "exported {} ({} bytes)",
        res.guest_filename, res.bytes_exported
    ));
    if let ControlResponse::Ok { exchange_export: ref mut ee, .. } = r {
        *ee = Some(res);
    }
    r
}

fn ok_external_input(msg: impl Into<String>, status: ExternalInputStatus) -> ControlResponse {
    let mut r = ok_msg(msg);
    if let ControlResponse::Ok { external_input: ref mut ei, .. } = r {
        *ei = Some(status);
    }
    r
}

fn ok_usb(msg: impl Into<String>, snap: UsbDevicesSnapshot) -> ControlResponse {
    let mut r = ok_msg(msg);
    if let ControlResponse::Ok { usb: ref mut u, .. } = r {
        *u = Some(snap);
    }
    r
}

fn ok_usb_detach(msg: impl Into<String>, outcome: UsbDetachOutcome) -> ControlResponse {
    let mut r = ok_msg(msg);
    if let ControlResponse::Ok { usb_detach: ref mut ud, .. } = r {
        *ud = Some(outcome);
    }
    r
}

fn validate_idle_vault_image(
    runtime: &ContainerRuntime,
    image_path: &str,
    busy_msg: &str,
) -> Result<String, String> {
    let canon = validate_confined_vault_image_path(&runtime.app_data_dir, image_path)?
        .to_string_lossy()
        .into_owned();
    if runtime.is_image_in_use(&canon) {
        return Err(busy_msg.into());
    }
    Ok(canon)
}

fn update_dns_port_shared(
    runtime: &ContainerRuntime,
    dns: &Option<Arc<DnsForwarder>>,
    port: u16,
) {
    if let Some(d) = dns {
        d.update_app_port(port);
    }
    runtime.dns_app_port.store(port, Ordering::SeqCst);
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
                        let _ = send_resp(&mut writer, &err_resp("BAD_JSON", e.to_string()));
                        continue;
                    }
                };

                // Require App -> Daemon token confirmation as first command (mutual auth!)
                if !authenticated {
                    match req {
                        ControlRequest::Auth { token }
                            if constant_time_eq(&token, expected_token) =>
                        {
                            authenticated = true;
                            let _ = send_resp(&mut writer, &ok_msg("authenticated"));
                            continue;
                        }
                        _ => {
                            let _ = send_resp(
                                &mut writer,
                                &err_resp("UNAUTHORIZED", "invalid auth token"),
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
        ControlRequest::Probe => ok_probe(runtime.fresh_probe_report()),
        ControlRequest::ListInstances => {
            let (usb_gen, usb_cnt) = runtime.usb.telemetry_signal();
            let mut r = ok_instances("ok", runtime.list_instances());
            if let ControlResponse::Ok {
                usb_generation: ref mut g,
                usb_eligible_count: ref mut c,
                ..
            } = r
            {
                *g = Some(usb_gen);
                *c = Some(usb_cnt);
            }
            r
        }
        ControlRequest::UpdateDnsPort { port } => {
            update_dns_port_shared(runtime, dns, port);
            ok_msg(format!("dns port updated to {port}"))
        }
        ControlRequest::FormatExt4 {
            image_path,
            label,
            reserved_blocks_pct,
        } => match validate_idle_vault_image(
            runtime,
            &image_path,
            "cannot format an image currently mounted by a running instance",
        ) {
            Ok(canon) => res_ok_msg(
                format_ext4_image_with_opts(&canon, &label, reserved_blocks_pct),
                "formatted ext4 -b 4096",
                "FORMAT_ERR",
            ),
            Err(e) => err_resp("FORMAT_ERR", e),
        },
        ControlRequest::ResizeImage {
            target,
            new_size_gb,
        } => match runtime.resize_image_target(&target, new_size_gb) {
            Ok(res) => ok_storage(format!("resized to {new_size_gb} GiB"), res),
            Err(e) => err_resp("RESIZE_ERR", e),
        },
        ControlRequest::TrimImage { target } => match runtime.trim_offline_target(&target) {
            Ok(res) => ok_storage(format!("reclaimed {} bytes", res.reclaimed_bytes), res),
            Err(e) => err_resp("TRIM_ERR", e),
        },
        ControlRequest::ExtractRootfs {
            image_path,
            tar_path,
            inst_id,
            username,
        } => match validate_idle_vault_image(
            runtime,
            &image_path,
            "cannot extract into an image currently mounted by a running instance",
        ) {
            Ok(canon) => res_ok_msg(
                extract_rootfs_into_image(&canon, &tar_path, inst_id, &username),
                "extracted rootfs",
                "EXTRACT_ERR",
            ),
            Err(e) => err_resp("EXTRACT_ERR", e),
        },
        ControlRequest::StartInstance(mut params) => {
            if let Some(port) = params.app_dns_port {
                update_dns_port_shared(runtime, dns, port);
            }
            match runtime.validate_helper_bin_dir(&params.helper_bin_dir) {
                Ok(canon_dir) => {
                    params.helper_bin_dir = canon_dir.to_string_lossy().into_owned();
                }
                Err(e) => {
                    zeroize_start_params(&mut params);
                    return err_resp("INVALID_HELPER_DIR", e);
                }
            }
            match runtime.start_instance(params) {
                Ok(summary) => ok_instances("started", vec![summary]),
                Err(e) => err_resp("START_ERR", e),
            }
        }
        ControlRequest::StopInstance { id } => {
            res_ok_msg(runtime.stop_instance_with_trim(id, 2500, true), "stopped", "STOP_ERR")
        }
        ControlRequest::FreezeInstance { id } => {
            res_ok_msg(runtime.freeze_instance(id), "frozen", "FREEZE_ERR")
        }
        ControlRequest::ThawInstance { id } => match runtime.thaw_instance(id) {
            Ok(()) => ok_msg("thawed"),
            Err(e) => {
                let code = if e.starts_with("STORAGE_GUARD_LOW_SPACE") {
                    "STORAGE_GUARD_LOW_SPACE"
                } else {
                    "THAW_ERR"
                };
                err_resp(code, e)
            }
        },
        ControlRequest::TrimInstance { id } => match runtime.trim_instance(id) {
            Ok(res) => ok_storage(format!("reclaimed {} bytes", res.reclaimed_bytes), res),
            Err(e) => err_resp("TRIM_ERR", e),
        },
        ControlRequest::ExecCommand {
            id,
            lane_b,
            argv,
            cwd,
        } => match runtime.exec_command(id, lane_b, argv, cwd) {
            Ok(exec) => ok_exec(exec),
            Err(e) => err_resp("EXEC_ERR", e),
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
            Err(e) => {
                let code = if e.starts_with("TASK_BUSY") {
                    "TASK_BUSY"
                } else {
                    "EXEC_STREAM_ERR"
                };
                err_resp(code, e)
            }
        },
        ControlRequest::RefreshXlorieXkb { id } => match runtime.refresh_xlorie_xkb(id) {
            Ok(restarted) => ok_msg(if restarted {
                "xlorie_xkb_restarted"
            } else {
                "xlorie_xkb_unchanged"
            }),
            Err(e) => err_resp("XLORIE_XKB_ERR", e),
        },
        ControlRequest::OpenPty {
            id,
            pty_socket_path,
            cols,
            rows,
            shell,
        } => res_ok_msg(
            runtime.open_pty(id, pty_socket_path, cols, rows, shell),
            "pty attached",
            "PTY_ERR",
        ),
        ControlRequest::CreateCheckpoint { delta_path, label } => match validate_idle_vault_image(
            runtime,
            &delta_path,
            "cannot initialize checkpoint over an actively mounted delta image",
        ) {
            Ok(canon) => res_ok_msg(
                prepare_overlay_delta(&canon, &label),
                "checkpoint delta.img initialized",
                "CHECKPOINT_ERR",
            ),
            Err(e) => err_resp("CHECKPOINT_ERR", e),
        },
        ControlRequest::CommitCheckpoint {
            id,
            image_path,
            delta_path,
        } => {
            let canon_img =
                match validate_confined_vault_image_path(&runtime.app_data_dir, &image_path) {
                    Ok(p) => p.to_string_lossy().into_owned(),
                    Err(e) => return err_resp("COMMIT_ERR", e),
                };
            let canon_delta =
                match validate_confined_vault_image_path(&runtime.app_data_dir, &delta_path) {
                    Ok(p) => p.to_string_lossy().into_owned(),
                    Err(e) => return err_resp("COMMIT_ERR", e),
                };
            if runtime.is_running(id) {
                let _ = runtime.stop_instance(id, 2500);
            }
            if runtime.is_image_in_use(&canon_img) || runtime.is_image_in_use(&canon_delta) {
                return err_resp(
                    "COMMIT_ERR",
                    "cannot commit checkpoint while base or delta image is still mounted",
                );
            }
            res_ok_msg(
                commit_overlay_delta(&canon_img, &canon_delta),
                "checkpoint committed cleanly to base.img",
                "COMMIT_ERR",
            )
        }
        ControlRequest::CopyExchangeFile {
            id,
            host_src_path,
            guest_filename,
        } => match runtime.copy_exchange_file(id, &host_src_path, &guest_filename) {
            Ok(guest_path) => ok_msg(format!("copied to {guest_path}")),
            Err(e) => err_resp("EXCHANGE_ERR", e),
        },
        ControlRequest::ListExchangeFiles { id } => match runtime.list_exchange_files(id) {
            Ok(files) => ok_exchange_files(files),
            Err(e) => {
                let code = if e.starts_with("INSTANCE_FROZEN") {
                    "INSTANCE_FROZEN"
                } else {
                    "EXCHANGE_ERR"
                };
                err_resp(code, e)
            }
        },
        ControlRequest::ExportExchangeFile {
            id,
            guest_filename,
            export_sock_path,
            token,
        } => match runtime.export_exchange_file(id, &guest_filename, &export_sock_path, token) {
            Ok(res) => ok_exchange_export(res),
            Err(e) => {
                let code = if e.starts_with("INSTANCE_FROZEN") {
                    "INSTANCE_FROZEN"
                } else {
                    "EXCHANGE_ERR"
                };
                err_resp(code, e)
            }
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
                Err(e) => return err_resp("INVALID_PRESENTER_BIN", e),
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
                Err(e) => err_resp("PRESENTER_ERR", e),
            }
        }
        ControlRequest::StopPresenter { id } => {
            res_ok_msg(runtime.stop_presenter(id), "presenter stopped", "PRESENTER_ERR")
        }
        ControlRequest::UpdateProxyUrl { id, proxy_url } => {
            res_ok_msg(runtime.update_proxy_url(id, proxy_url), "proxy updated", "PROXY_ERR")
        }
        ControlRequest::UpdateInstanceLocale { id, locale } => res_ok_msg(
            runtime.update_instance_locale(id, locale),
            "locale updated",
            "LOCALE_ERR",
        ),
        ControlRequest::SetPowerProfile { id, profile } => res_ok_msg(
            runtime.set_power_profile(id, profile),
            format!("power profile set to {profile:?}"),
            "POWER_ERR",
        ),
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
                return err_resp(
                    "BACKUP_ERR",
                    format!("instance {id} / image must be stopped before .abox backup export"),
                );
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
                Ok(manifest) => {
                    let prefix = &manifest.rootfs_sha256[..manifest.rootfs_sha256.len().min(12)];
                    ok_backup(format!("exported .abox backup (sha256={prefix}...)"), manifest)
                }
                Err(e) => err_resp("BACKUP_ERR", e),
            }
        }
        ControlRequest::ImportBackup {
            image_path,
            backup_sock_path,
            token,
        } => {
            if runtime.is_image_in_use(&image_path) {
                return err_resp(
                    "BACKUP_ERR",
                    "cannot import .abox over an actively mounted instance image",
                );
            }
            match import_abox_backup(
                &runtime.app_data_dir,
                runtime.expected_app_uid,
                &runtime.probe.arch,
                &image_path,
                &backup_sock_path,
                &token,
            ) {
                Ok(manifest) => {
                    let msg = format!("imported .abox backup '{}'", manifest.name);
                    ok_backup(msg, manifest)
                }
                Err(e) => err_resp("BACKUP_ERR", e),
            }
        }
        ControlRequest::ApplyOciLayers {
            image_path,
            layers,
            inst_id: _,
            oci_uid_base,
        } => match validate_idle_vault_image(
            runtime,
            &image_path,
            "cannot apply OCI layers onto an image currently mounted by a running instance",
        ) {
            Ok(canon) => res_ok_msg(
                apply_oci_layers_into_image(&runtime.app_data_dir, &canon, &layers, oci_uid_base),
                format!("applied {} OCI layers cleanly", layers.len()),
                "OCI_APPLY_ERR",
            ),
            Err(e) => err_resp("OCI_APPLY_ERR", e),
        },
        ControlRequest::FormatVolume {
            volume_name,
            volume_image_path,
        } => {
            let canon = match validate_confined_volume_image_path(
                &runtime.app_data_dir,
                &volume_image_path,
            ) {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => return err_resp("VOLUME_ERR", e),
            };
            if runtime.is_volume_in_use(&canon) {
                return err_resp(
                    "VOLUME_BUSY",
                    format!("volume '{volume_name}' is currently mounted by a running container"),
                );
            }
            res_ok_msg(
                format_volume_image(&canon, &volume_name),
                format!("formatted named volume '{volume_name}' (ext4 -b 4096)"),
                "VOLUME_ERR",
            )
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
                    update_dns_port_shared(runtime, dns, port);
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
                Ok(pod) => ok_pods(format!("pod '{}' created", pod.pod_id), vec![pod]),
                Err(e) => err_resp("POD_ERR", e),
            }
        }
        ControlRequest::StopPod { pod_id } => res_ok_msg(
            runtime.stop_pod(&pod_id),
            format!("pod '{pod_id}' stopped"),
            "POD_ERR",
        ),
        ControlRequest::ListPods => ok_pods("ok", runtime.list_pods()),
        ControlRequest::UpdateNetRelay {
            sock_path,
            mut token,
        } => {
            let res = runtime.update_net_relay(sock_path, token.clone());
            if let Some(ref mut t) = token {
                zeroize_string(t);
            }
            res_ok_msg(res, "net relay updated", "NET_RELAY_ERR")
        }
        ControlRequest::UpdateVpnProxyBridge {
            sock_path,
            mut token,
        } => {
            let res = runtime.update_vpn_proxy_bridge(sock_path, token.clone());
            if let Some(ref mut t) = token {
                zeroize_string(t);
            }
            res_ok_msg(res, "vpn proxy bridge updated", "VPN_BRIDGE_ERR")
        }
        ControlRequest::UpdateHostNetworkState {
            has_ipv6,
            network_generation,
            mut system_http_proxy,
        } => {
            let res = runtime.update_host_network_state(
                has_ipv6,
                network_generation,
                system_http_proxy.clone(),
            );
            if let Some(ref mut p) = system_http_proxy {
                zeroize_string(p);
            }
            res_ok_msg(
                res,
                format!("host network state updated (ipv6={has_ipv6}, gen={network_generation})"),
                "NET_STATE_ERR",
            )
        }
        ControlRequest::UpdatePublishedPorts { id, ports } => res_ok_msg(
            runtime.update_published_ports(id, ports),
            format!("published ports updated for instance {id}"),
            "PORT_FWD_ERR",
        ),
        ControlRequest::ListExternalInputDevices => {
            ok_external_input("ok", runtime.external_input.list_status())
        }
        ControlRequest::SetExternalInputGrab {
            instance_id,
            enabled,
            grab_keyboard,
            grab_mouse,
            device_paths,
        } => {
            if !enabled {
                return match runtime.external_input.set_grab(
                    instance_id,
                    "",
                    false,
                    grab_keyboard,
                    grab_mouse,
                    device_paths,
                ) {
                    Ok(st) => ok_external_input("external input released", st),
                    Err(e) => err_resp("EVDEV_ERR", e),
                };
            }
            let Some(evdev_sock) = runtime.evdev_sock_path_for_instance(instance_id) else {
                return err_resp(
                    "EVDEV_ERR",
                    format!("instance {instance_id} is not running or has no desktop display"),
                );
            };
            match runtime.external_input.set_grab(
                instance_id,
                &evdev_sock,
                true,
                grab_keyboard,
                grab_mouse,
                device_paths,
            ) {
                Ok(st) => {
                    let msg = if st.active {
                        "external input grabbed"
                    } else {
                        "no matching external input devices"
                    };
                    ok_external_input(msg, st)
                }
                Err(e) => err_resp("EVDEV_ERR", e),
            }
        }
        ControlRequest::ListUsbDevices => ok_usb("ok", runtime.usb.list_devices()),
        ControlRequest::AttachUsbDevice {
            instance_id,
            sysfs_id,
        } => match runtime.desktop_usb_target(instance_id) {
            Ok(target) => match runtime.usb.attach_device(target, &sysfs_id) {
                Ok(snap) => ok_usb(format!("attached USB device {sysfs_id}"), snap),
                Err((code, msg)) => err_resp(&code, msg),
            },
            Err(e) => err_resp("USB_ERR", e),
        },
        ControlRequest::DetachUsbDevice {
            instance_id,
            sysfs_id,
            force_kill_holders,
        } => match runtime
            .usb
            .detach_device(instance_id, &sysfs_id, force_kill_holders)
        {
            Ok(outcome) => {
                let msg = if outcome.detached {
                    format!("detached USB device {sysfs_id}")
                } else {
                    format!(
                        "USB device {sysfs_id} nodes removed; {} active holder(s)",
                        outcome.active_holders.len()
                    )
                };
                ok_usb_detach(msg, outcome)
            }
            Err((code, msg)) => err_resp(&code, msg),
        },
        ControlRequest::ShutdownDaemon => {
            runtime.external_input.release_all_urgent();
            runtime.usb.release_all(true);
            runtime.stop_all(2500);
            runtime.cgroups.cleanup_all_root_slices();
            runtime.prepare_vault_for_app_wipe();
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
