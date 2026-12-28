use std::fs;
use std::path::{Path, PathBuf};

use super::tar_vfs::{resolve_confined_dest, sanitize_tar_rel_path, unpack_tar_stream};

#[test]
fn sanitize_tar_rel_path_strips_arch_prefix_and_rejects_traversal() {
    assert_eq!(
        sanitize_tar_rel_path(Path::new("/etc/passwd")).unwrap(),
        Some(PathBuf::from("etc/passwd"))
    );
    assert_eq!(
        sanitize_tar_rel_path(Path::new("root.aarch64/usr/bin/pacman")).unwrap(),
        Some(PathBuf::from("usr/bin/pacman"))
    );
    assert_eq!(
        sanitize_tar_rel_path(Path::new("root.x86_64/etc/os-release")).unwrap(),
        Some(PathBuf::from("etc/os-release"))
    );
    assert_eq!(sanitize_tar_rel_path(Path::new("root.aarch64")).unwrap(), None);
    assert_eq!(sanitize_tar_rel_path(Path::new("./")).unwrap(), None);
    assert!(sanitize_tar_rel_path(Path::new("../escape")).is_err());
    assert!(sanitize_tar_rel_path(Path::new("usr/../../escape")).is_err());
}

#[test]
fn tar_multi_hop_symlink_and_dir_escape_blocked() {
    let dir = std::env::temp_dir().join(format!("aegis_tar_sec_{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    let root = dir.join("rootfs");
    let outside = dir.join("outside");
    fs::create_dir_all(&root).unwrap();
    fs::create_dir_all(&outside).unwrap();

    // Build malicious tar: b -> ../../outside, a -> b, a/pwn.sh
    let mut tar_bytes = Vec::new();
    {
        let mut b = tar::Builder::new(&mut tar_bytes);
        let mut h1 = tar::Header::new_gnu();
        h1.set_entry_type(tar::EntryType::Symlink);
        h1.set_size(0);
        h1.set_mode(0o777);
        b.append_link(&mut h1, "b", "../../outside").unwrap();

        let mut h2 = tar::Header::new_gnu();
        h2.set_entry_type(tar::EntryType::Symlink);
        h2.set_size(0);
        h2.set_mode(0o777);
        b.append_link(&mut h2, "a", "b").unwrap();

        let mut h3 = tar::Header::new_gnu();
        h3.set_entry_type(tar::EntryType::Regular);
        h3.set_size(3);
        h3.set_mode(0o755);
        b.append_data(&mut h3, "a/pwn.sh", &b"pwn"[..]).unwrap();
        b.finish().unwrap();
    }
    assert!(unpack_tar_stream(tar_bytes.as_slice(), &root, -1).is_err());
    assert!(!outside.join("pwn.sh").exists());

    // Symlink followed by Directory at same path must replace symlink, NEVER chmod outside!
    let mut tar_dir = Vec::new();
    {
        let mut b = tar::Builder::new(&mut tar_dir);
        let mut h1 = tar::Header::new_gnu();
        h1.set_entry_type(tar::EntryType::Symlink);
        h1.set_size(0);
        h1.set_mode(0o777);
        b.append_link(&mut h1, "evil", outside.to_str().unwrap())
            .unwrap();

        let mut h2 = tar::Header::new_gnu();
        h2.set_entry_type(tar::EntryType::Directory);
        h2.set_size(0);
        h2.set_mode(0o700);
        b.append_data(&mut h2, "evil", &[][..]).unwrap();
        b.finish().unwrap();
    }
    assert!(unpack_tar_stream(tar_dir.as_slice(), &root, -1).is_ok());
    assert!(fs::symlink_metadata(root.join("evil")).unwrap().is_dir());
    assert!(!fs::symlink_metadata(root.join("evil"))
        .unwrap()
        .file_type()
        .is_symlink());

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn resolve_confined_dest_supports_merged_usr_and_rejects_symlink_loops() {
    let dir = std::env::temp_dir().join(format!("aegis_sym_loop_{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(dir.join("usr/bin")).unwrap();
    std::os::unix::fs::symlink("usr/bin", dir.join("bin")).unwrap();

    // Legitimate merged-usr /bin -> usr/bin resolves cleanly inside root
    let resolved = resolve_confined_dest(&dir, Path::new("bin/sh")).unwrap();
    assert_eq!(resolved, dir.join("usr/bin/sh"));

    // Symlink cycle x -> y -> x rejected at MAX_SYMLINK_DEPTH
    std::os::unix::fs::symlink("y", dir.join("x")).unwrap();
    std::os::unix::fs::symlink("x", dir.join("y")).unwrap();
    assert!(resolve_confined_dest(&dir, Path::new("x/file")).is_err());

    let _ = fs::remove_dir_all(&dir);
}
