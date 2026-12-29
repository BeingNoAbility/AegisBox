//! Storage, OverlayFS snapshot/commit, `.abox` backup, power profiles, RT7 ENOSPC, and RT1 rm -rf suite.

#![cfg(unix)]

use crate::harness::{make_sparse_file, RedTeamCtx};
use aegis_proto::{ControlRequest, ControlResponse, GpuMode, PowerProfile, SudoPolicy};
use std::fs;
use std::io::{Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixListener;
use std::path::Path;
use std::thread;

pub fn run(ctx: &mut RedTeamCtx) {
    let shell_bin = ctx.shell_bin.clone();
    let img1 = ctx.img1.clone();
    let ct1_sock_dir = ctx.ct1_sock_dir.clone();
    let ct2_sock_dir = ctx.ct2_sock_dir.clone();
    let vault_img_dir = ctx.vault_img_dir.clone();
    let work_dir = ctx.work_dir.clone();
    let token = ctx.token.clone();

    // Prepare lower-layer fixture files in base.img BEFORE creating OverlayFS snapshot
    let p_prep = ctx.desktop_params(1, "rt-ov-prep", &img1, &ct1_sock_dir);
    let _ = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_prep))
        .expect("start ov prep");
    let _ = ctx.client.exec(
        1,
        true,
        &shell_bin,
        "echo LOWER_ORIG > /etc/aegis_lower_copyup && echo LOWER_DEL > /etc/aegis_lower_del && mkdir -p /etc/aegis_lower_dir && echo OLD_ITEM > /etc/aegis_lower_dir/old.txt",
    );
    let _ = ctx
        .client
        .rpc(&ControlRequest::StopInstance { id: 1 })
        .expect("stop ov prep");

    // M2a: Single-layer OverlayFS Checkpoint -> 1s Rollback
    let delta1 = format!("{vault_img_dir}/delta1.img");
    make_sparse_file(&delta1, 128 * 1024 * 1024).expect("make delta1");
    let r_ck1 = ctx
        .client
        .rpc(&ControlRequest::CreateCheckpoint {
            delta_path: delta1.clone(),
            label: "aegisd1".into(),
        })
        .expect("create_checkpoint 1");
    let mut p_ov1 = ctx.desktop_params(1, "rt-ov-rollback", &img1, &ct1_sock_dir);
    p_ov1.overlay_delta_path = Some(delta1.clone());
    let s_ov1 = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_ov1))
        .expect("start overlay 1");
    let ov1_active = matches!(
        &s_ov1,
        ControlResponse::Ok { instances: Some(v), .. } if v.first().map(|i| i.overlay_active).unwrap_or(false)
    );
    let r_ov_ops = ctx
        .client
        .exec(
            1,
            true,
            &shell_bin,
            "echo EPHEMERAL_DATA > /etc/aegis_ov_rollback_test && echo APPENDED >> /etc/aegis_lower_copyup && rm -f /etc/aegis_lower_del && rm -rf /etc/aegis_lower_dir && mkdir /etc/aegis_lower_dir && echo NEW_ITEM > /etc/aegis_lower_dir/new.txt && echo OV_OPS_OK",
        )
        .expect("overlay lower ops");
    let r_ov_trim = ctx
        .client
        .rpc(&ControlRequest::TrimInstance { id: 1 })
        .expect("overlay trim");
    let _ = ctx
        .client
        .rpc(&ControlRequest::StopInstance { id: 1 })
        .expect("stop ov 1");
    let _ = fs::remove_file(&delta1);

    let p_post_rb = ctx.desktop_params(1, "rt-post-rollback", &img1, &ct1_sock_dir);
    let _ = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_post_rb))
        .expect("start post rollback");
    let r_rb = ctx
        .client
        .exec(
            1,
            false,
            &shell_bin,
            "test -f /etc/aegis_ov_rollback_test && echo LEAKED || echo ROLLBACK_CLEAN",
        )
        .expect("verify rollback");
    let _ = ctx
        .client
        .rpc(&ControlRequest::StopInstance { id: 1 })
        .expect("stop post rollback");
    ctx.record(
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

    // M2a + Audit #11: OverlayFS Cold Commit (regular file, whiteout, opaque dir, FIFO, hardlinks) + PowerProfiles
    let delta2 = format!("{vault_img_dir}/delta2.img");
    make_sparse_file(&delta2, 128 * 1024 * 1024).expect("make delta2");
    let _ = ctx
        .client
        .rpc(&ControlRequest::CreateCheckpoint {
            delta_path: delta2.clone(),
            label: "aegisd2".into(),
        })
        .expect("create_checkpoint 2");
    let mut p_ov2 = ctx.desktop_params(1, "rt-ov-commit", &img1, &ct1_sock_dir);
    p_ov2.overlay_delta_path = Some(delta2.clone());
    let _ = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_ov2))
        .expect("start ov commit");
    let _ = ctx.client.exec(
        1,
        true,
        &shell_bin,
        "echo COMMITTED_OK > /etc/aegis_ov_committed_test && rm -f /etc/aegis_lower_del && rm -rf /etc/aegis_lower_dir && mkdir /etc/aegis_lower_dir && echo OPAQUE_OK > /etc/aegis_lower_dir/fresh.txt && mknod /etc/aegis_fifo_test p && echo HL_DATA > /etc/aegis_hl1 && ln /etc/aegis_hl1 /etc/aegis_hl2",
    );
    let _ = ctx
        .client
        .rpc(&ControlRequest::StopInstance { id: 1 })
        .expect("stop ov commit");
    let r_cm = ctx
        .client
        .rpc(&ControlRequest::CommitCheckpoint {
            id: 1,
            image_path: img1.clone(),
            delta_path: delta2.clone(),
        })
        .expect("commit_checkpoint");
    let _ = fs::remove_file(&delta2);

    let p_post_cm = ctx.desktop_params(1, "rt-post-commit", &img1, &ct1_sock_dir);
    let _ = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_post_cm))
        .expect("start post commit");
    let r_cm_chk = ctx
        .client
        .exec(
            1,
            false,
            &shell_bin,
            "cat /etc/aegis_ov_committed_test; test ! -e /etc/aegis_lower_del && echo WHITEOUT_OK; test ! -e /etc/aegis_lower_dir/old.txt && test -f /etc/aegis_lower_dir/fresh.txt && echo OPAQUE_OK; test -p /etc/aegis_fifo_test && echo FIFO_OK; [ /etc/aegis_hl1 -ef /etc/aegis_hl2 ] && echo HARDLINK_OK",
        )
        .expect("verify commit");

    // M3: Dynamic PowerProfile switching (Performance -> Server -> Balanced)
    let pp_perf = ctx
        .client
        .rpc(&ControlRequest::SetPowerProfile {
            id: 1,
            profile: PowerProfile::Performance,
        })
        .expect("set power perf");
    let pp_srv = ctx
        .client
        .rpc(&ControlRequest::SetPowerProfile {
            id: 1,
            profile: PowerProfile::Server,
        })
        .expect("set power server");
    let list_srv = ctx
        .client
        .rpc(&ControlRequest::ListInstances)
        .expect("list inst server");
    let srv_reported = matches!(
        &list_srv,
        ControlResponse::Ok { instances: Some(v), .. }
            if v.iter().any(|i| i.id == 1 && i.power_profile == PowerProfile::Server)
    );
    let pp_bal = ctx
        .client
        .rpc(&ControlRequest::SetPowerProfile {
            id: 1,
            profile: PowerProfile::Balanced,
        })
        .expect("set power balanced");
    ctx.record(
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

    let _ = ctx
        .client
        .rpc(&ControlRequest::StopInstance { id: 1 })
        .expect("stop post commit");
    ctx.record(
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

    // M3: Streaming `.abox` (tar.zst + AGSP sparse extents + SHA-256) Export, Restore, Confinement & Tamper Reject
    {
        let vault_bak_dir = format!("{}/files/vault/instances/rt_bak", ctx.app_data_dir);
        let _ = fs::remove_dir_all(&vault_bak_dir);
        fs::create_dir_all(&vault_bak_dir).expect("mkdir rt_bak");
        let bak_src_img = format!("{vault_bak_dir}/src.img");
        let bak_restored_img = format!("{vault_bak_dir}/restored.img");
        let bak_tampered_img = format!("{vault_bak_dir}/tampered.img");
        fs::copy(&img1, &bak_src_img).expect("copy src.img into vault");
        make_sparse_file(&bak_restored_img, 512 * 1024 * 1024).expect("prealloc restored.img");
        make_sparse_file(&bak_tampered_img, 512 * 1024 * 1024).expect("prealloc tampered.img");

        let outside_bak = format!("{work_dir}/outside_bak.img");
        make_sparse_file(&outside_bak, 4096).expect("make outside bak");
        let r_bak_outside = ctx
            .client
            .rpc(&ControlRequest::ExportBackup {
                id: 1,
                image_path: outside_bak.clone(),
                backup_sock_path: format!("{work_dir}/unused.sock"),
                token: token.clone(),
                name: "evil".into(),
                distro: "Alpine".into(),
                size_gb: 1,
                gpu_mode: GpuMode::Auto,
                sudo_policy: SudoPolicy::Passwordless,
            })
            .expect("outside export rpc");
        let _ = fs::remove_file(&outside_bak);

        let bak_delta_guard = format!("{vault_bak_dir}/delta.img");
        make_sparse_file(&bak_delta_guard, 4096).expect("make fake delta.img");
        let r_bak_delta = ctx
            .client
            .rpc(&ControlRequest::ExportBackup {
                id: 1,
                image_path: bak_src_img.clone(),
                backup_sock_path: format!("{work_dir}/unused2.sock"),
                token: token.clone(),
                name: "delta-guard".into(),
                distro: "Alpine".into(),
                size_gb: 1,
                gpu_mode: GpuMode::Auto,
                sudo_policy: SudoPolicy::Passwordless,
            })
            .expect("delta guard export rpc");
        let _ = fs::remove_file(&bak_delta_guard);

        let exp_sock = format!("{work_dir}/backup_exp.sock");
        let _ = fs::remove_file(&exp_sock);
        let exp_listener = UnixListener::bind(&exp_sock).expect("bind exp_sock");
        let _ = fs::set_permissions(&exp_sock, fs::Permissions::from_mode(0o600));
        let exp_tok = token.clone();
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

        let r_exp = ctx
            .client
            .rpc(&ControlRequest::ExportBackup {
                id: 1,
                image_path: bak_src_img.clone(),
                backup_sock_path: exp_sock.clone(),
                token: token.clone(),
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
        if let Some(ref dst_abox) = ctx.keep_abox {
            fs::copy(&abox_path, dst_abox).expect("copy keep_abox");
            println!(">>> Saved .abox sparse zstd backup ({exp_bytes} bytes) to {dst_abox}");
        }

        let imp_sock = format!("{work_dir}/backup_imp.sock");
        let _ = fs::remove_file(&imp_sock);
        let imp_listener = UnixListener::bind(&imp_sock).expect("bind imp_sock");
        let _ = fs::set_permissions(&imp_sock, fs::Permissions::from_mode(0o600));
        let imp_tok = token.clone();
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
        let r_imp = ctx
            .client
            .rpc(&ControlRequest::ImportBackup {
                image_path: bak_restored_img.clone(),
                backup_sock_path: imp_sock.clone(),
                token: token.clone(),
            })
            .expect("import_backup rpc");
        let _ = imp_thread.join();
        let _ = fs::remove_file(&imp_sock);

        let imp_boot_ok = if matches!(&r_imp, ControlResponse::Ok { .. }) {
            let p_res = ctx.desktop_params(1, "rt-restored", &bak_restored_img, &ct1_sock_dir);
            let s_imp = ctx
                .client
                .rpc(&ControlRequest::StartInstance(p_res))
                .expect("start restored");
            let out = if matches!(s_imp, ControlResponse::Ok { .. }) {
                ctx.client
                    .exec(1, false, &shell_bin, "cat /etc/aegis_ov_committed_test")
                    .map(|e| e.stdout)
                    .unwrap_or_default()
            } else {
                String::new()
            };
            let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 1 });
            out.contains("COMMITTED_OK")
        } else {
            false
        };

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
        let tam_tok = token.clone();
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
        let r_tam = ctx
            .client
            .rpc(&ControlRequest::ImportBackup {
                image_path: bak_tampered_img.clone(),
                backup_sock_path: tam_sock.clone(),
                token: token.clone(),
            })
            .expect("tamper import rpc");
        let _ = tam_thread.join();
        let _ = fs::remove_file(&tam_sock);
        let tam_zeroed = fs::metadata(&bak_tampered_img)
            .map(|m| m.len() == 0)
            .unwrap_or(false);

        ctx.record(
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

        if let Some(ext_abox) = ctx.import_abox.clone() {
            let mig_img = format!("{vault_bak_dir}/migrated_4k.img");
            make_sparse_file(&mig_img, 512 * 1024 * 1024).expect("prealloc mig_img");
            let mig_sock = format!("{work_dir}/backup_mig.sock");
            let _ = fs::remove_file(&mig_sock);
            let mig_listener = UnixListener::bind(&mig_sock).expect("bind mig_sock");
            let _ = fs::set_permissions(&mig_sock, fs::Permissions::from_mode(0o600));
            let mig_tok = token.clone();
            let mig_thread = thread::spawn(move || {
                if let Ok((mut s, _)) = mig_listener.accept() {
                    let mut peer_tok = [0u8; 64];
                    if s.read_exact(&mut peer_tok).is_ok() {
                        let _ = s.write_all(mig_tok.as_bytes());
                        let _ = s.flush();
                        if let Ok(mut f) = fs::File::open(&ext_abox) {
                            let _ = std::io::copy(&mut f, &mut s);
                        }
                        let _ = s.shutdown(std::net::Shutdown::Write);
                    }
                }
            });
            let r_mig = ctx
                .client
                .rpc(&ControlRequest::ImportBackup {
                    image_path: mig_img.clone(),
                    backup_sock_path: mig_sock.clone(),
                    token: token.clone(),
                })
                .expect("cross-page import rpc");
            let _ = mig_thread.join();
            let _ = fs::remove_file(&mig_sock);

            let src_ps = match &r_mig {
                ControlResponse::Ok { backup_manifest: Some(m), .. } => m.source_page_size,
                _ => 0,
            };
            if let Some(ref ov_tar) = ctx.overlay_tar {
                let _ = ctx.client.rpc(&ControlRequest::ExtractRootfs {
                    image_path: mig_img.clone(),
                    tar_path: ov_tar.clone(),
                    inst_id: 1,
                    username: "aegis".into(),
                });
            }
            let p_mig = ctx.desktop_params(1, "rt-migrated-4k-to-16k", &mig_img, &ct1_sock_dir);
            let s_mig = ctx
                .client
                .rpc(&ControlRequest::StartInstance(p_mig))
                .expect("start migrated");
            let mig_out = if matches!(s_mig, ControlResponse::Ok { .. }) {
                ctx.client
                    .exec(1, false, &shell_bin, "cat /etc/alpine-release && cat /etc/aegis_ov_committed_test")
                    .map(|e| e.stdout)
                    .unwrap_or_default()
            } else {
                String::new()
            };
            let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 1 });
            let dst_ps = ctx.probe.page_size;
            ctx.record(
                "M3-CrossPage4kTo16kAboxMigration",
                matches!(r_mig, ControlResponse::Ok { .. })
                    && src_ps == 4096
                    && dst_ps == 16384
                    && mig_out.contains("3.21")
                    && mig_out.contains("COMMITTED_OK"),
                format!(
                    "src_page={src_ps} dst_page={dst_ps} out={}",
                    mig_out.trim().replace('\n', " ")
                ),
            );
        }

        let _ = fs::remove_dir_all(vault_bak_dir);
    }

    // Red-Team #1 & #7: Disposable container for ENOSPC disk bound & `rm -rf /*`
    let img2 = format!("{vault_img_dir}/destroy.img");
    make_sparse_file(&img2, 128 * 1024 * 1024).expect("make sparse 128MB");
    let _ = ctx.client.rpc(&ControlRequest::FormatExt4 {
        image_path: img2.clone(),
        label: "aegisrt2".into(),
        reserved_blocks_pct: 1,
    });
    let _ = ctx.client.rpc(&ControlRequest::ExtractRootfs {
        image_path: img2.clone(),
        tar_path: ctx.tar_path.clone(),
        inst_id: 2,
        username: "aegis".into(),
    });
    if let Some(ref ov_tar) = ctx.overlay_tar {
        let _ = ctx.client.rpc(&ControlRequest::ExtractRootfs {
            image_path: img2.clone(),
            tar_path: ov_tar.clone(),
            inst_id: 2,
            username: "aegis".into(),
        });
    }
    let mut p2 = ctx.desktop_params(2, "rt-destroy", &img2, &ct2_sock_dir);
    p2.memory_limit_mb = Some(256);
    let s2 = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p2))
        .expect("start inst 2");
    assert!(matches!(s2, ControlResponse::Ok { .. }), "start 2 failed: {s2:?}");

    let r_enospc = ctx
        .client
        .exec(
            2,
            true,
            &shell_bin,
            "dd if=/dev/zero of=/dev/null bs=1K count=1 && dd if=/dev/zero of=/tmp/fill.bin bs=1M count=200 2>&1 || true; rm -f /tmp/fill.bin",
        )
        .expect("enospc test");
    let enospc_combined = format!("{} {}", r_enospc.stdout, r_enospc.stderr);
    ctx.record(
        "RT7-DiskEnospcBoundedToImage",
        enospc_combined.contains("No space left"),
        enospc_combined.trim().replace('\n', " | "),
    );

    let _ = ctx
        .client
        .exec(2, true, &shell_bin, "rm -rf /etc /usr /home /var /tmp/* 2>/dev/null || true");
    let r_post_rm = ctx
        .client
        .exec(2, true, &shell_bin, "test -f /etc/passwd && echo STILL_THERE || echo CONTAINER_WIPED")
        .expect("post rm");
    let host_intact = Path::new("/system/build.prop").exists() && Path::new("/data/user/0").exists();
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 2 });
    let _ = fs::remove_file(&img2);
    ctx.record(
        "RT1-RmRfRootContained",
        r_post_rm.stdout.contains("CONTAINER_WIPED") && host_intact,
        format!("container={} host_intact={}", r_post_rm.stdout.trim(), host_intact),
    );

    crate::suite_elastic_storage::run(ctx, &shell_bin, &vault_img_dir, &ct2_sock_dir);
}
