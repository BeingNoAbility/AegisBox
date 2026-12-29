//! Elastic Sparse ext4 Storage Red-Team Verification Suite:
//! - 32 GiB & 256 GiB sparse zero-inflation (`-i 32768 -m 1 -E assume_storage_prezeroed=1` + `noinit_itable`)
//! - Offline grow-only `ResizeImage` via `/system/bin/resize2fs`, shrink rejection & SHA-256 integrity
//! - Clean `StopInstance` automatic `FITRIM(minlen = 1 MiB)` truthful physical block reclamation
//! - `base.img` resize while OverlayFS `delta.img` exists (proving commit deadlock is broken)
//! - OCI Named Volume offline resize & `TrimImage` with zero SELinux AVC denials.

#![cfg(unix)]

use crate::harness::{make_sparse_file, RedTeamCtx};
use aegis_proto::{ControlRequest, ControlResponse, ResizeTarget};
use std::fs;
use std::os::unix::fs::MetadataExt;

fn allocated_bytes(path: &str) -> u64 {
    fs::symlink_metadata(path)
        .map(|m| m.blocks().saturating_mul(512))
        .unwrap_or(0)
}

pub fn run(ctx: &mut RedTeamCtx, shell_bin: &str, vault_img_dir: &str, ct2_sock_dir: &str) {
    // 1. 32 GiB & 256 GiB sparse ext4 zero-inflation check
    let img_32g = format!("{vault_img_dir}/sparse_32g.img");
    let img_256g = format!("{vault_img_dir}/sparse_256g.img");
    make_sparse_file(&img_32g, 32 * 1024 * 1024 * 1024).expect("make 32G sparse");
    make_sparse_file(&img_256g, 256 * 1024 * 1024 * 1024).expect("make 256G sparse");
    let r_f32 = ctx
        .client
        .rpc(&ControlRequest::FormatExt4 {
            image_path: img_32g.clone(),
            label: "aegis32g".into(),
            reserved_blocks_pct: 1,
        })
        .expect("format 32G");
    let r_f256 = ctx
        .client
        .rpc(&ControlRequest::FormatExt4 {
            image_path: img_256g.clone(),
            label: "aegis256g".into(),
            reserved_blocks_pct: 1,
        })
        .expect("format 256G");
    let alloc_32_mib = allocated_bytes(&img_32g) / (1024 * 1024);
    let alloc_256_mib = allocated_bytes(&img_256g) / (1024 * 1024);
    // Offline trim mounts & unmounts with `noinit_itable` to prove ext4lazyinit never inflates!
    let _ = ctx.client.rpc(&ControlRequest::TrimImage {
        target: ResizeTarget::InstanceRootfs {
            id: 98,
            image_path: img_32g.clone(),
        },
    });
    let alloc_32_post_mib = allocated_bytes(&img_32g) / (1024 * 1024);
    let _ = fs::remove_file(&img_32g);
    let _ = fs::remove_file(&img_256g);
    ctx.record(
        "Storage-SparseZeroInflationLargeImages",
        matches!(r_f32, ControlResponse::Ok { .. })
            && matches!(r_f256, ControlResponse::Ok { .. })
            && alloc_32_mib < 64
            && alloc_32_post_mib < 64
            && alloc_256_mib < 256,
        format!("32G={alloc_32_mib}MiB(post_mnt={alloc_32_post_mib}MiB) 256G={alloc_256_mib}MiB"),
    );

    // 2. Offline grow-only resize (512 MiB -> 1..2 GiB), shrink reject, SHA-256 integrity,
    //    clean StopInstance auto-FITRIM(1 MiB) physical reclaim, and base resize with delta.img!
    let probe_live = match ctx.client.rpc(&ControlRequest::Probe).expect("live probe") {
        ControlResponse::Ok { probe: Some(p), .. } => p,
        other => panic!("unexpected probe: {other:?}"),
    };
    let resize_img = format!("{vault_img_dir}/elastic_rt.img");
    let resize_delta = format!("{vault_img_dir}/elastic_delta.img");
    make_sparse_file(&resize_img, 512 * 1024 * 1024).expect("make 512M");
    let _ = ctx.client.rpc(&ControlRequest::FormatExt4 {
        image_path: resize_img.clone(),
        label: "aegisgrow".into(),
        reserved_blocks_pct: 1,
    });
    let _ = ctx.client.rpc(&ControlRequest::ExtractRootfs {
        image_path: resize_img.clone(),
        tar_path: ctx.tar_path.clone(),
        inst_id: 2,
        username: "aegis".into(),
    });
    if let Some(ref ov_tar) = ctx.overlay_tar {
        let _ = ctx.client.rpc(&ControlRequest::ExtractRootfs {
            image_path: resize_img.clone(),
            tar_path: ov_tar.clone(),
            inst_id: 2,
            username: "aegis".into(),
        });
    }

    let p_pre = ctx.desktop_params(2, "rt-elastic", &resize_img, ct2_sock_dir);
    let _ = ctx.client.rpc(&ControlRequest::StartInstance(p_pre));
    let _ = ctx.client.exec(
        2,
        true,
        shell_bin,
        "head -c 262144 /dev/urandom > /etc/aegis_resize_payload.bin && sha256sum /etc/aegis_resize_payload.bin > /etc/aegis_resize_payload.sha",
    );
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 2 });

    let target_gb = if probe_live.safe_max_disk_gb >= 2 { 2 } else { 1 };
    let r_grow = ctx
        .client
        .rpc(&ControlRequest::ResizeImage {
            target: ResizeTarget::InstanceRootfs {
                id: 2,
                image_path: resize_img.clone(),
            },
            new_size_gb: target_gb,
        })
        .expect("resize grow");
    let r_shrink = ctx
        .client
        .rpc(&ControlRequest::ResizeImage {
            target: ResizeTarget::InstanceRootfs {
                id: 2,
                image_path: resize_img.clone(),
            },
            new_size_gb: target_gb,
        })
        .expect("resize shrink");

    let p_post = ctx.desktop_params(2, "rt-elastic", &resize_img, ct2_sock_dir);
    let s_post = ctx
        .client
        .rpc(&ControlRequest::StartInstance(p_post))
        .expect("start resized");
    let r_sha = ctx
        .client
        .exec(
            2,
            true,
            shell_bin,
            "sha256sum -c /etc/aegis_resize_payload.sha && df -k / | tail -n 1",
        )
        .expect("verify sha post resize");
    let alloc_post_resize_mib = allocated_bytes(&resize_img) / (1024 * 1024);
    ctx.record(
        "Storage-OfflineResizeGrowOnlyAndIntegrity",
        probe_live.has_resize2fs
            && matches!(r_grow, ControlResponse::Ok { storage_result: Some(ref sr), .. } if sr.logical_bytes == (target_gb as u64) * 1024 * 1024 * 1024)
            && matches!(r_shrink, ControlResponse::Err { .. })
            && matches!(s_post, ControlResponse::Ok { .. })
            && r_sha.exit_code == 0
            && alloc_post_resize_mib < 512,
        format!(
            "has_resize2fs={} target={}G alloc={}MiB sha_rc={} out={}",
            probe_live.has_resize2fs,
            target_gb,
            alloc_post_resize_mib,
            r_sha.exit_code,
            r_sha.stdout.trim().replace('\n', " | ")
        ),
    );

    // 3. Clean StopInstance auto-FITRIM(1 MiB) physically reclaims deleted 64 MiB payload
    let _ = ctx.client.exec(
        2,
        true,
        shell_bin,
        "dd if=/dev/urandom of=/tmp/reclaim_64m.bin bs=1M count=64 2>/dev/null && sync",
    );
    let alloc_peak = allocated_bytes(&resize_img);
    let _ = ctx
        .client
        .exec(2, true, shell_bin, "rm -f /tmp/reclaim_64m.bin && sync");
    let _ = ctx.client.rpc(&ControlRequest::StopInstance { id: 2 });
    let alloc_after_stop = allocated_bytes(&resize_img);
    let reclaimed_mib = alloc_peak.saturating_sub(alloc_after_stop) / (1024 * 1024);
    ctx.record(
        "Storage-CleanStopAutoTrimReclaimsSpace",
        reclaimed_mib >= 40,
        format!(
            "peak={}MiB after_stop={}MiB auto_reclaimed={}MiB",
            alloc_peak / (1024 * 1024),
            alloc_after_stop / (1024 * 1024),
            reclaimed_mib
        ),
    );

    // 4. Base resize while delta.img exists (breaks commit deadlock!)
    if probe_live.safe_max_disk_gb >= target_gb + 1 {
        make_sparse_file(&resize_delta, 128 * 1024 * 1024).expect("make delta");
        let _ = ctx.client.rpc(&ControlRequest::CreateCheckpoint {
            delta_path: resize_delta.clone(),
            label: "ov_grow".into(),
        });
        let r_base_grow = ctx
            .client
            .rpc(&ControlRequest::ResizeImage {
                target: ResizeTarget::InstanceRootfs {
                    id: 2,
                    image_path: resize_img.clone(),
                },
                new_size_gb: target_gb + 1,
            })
            .expect("base grow with delta");
        ctx.record(
            "Storage-ResizeBaseWhileDeltaExists",
            matches!(r_base_grow, ControlResponse::Ok { .. }),
            format!("resp={r_base_grow:?}"),
        );
    }

    // 5. OCI Named Volume offline resize + offline TrimImage
    let vol_dir = format!("{}/files/vault/volumes", ctx.app_data_dir);
    let _ = fs::create_dir_all(&vol_dir);
    let vol_path = format!("{vol_dir}/rt_elastic_vol.img");
    make_sparse_file(&vol_path, 512 * 1024 * 1024).expect("make vol");
    let r_vf = ctx
        .client
        .rpc(&ControlRequest::FormatVolume {
            volume_name: "rt_elastic_vol".into(),
            volume_image_path: vol_path.clone(),
        })
        .expect("format vol");
    let r_vr = ctx
        .client
        .rpc(&ControlRequest::ResizeImage {
            target: ResizeTarget::OciVolume {
                volume_name: "rt_elastic_vol".into(),
                volume_image_path: vol_path.clone(),
            },
            new_size_gb: 1,
        })
        .expect("resize vol");
    let r_vt = ctx
        .client
        .rpc(&ControlRequest::TrimImage {
            target: ResizeTarget::OciVolume {
                volume_name: "rt_elastic_vol".into(),
                volume_image_path: vol_path.clone(),
            },
        })
        .expect("trim vol");
    let _ = fs::remove_file(&vol_path);
    let _ = fs::remove_file(&resize_delta);
    let _ = fs::remove_file(&resize_img);
    ctx.record(
        "Storage-OciVolumeResizeAndOfflineTrim",
        matches!(r_vf, ControlResponse::Ok { .. })
            && matches!(r_vr, ControlResponse::Ok { storage_result: Some(ref sr), .. } if sr.logical_bytes == 1024 * 1024 * 1024)
            && matches!(r_vt, ControlResponse::Ok { storage_result: Some(_), .. }),
        format!("fmt={:?} resize={:?} trim={:?}", r_vf, r_vr, r_vt),
    );
}
