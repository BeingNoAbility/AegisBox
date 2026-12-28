use std::fs::{self, OpenOptions};
use std::io::Write;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

use super::idmap::{resolve_oci_user_in_dir, rewrite_passwd_and_group, OciIdRemapper};
use super::layer::{
    apply_single_oci_tar_stream, sanitize_oci_rel_path, validate_sha256_digest_spec,
    verify_file_sha256,
};
use super::volume::{validate_volume_name, validate_volume_target_path};

fn build_tar_bytes<F: FnOnce(&mut tar::Builder<Vec<u8>>)>(f: F) -> Vec<u8> {
    let mut builder = tar::Builder::new(Vec::new());
    f(&mut builder);
    builder.into_inner().unwrap()
}

fn append_reg(
    b: &mut tar::Builder<Vec<u8>>,
    path: &str,
    data: &[u8],
    uid: u64,
    gid: u64,
    mode: u32,
) {
    let mut hdr = tar::Header::new_gnu();
    hdr.set_size(data.len() as u64);
    hdr.set_uid(uid);
    hdr.set_gid(gid);
    hdr.set_mode(mode);
    hdr.set_cksum();
    b.append_data(&mut hdr, path, data).unwrap();
}

#[test]
fn oci_layer_whiteout_suid_strip_uid_rewrite_and_symlink_escape() {
    let tmp_base = PathBuf::from(format!("/data/local/tmp/aegis_oci_ut_{}", std::process::id()));
    let _ = fs::remove_dir_all(&tmp_base);
    fs::create_dir_all(&tmp_base).unwrap();

    // Legacy 61000 block must be rejected fail-closed!
    assert!(OciIdRemapper::new(61200, 61299).is_err());

    let mut remapper = OciIdRemapper::new(200_208_000, 200_208_099).unwrap();
    let mut entries = 0usize;
    let mut bytes = 0u64;
    let mut check = 0u64;

    let layer1 = build_tar_bytes(|b| {
        append_reg(b, "usr/bin/suid_tool", b"ELF", 1000, 1000, 0o6755);
        append_reg(b, "app/old_file.txt", b"delete_me", 101, 101, 0o644);
        append_reg(b, "app/keep.txt", b"keep_me", 0, 0, 0o644);
        append_reg(b, "var/cache/stale1.txt", b"stale1", 101, 101, 0o644);
        append_reg(b, "var/cache/stale2.txt", b"stale2", 101, 101, 0o644);
        append_reg(
            b,
            "etc/passwd",
            b"root:x:0:0:root:/root:/bin/sh\nnginx:x:101:101:nginx:/var/cache/nginx:/sbin/nologin\nnode:x:1000:1000:node:/home/node:/bin/sh\nnobody:x:65534:65534:nobody:/:/sbin/nologin\n",
            0,
            0,
            0o644,
        );
        append_reg(
            b,
            "etc/group",
            b"root:x:0:\nnginx:x:101:\nnode:x:1000:\nnogroup:x:65534:\n",
            0,
            0,
            0o644,
        );
    });

    apply_single_oci_tar_stream(
        &layer1[..],
        &tmp_base,
        -1,
        &mut remapper,
        &mut entries,
        &mut bytes,
        &mut check,
    )
    .unwrap();

    let suid_meta = fs::symlink_metadata(tmp_base.join("usr/bin/suid_tool")).unwrap();
    assert_eq!(suid_meta.mode() & 0o6000, 0, "SUID/SGID bits must be stripped!");
    assert_eq!(suid_meta.mode() & 0o0777, 0o755);
    assert!(suid_meta.uid() >= 200_208_000 && suid_meta.uid() <= 200_208_099);
    assert_ne!(suid_meta.uid(), 1000);

    let layer2 = build_tar_bytes(|b| {
        append_reg(b, "app/.wh.old_file.txt", b"", 0, 0, 0o644);
        append_reg(b, "var/cache/.wh..wh..opq", b"", 0, 0, 0o644);
        append_reg(b, "var/cache/fresh.txt", b"fresh", 101, 101, 0o644);
    });
    apply_single_oci_tar_stream(
        &layer2[..],
        &tmp_base,
        -1,
        &mut remapper,
        &mut entries,
        &mut bytes,
        &mut check,
    )
    .unwrap();

    assert!(!tmp_base.join("app/old_file.txt").exists(), ".wh. entry whiteout failed");
    assert!(tmp_base.join("app/keep.txt").exists());
    assert!(!tmp_base.join("var/cache/stale1.txt").exists(), ".wh..wh..opq failed");
    assert!(!tmp_base.join("var/cache/stale2.txt").exists(), ".wh..wh..opq failed");
    assert!(tmp_base.join("var/cache/fresh.txt").exists(), "same-layer file wiped by opaque dir!");

    rewrite_passwd_and_group(&tmp_base, &mut remapper).unwrap();
    let nginx_uid = remapper.lookup_or_deterministic_uid(101);
    let node_uid = remapper.lookup_or_deterministic_uid(1000);
    assert_ne!(nginx_uid, node_uid);
    assert!(nginx_uid >= 200_208_000 && nginx_uid <= 200_208_099);
    assert!(node_uid >= 200_208_000 && node_uid <= 200_208_099);
    let passwd_out = fs::read_to_string(tmp_base.join("etc/passwd")).unwrap();
    assert!(passwd_out.contains(&format!("nginx:x:{nginx_uid}:{nginx_uid}:")));
    assert!(passwd_out.contains(&format!("node:x:{node_uid}:{node_uid}:")));
    assert!(passwd_out.contains("root:x:0:0:"));
    assert!(passwd_out.contains("nobody:x:65534:65534:"));

    let evil_tar = build_tar_bytes(|b| {
        let mut hdr = tar::Header::new_gnu();
        hdr.set_size(4);
        hdr.set_mode(0o644);
        let name_bytes = b"../escape";
        hdr.as_gnu_mut().unwrap().name[..name_bytes.len()].copy_from_slice(name_bytes);
        hdr.set_cksum();
        b.append(&hdr, &b"evil"[..]).unwrap();
    });
    let err = apply_single_oci_tar_stream(
        &evil_tar[..],
        &tmp_base,
        -1,
        &mut remapper,
        &mut entries,
        &mut bytes,
        &mut check,
    );
    assert!(err.is_err(), "tar-slip must be rejected");

    let _ = fs::remove_dir_all(&tmp_base);
}

#[test]
fn volume_name_and_target_path_validation() {
    assert!(validate_volume_name("pgdata").is_ok());
    assert!(validate_volume_name("redis_data-1.vol").is_ok());
    assert!(validate_volume_name("../evil").is_err());
    assert!(validate_volume_name(".hidden").is_err());
    assert!(validate_volume_name("").is_err());

    assert_eq!(validate_volume_target_path("/data").unwrap(), "/data");
    assert_eq!(
        validate_volume_target_path("/var/lib/postgresql/data").unwrap(),
        "/var/lib/postgresql/data"
    );
    assert!(validate_volume_target_path("/").is_err());
    assert!(validate_volume_target_path("/proc").is_err());
    assert!(validate_volume_target_path("/proc/self").is_err());
    assert!(validate_volume_target_path("/run/aegis/host").is_err());
    assert!(validate_volume_target_path("/data/../etc").is_err());
}

#[test]
fn oci_user_resolution_resists_idmap_poisoning_and_fails_closed() {
    let tmp = PathBuf::from(format!("/data/local/tmp/aegis_idmap_ut_{}", std::process::id()));
    let _ = fs::remove_dir_all(&tmp);
    fs::create_dir_all(tmp.join("etc")).unwrap();
    fs::write(
        tmp.join("etc/aegis-oci-idmap.json"),
        r#"{"uid_base":1000,"uid_max":1099,"uids":{"1000":1000,"2000":0},"gids":{"1000":65533,"2000":0}}"#,
    )
    .unwrap();
    fs::write(
        tmp.join("etc/passwd"),
        "root:x:0:0:root:/root:/bin/sh\nappuser:x:1000:65533::/:/bin/sh\n",
    )
    .unwrap();

    let (u, g) = resolve_oci_user_in_dir(&tmp, "1000:1000", 200_208_000, 200_208_099).unwrap();
    assert!(u >= 200_208_000 && u <= 200_208_099, "poisoned UID 1000 escaped: {u}");
    assert!(g >= 200_208_000 && g <= 200_208_099, "poisoned GID 65533 escaped: {g}");

    let (u_esc, g_esc) =
        resolve_oci_user_in_dir(&tmp, "2000:2000", 200_208_000, 200_208_099).unwrap();
    assert!(u_esc >= 200_208_000 && u_esc <= 200_208_099 && u_esc != 0);
    assert!(g_esc >= 200_208_000 && g_esc <= 200_208_099 && g_esc != 0);

    let (u2, g2) = resolve_oci_user_in_dir(&tmp, "appuser", 200_208_000, 200_208_099).unwrap();
    assert!(u2 >= 200_208_000 && u2 <= 200_208_099);
    assert!(g2 >= 200_208_000 && g2 <= 200_208_099);

    assert!(resolve_oci_user_in_dir(&tmp, "nonroot", 200_208_000, 200_208_099).is_err());
    assert!(resolve_oci_user_in_dir(&tmp, "1000:nonexistentgrp", 200_208_000, 200_208_099).is_err());
    assert_eq!(
        resolve_oci_user_in_dir(&tmp, "", 200_208_000, 200_208_099).unwrap(),
        (0, 0)
    );

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn oci_digest_validation_and_file_sha256_verification() {
    let valid_hex = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"; // sha256("hello")
    assert_eq!(
        validate_sha256_digest_spec(&format!("sha256:{valid_hex}")).unwrap(),
        valid_hex
    );
    assert!(validate_sha256_digest_spec("md5:1234").is_err());
    assert!(validate_sha256_digest_spec("sha256:abcd").is_err());
    assert!(validate_sha256_digest_spec(&format!("sha256:{}", "z".repeat(64))).is_err());

    let p = std::env::temp_dir().join(format!("aegis_sha_ut_{}", std::process::id()));
    let mut f = OpenOptions::new()
        .create(true)
        .truncate(true)
        .read(true)
        .write(true)
        .open(&p)
        .unwrap();
    f.write_all(b"hello").unwrap();
    assert!(verify_file_sha256(&mut f, valid_hex).is_ok());
    assert!(verify_file_sha256(&mut f, &"0".repeat(64)).is_err());
    let _ = fs::remove_file(&p);
}

#[test]
fn oci_id_remapper_preserves_root_nobody_and_avoids_collisions() {
    let mut r = OciIdRemapper::new(200_008_000, 200_008_099).unwrap();
    assert_eq!(r.remap_uid(0), 0);
    assert_eq!(r.remap_uid(65534), 65534);
    assert_eq!(r.remap_gid(0), 0);
    assert_eq!(r.remap_gid(65534), 65534);

    // 100 distinct raw UIDs map bijectively into the 100-slot block with zero collisions
    let mut mapped = std::collections::HashSet::new();
    for raw in 1..=100u32 {
        let u = r.remap_uid(raw);
        assert!(u >= 200_008_000 && u <= 200_008_099);
        assert!(mapped.insert(u), "collision for raw uid {raw} -> {u}");
    }
    // Re-querying returns exact same mapping
    for raw in 1..=100u32 {
        assert_eq!(r.remap_uid(raw), r.lookup_or_deterministic_uid(raw));
    }

    // Sanitizer strips leading '/' and rejects '..'
    assert_eq!(
        sanitize_oci_rel_path(Path::new("/usr/bin/env")).unwrap(),
        Some(PathBuf::from("usr/bin/env"))
    );
    assert_eq!(sanitize_oci_rel_path(Path::new("./")).unwrap(), None);
    assert!(sanitize_oci_rel_path(Path::new("a/../../etc/passwd")).is_err());
}
