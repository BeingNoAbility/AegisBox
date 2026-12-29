//! Hardened pure-Rust multi-format rootfs archive extraction (`.tar`, `.tar.gz`, `.tar.xz`, `.tar.zst`)
//! inside a `pivot_root`'d private Mount NS with multi-hop symlink confinement and distro provisioning.

use aegis_proto::instance_uid;
use std::collections::VecDeque;
use std::ffi::CString;
use std::fs::{self, File};
use std::io::{BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::io::RawFd;
use std::path::{Component, Path, PathBuf};

use super::ca_certs::{collect_host_ca_bundle, seed_guest_ca_bundle};
use super::loop_ext4::{attach_loop_autoclear, mount_ext4_loop, SelinuxRestoreGuard};
use super::overlay::{apply_owner_mode, apply_timestamps, path_to_cstring, remove_existing_target};
use super::{check_host_data_reserve, check_host_data_reserve_fd};

/// Sanitize a tar archive path against tar-slip (`..`, leading `/`) and optional single Arch-bootstrap prefix.
pub(super) fn sanitize_tar_rel_path(raw: &Path) -> Result<Option<PathBuf>, String> {
    let mut out = PathBuf::new();
    for comp in raw.components() {
        match comp {
            Component::CurDir | Component::RootDir | Component::Prefix(_) => {}
            Component::ParentDir => {
                return Err(format!(
                    "tar-slip rejected: path contains '..': {}",
                    raw.display()
                ));
            }
            Component::Normal(seg) => out.push(seg),
        }
    }
    if out.as_os_str().is_empty() {
        return Ok(None);
    }
    let stripped = if let Some(first) = out.components().next() {
        let s = first.as_os_str().to_string_lossy();
        if s == "root.x86_64" || s == "root.aarch64" {
            out.strip_prefix(&*s).ok().map(|p| p.to_path_buf())
        } else {
            None
        }
    } else {
        None
    };
    let final_rel = stripped.unwrap_or(out);
    if final_rel.as_os_str().is_empty() {
        Ok(None)
    } else {
        Ok(Some(final_rel))
    }
}

/// Resolve a relative entry path safely inside `dest_root` using a bounded multi-hop work queue
/// (`SYMLOOP_MAX = 40`), ensuring multi-hop symlinks NEVER escape `dest_root` while supporting
/// legitimate merged-usr symlinks (`/bin -> usr/bin`, `/lib64 -> usr/lib`).
pub(crate) fn resolve_confined_dest(dest_root: &Path, rel: &Path) -> Result<PathBuf, String> {
    const MAX_SYMLINK_DEPTH: usize = 40;
    let mut queue: VecDeque<std::ffi::OsString> = rel
        .components()
        .filter_map(|c| match c {
            Component::Normal(s) => Some(s.to_os_string()),
            _ => None,
        })
        .collect();

    let mut cur = dest_root.to_path_buf();
    let mut hops: usize = 0;

    while let Some(seg) = queue.pop_front() {
        if seg == "." {
            continue;
        }
        if seg == ".." {
            if cur == dest_root {
                return Err("symlink escape rejected: '..' above dest_root".into());
            }
            cur.pop();
            continue;
        }

        let is_last = queue.is_empty();
        cur.push(&seg);
        if !cur.starts_with(dest_root) {
            return Err(format!("tar entry escaped dest_root: {}", cur.display()));
        }

        if !is_last {
            if let Ok(meta) = fs::symlink_metadata(&cur) {
                if meta.file_type().is_symlink() {
                    hops += 1;
                    if hops > MAX_SYMLINK_DEPTH {
                        return Err(format!(
                            "symlink loop/depth > {MAX_SYMLINK_DEPTH} rejected at {}",
                            cur.display()
                        ));
                    }
                    let target = fs::read_link(&cur)
                        .map_err(|e| format!("read_link {}: {e}", cur.display()))?;
                    if target.is_absolute() {
                        cur = dest_root.to_path_buf();
                    } else {
                        cur.pop();
                    }
                    let target_segs: Vec<std::ffi::OsString> = target
                        .components()
                        .filter_map(|c| match c {
                            Component::Normal(s) => Some(s.to_os_string()),
                            Component::ParentDir => Some(std::ffi::OsString::from("..")),
                            Component::CurDir | Component::RootDir | Component::Prefix(_) => None,
                        })
                        .collect();
                    for ts in target_segs.into_iter().rev() {
                        queue.push_front(ts);
                    }
                }
            }
        }
    }

    if !cur.starts_with(dest_root) {
        return Err(format!("tar entry escaped dest_root: {}", cur.display()));
    }
    Ok(cur)
}

/// Extract a streaming `tar::Archive` into `dest_root` with tar-slip, multi-hop symlink,
/// device-node, hardlink-to-symlink, and `/data` reserve defenses.
pub(super) fn unpack_tar_stream<R: Read>(
    reader: R,
    dest_root: &Path,
    host_data_fd: RawFd,
) -> Result<(), String> {
    let mut archive = tar::Archive::new(reader);
    let mut entry_count: usize = 0;
    const MAX_ENTRIES: usize = 500_000;
    const MAX_TOTAL_BYTES: u64 = 64 * 1024 * 1024 * 1024;
    const RESERVE_CHECK_STEP: u64 = 64 * 1024 * 1024;
    let mut total_bytes: u64 = 0;
    let mut bytes_since_check: u64 = 0;
    let mut deferred_dir_modes: Vec<(PathBuf, u32, u32, u32, i64)> = Vec::new();
    let mut copy_buf = vec![0u8; 64 * 1024];

    for entry_res in archive
        .entries()
        .map_err(|e| format!("read tar entries failed: {e}"))?
    {
        entry_count += 1;
        if entry_count > MAX_ENTRIES {
            return Err(format!("archive exceeds max {MAX_ENTRIES} entries"));
        }
        let mut entry = entry_res.map_err(|e| format!("read tar entry failed: {e}"))?;
        let etype = entry.header().entry_type();
        if matches!(
            etype,
            tar::EntryType::Block
                | tar::EntryType::Char
                | tar::EntryType::GNULongName
                | tar::EntryType::GNULongLink
                | tar::EntryType::XHeader
                | tar::EntryType::XGlobalHeader
        ) {
            continue;
        }

        let raw_path = entry
            .path()
            .map_err(|e| format!("invalid tar entry path: {e}"))?
            .into_owned();
        let Some(rel) = sanitize_tar_rel_path(&raw_path)? else {
            continue;
        };
        let dst = resolve_confined_dest(dest_root, &rel)?;

        let uid = entry.header().uid().unwrap_or(0) as u32;
        let gid = entry.header().gid().unwrap_or(0) as u32;
        let mode = entry.header().mode().unwrap_or(0o644) & 0o7777;
        let mtime = entry.header().mtime().unwrap_or(0) as i64;

        if let Some(parent) = dst.parent() {
            if !parent.exists() {
                fs::create_dir_all(parent)
                    .map_err(|e| format!("mkdir parent {}: {e}", parent.display()))?;
            }
        }

        match etype {
            tar::EntryType::Directory => {
                if let Ok(m) = fs::symlink_metadata(&dst) {
                    if !m.is_dir() {
                        fs::remove_file(&dst)
                            .map_err(|e| format!("remove non-dir at {}: {e}", dst.display()))?;
                    }
                }
                if fs::symlink_metadata(&dst).is_err() {
                    fs::create_dir_all(&dst)
                        .map_err(|e| format!("mkdir {}: {e}", dst.display()))?;
                }
                deferred_dir_modes.push((dst, uid, gid, mode, mtime));
            }
            tar::EntryType::Regular | tar::EntryType::Continuous | tar::EntryType::GNUSparse => {
                remove_existing_target(&dst)?;
                let mut out = File::create(&dst)
                    .map_err(|e| format!("create file {}: {e}", dst.display()))?;
                loop {
                    let n = entry
                        .read(&mut copy_buf)
                        .map_err(|e| format!("read file {}: {e}", dst.display()))?;
                    if n == 0 {
                        break;
                    }
                    out.write_all(&copy_buf[..n])
                        .map_err(|e| format!("write file {}: {e}", dst.display()))?;
                    total_bytes = total_bytes.saturating_add(n as u64);
                    bytes_since_check = bytes_since_check.saturating_add(n as u64);
                    if total_bytes > MAX_TOTAL_BYTES {
                        return Err("archive exceeded 64 GiB unpacked safety limit".into());
                    }
                    if bytes_since_check >= RESERVE_CHECK_STEP {
                        check_host_data_reserve_fd(host_data_fd)?;
                        bytes_since_check = 0;
                    }
                }
                drop(out);
                let _ = apply_owner_mode(&dst, uid, gid, mode, false);
                if mtime > 0 {
                    apply_timestamps(&dst, mtime, 0, mtime, 0);
                }
            }
            tar::EntryType::Symlink => {
                let link_target = entry
                    .link_name()
                    .map_err(|e| format!("read symlink target: {e}"))?
                    .ok_or_else(|| format!("missing symlink target for {}", dst.display()))?
                    .into_owned();
                remove_existing_target(&dst)?;
                std::os::unix::fs::symlink(&link_target, &dst).map_err(|e| {
                    format!("symlink {} -> {}: {e}", dst.display(), link_target.display())
                })?;
                let _ = apply_owner_mode(&dst, uid, gid, mode, true);
                if mtime > 0 {
                    apply_timestamps(&dst, mtime, 0, mtime, 0);
                }
            }
            tar::EntryType::Link => {
                let raw_link = entry
                    .link_name()
                    .map_err(|e| format!("read hardlink target: {e}"))?
                    .ok_or_else(|| format!("missing hardlink target for {}", dst.display()))?
                    .into_owned();
                if let Some(link_rel) = sanitize_tar_rel_path(&raw_link)? {
                    let link_dst = resolve_confined_dest(dest_root, &link_rel)?;
                    remove_existing_target(&dst)?;
                    if let Ok(lm) = fs::symlink_metadata(&link_dst) {
                        if lm.file_type().is_symlink() {
                            return Err(format!(
                                "hardlink to symlink rejected: {} -> {}",
                                dst.display(),
                                link_dst.display()
                            ));
                        }
                        fs::hard_link(&link_dst, &dst).map_err(|e| {
                            format!("hard_link {} -> {}: {e}", link_dst.display(), dst.display())
                        })?;
                    }
                }
            }
            tar::EntryType::Fifo => {
                remove_existing_target(&dst)?;
                let dst_c = path_to_cstring(&dst)?;
                if unsafe { libc::mkfifo(dst_c.as_ptr(), mode as _) } == 0 {
                    let _ = apply_owner_mode(&dst, uid, gid, mode, false);
                }
            }
            _ => {}
        }
    }

    for (dir, uid, gid, mode, mtime) in deferred_dir_modes.into_iter().rev() {
        if let Ok(m) = fs::symlink_metadata(&dir) {
            if m.is_dir() {
                let _ = apply_owner_mode(&dir, uid, gid, mode, false);
                if mtime > 0 {
                    apply_timestamps(&dir, mtime, 0, mtime, 0);
                }
            }
        }
    }
    Ok(())
}

/// Auto-detect archive compression by magic bytes (`.tar.gz`, `.tar.xz`, `.tar.zst`, plain `.tar`)
/// from an already-open `File` (safe AFTER `pivot_root`!).
pub fn extract_archive_hardened_file(
    mut f: File,
    dest_root: &Path,
    host_data_fd: RawFd,
) -> Result<(), String> {
    let mut magic = [0u8; 6];
    let n = f
        .read(&mut magic)
        .map_err(|e| format!("read archive magic: {e}"))?;
    f.seek(SeekFrom::Start(0))
        .map_err(|e| format!("rewind archive: {e}"))?;
    let buf = BufReader::with_capacity(128 * 1024, f);

    if n >= 2 && magic[0] == 0x1F && magic[1] == 0x8B {
        let gz = flate2::read::GzDecoder::new(buf);
        unpack_tar_stream(gz, dest_root, host_data_fd)
    } else if n >= 6 && magic == [0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00] {
        let xz = lzma_rust2::XzReader::new(buf, true);
        unpack_tar_stream(xz, dest_root, host_data_fd)
    } else if n >= 4 && magic[0..4] == [0x28, 0xB5, 0x2F, 0xFD] {
        let mut zst = zstd::stream::read::Decoder::new(buf)
            .map_err(|e| format!("zstd archive decoder init failed: {e}"))?;
        let _ = zst.window_log_max(25);
        unpack_tar_stream(zst, dest_root, host_data_fd)
    } else {
        unpack_tar_stream(buf, dest_root, host_data_fd)
    }
}

/// Safely ensure a directory inside the `pivot_root`'d rootfs is a real directory (replacing any symlink).
pub(crate) fn ensure_real_dir(path: &Path) -> Result<(), String> {
    if let Ok(m) = fs::symlink_metadata(path) {
        if m.is_dir() {
            return Ok(());
        }
        let _ = fs::remove_file(path);
    }
    fs::create_dir_all(path).map_err(|e| format!("mkdir {}: {e}", path.display()))
}

/// Safely write a regular file inside the `pivot_root`'d rootfs, replacing any symlink at target first.
pub(crate) fn write_file_no_symlink(path: &Path, content: &[u8]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        ensure_real_dir(parent)?;
    }
    if let Ok(m) = fs::symlink_metadata(path) {
        if m.file_type().is_symlink() || !m.is_file() {
            let _ = fs::remove_file(path);
        }
    }
    fs::write(path, content).map_err(|e| format!("write {}: {e}", path.display()))
}

/// Extract a rootfs tarball into an ext4 image inside an isolated child Mount NS
/// (`pivot_root` + detached old root) and provision Lane A user `UID 60000+inst_id` + DNS + non-SUID sudo.
pub fn extract_rootfs_into_image(
    image_path: &str,
    tar_path: &str,
    inst_id: u32,
    username: &str,
) -> Result<(), String> {
    check_host_data_reserve()?;
    if !Path::new(image_path).exists() {
        return Err(format!("image not found: {image_path}"));
    }
    if !Path::new(tar_path).exists() {
        return Err(format!("tarball not found: {tar_path}"));
    }

    let safe_user: String = username
        .chars()
        .filter(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == '_' || *c == '-')
        .take(24)
        .collect();
    let user = if safe_user.is_empty() {
        "aegis".to_string()
    } else {
        safe_user
    };
    let uid = instance_uid(inst_id);

    let mut pipe_fds = [0i32; 2];
    if unsafe { libc::pipe2(pipe_fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err("pipe2 failed".into());
    }

    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(pipe_fds[0]);
            libc::close(pipe_fds[1]);
        }
        return Err("fork for extract_rootfs failed".into());
    }

    if pid == 0 {
        unsafe {
            libc::close(pipe_fds[0]);
        }
        let res = extract_child_in_private_ns(image_path, tar_path, uid, &user);
        let msg = match res {
            Ok(()) => "OK".to_string(),
            Err(e) => format!("ERR:{e}"),
        };
        let _ = unsafe {
            libc::write(pipe_fds[1], msg.as_ptr() as *const libc::c_void, msg.len())
        };
        unsafe {
            libc::close(pipe_fds[1]);
            libc::_exit(if msg == "OK" { 0 } else { 1 });
        }
    }

    let _restore_guard = SelinuxRestoreGuard(image_path.to_string());
    unsafe {
        libc::close(pipe_fds[1]);
    }
    let mut buf = Vec::new();
    let mut tmp = [0u8; 512];
    loop {
        let n = unsafe {
            libc::read(
                pipe_fds[0],
                tmp.as_mut_ptr() as *mut libc::c_void,
                tmp.len(),
            )
        };
        if n > 0 {
            buf.extend_from_slice(&tmp[..n as usize]);
        } else if n == 0 {
            break;
        } else if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
            continue;
        } else {
            break;
        }
    }
    unsafe {
        libc::close(pipe_fds[0]);
    }

    let mut status: libc::c_int = 0;
    unsafe {
        while libc::waitpid(pid, &mut status, 0) < 0 {
            if std::io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
                break;
            }
        }
    }
    let msg = String::from_utf8_lossy(&buf).to_string();
    if msg == "OK" {
        Ok(())
    } else if msg.is_empty() && libc::WIFSIGNALED(status) {
        Err(format!(
            "extractor child terminated by signal {} (possible decompression OOM bomb)",
            libc::WTERMSIG(status)
        ))
    } else {
        Err(msg.strip_prefix("ERR:").unwrap_or(&msg).to_string())
    }
}

fn extract_child_in_private_ns(
    image_path: &str,
    tar_path: &str,
    uid: u32,
    user: &str,
) -> Result<(), String> {
    let _ = fs::write("/proc/self/oom_score_adj", "500");

    let tar_file = File::open(tar_path).map_err(|e| format!("open archive {tar_path}: {e}"))?;
    let data_c = CString::new("/data").unwrap();
    let host_data_fd = unsafe {
        libc::open(
            data_c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };

    if unsafe { libc::unshare(libc::CLONE_NEWNS) } != 0 {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err(format!(
            "unshare(CLONE_NEWNS) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let root_c = CString::new("/").unwrap();
    if unsafe {
        libc::mount(
            std::ptr::null(),
            root_c.as_ptr(),
            std::ptr::null(),
            libc::MS_REC | libc::MS_PRIVATE,
            std::ptr::null(),
        )
    } != 0
    {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err("mount MS_PRIVATE failed".into());
    }

    let tmpfs_c = CString::new("tmpfs").unwrap();
    let stage_c = CString::new("/mnt").unwrap();
    if unsafe {
        libc::mount(
            tmpfs_c.as_ptr(),
            stage_c.as_ptr(),
            tmpfs_c.as_ptr(),
            0,
            std::ptr::null(),
        )
    } != 0
    {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err(format!(
            "mount staging tmpfs failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    let mnt = "/mnt/rootfs";
    fs::create_dir_all(mnt).map_err(|e| format!("mkdir staging rootfs failed: {e}"))?;

    let (loop_fd, dev_path) = attach_loop_autoclear(image_path)?;
    mount_ext4_loop(&dev_path, mnt)?;
    unsafe {
        libc::close(loop_fd);
    }

    let host_page_size = unsafe { libc::sysconf(libc::_SC_PAGESIZE) }.max(4096) as u64;
    let host_ca_bundle = collect_host_ca_bundle();

    // HARD KERNEL BOUNDARY: pivot_root into ext4 image & detach host root BEFORE unpacking a single byte!
    let put_old = format!("{mnt}/.put_old");
    fs::create_dir_all(&put_old).map_err(|e| format!("mkdir extract .put_old: {e}"))?;
    let mnt_c = CString::new(mnt).unwrap();
    let po_c = CString::new(put_old.as_str()).unwrap();
    if unsafe { libc::syscall(libc::SYS_pivot_root, mnt_c.as_ptr(), po_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err(format!(
            "extract pivot_root failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    if unsafe { libc::chdir(root_c.as_ptr()) } != 0 {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err("chdir(/) after extract pivot_root failed".into());
    }
    let old_in_new_c = CString::new("/.put_old").unwrap();
    if unsafe { libc::umount2(old_in_new_c.as_ptr(), libc::MNT_DETACH) } != 0 {
        if host_data_fd >= 0 {
            unsafe {
                libc::close(host_data_fd);
            }
        }
        return Err(format!(
            "umount2(/.put_old) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    let _ = fs::remove_dir("/.put_old");

    let unpack_res = extract_archive_hardened_file(tar_file, Path::new("/"), host_data_fd);
    if host_data_fd >= 0 {
        unsafe {
            libc::close(host_data_fd);
        }
    }
    unpack_res?;

    provision_extracted_rootfs(uid, user, host_page_size, &host_ca_bundle)?;

    unsafe {
        libc::sync();
        let _ = libc::mount(
            std::ptr::null(),
            root_c.as_ptr(),
            std::ptr::null(),
            libc::MS_REMOUNT | libc::MS_RDONLY,
            std::ptr::null(),
        );
    }
    Ok(())
}

fn provision_extracted_rootfs(
    uid: u32,
    user: &str,
    host_page_size: u64,
    host_ca_bundle: &[u8],
) -> Result<(), String> {
    for rel in [
        "/dev",
        "/proc",
        "/sys",
        "/tmp",
        "/run/aegis/bin",
        "/run/aegis/host",
        "/etc",
        "/etc/profile.d",
        "/usr/local/bin",
        &format!("/home/{user}"),
        &format!("/home/{user}/Exchange"),
    ] {
        let _ = ensure_real_dir(Path::new(rel));
    }

    let tmp_c = CString::new("/tmp").unwrap();
    unsafe {
        let _ = libc::chmod(tmp_c.as_ptr(), 0o1777);
    }
    for p in [format!("/home/{user}"), format!("/home/{user}/Exchange")] {
        let c = CString::new(p).unwrap();
        unsafe {
            let _ = libc::lchown(c.as_ptr(), uid, uid);
        }
    }

    write_file_no_symlink(Path::new("/etc/resolv.conf"), b"nameserver 127.0.53.1\n")?;
    let _ = write_file_no_symlink(
        Path::new("/etc/hosts"),
        b"127.0.0.1 localhost aegisbox\n::1 localhost ip6-localhost ip6-loopback\n",
    );

    let passwd_path = Path::new("/etc/passwd");
    let passwd = fs::read_to_string(passwd_path).unwrap_or_default();
    if !passwd.lines().any(|l| l.starts_with(&format!("{user}:"))) {
        let shell = if Path::new("/bin/bash").exists() || Path::new("/usr/bin/bash").exists() {
            "/bin/bash"
        } else {
            "/bin/sh"
        };
        let mut updated = passwd;
        if !updated.ends_with('\n') && !updated.is_empty() {
            updated.push('\n');
        }
        updated.push_str(&format!(
            "{user}:x:{uid}:{uid}:AegisBox User:/home/{user}:{shell}\n"
        ));
        let _ = write_file_no_symlink(passwd_path, updated.as_bytes());
    }

    let shadow_path = Path::new("/etc/shadow");
    if fs::symlink_metadata(shadow_path)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        let shadow = fs::read_to_string(shadow_path).unwrap_or_default();
        if !shadow.lines().any(|l| l.starts_with(&format!("{user}:"))) {
            let mut s_upd = shadow;
            if !s_upd.ends_with('\n') && !s_upd.is_empty() {
                s_upd.push('\n');
            }
            s_upd.push_str(&format!("{user}:*:19900:0:99999:7:::\n"));
            let _ = write_file_no_symlink(shadow_path, s_upd.as_bytes());
        }
    }

    let group_path = Path::new("/etc/group");
    let group = fs::read_to_string(group_path).unwrap_or_default();
    let mut g_updated = group.clone();
    if !g_updated.ends_with('\n') && !g_updated.is_empty() {
        g_updated.push('\n');
    }
    if !group.lines().any(|l| l.starts_with(&format!("{user}:"))) {
        g_updated.push_str(&format!("{user}:x:{uid}:\n"));
    }
    if !group.lines().any(|l| l.contains(":3003:")) {
        g_updated.push_str(&format!("aid_inet:x:3003:root,{user}\n"));
    }
    let _ = write_file_no_symlink(group_path, g_updated.as_bytes());

    if fs::symlink_metadata("/etc/apt")
        .map(|m| m.is_dir())
        .unwrap_or(false)
    {
        let _ = write_file_no_symlink(
            Path::new("/etc/apt/apt.conf.d/99aegisbox"),
            b"APT::Sandbox::User \"root\";\nAcquire::http::Pipeline-Depth \"0\";\nAcquire::Retries \"3\";\n",
        );
        // Prevent dpkg postinst scripts from attempting to start systemd/init services in container
        let policy_rc = Path::new("/usr/sbin/policy-rc.d");
        if fs::symlink_metadata(policy_rc).is_err() {
            let _ = ensure_real_dir(Path::new("/usr/sbin"));
            if write_file_no_symlink(policy_rc, b"#!/bin/sh\nexit 101\n").is_ok() {
                if let Ok(pc) = CString::new("/usr/sbin/policy-rc.d") {
                    unsafe {
                        let _ = libc::chmod(pc.as_ptr(), 0o755);
                    }
                }
            }
        }
    }

    // Alpine minirootfs ships with only `main` enabled; enable matching `community` repo idempotently.
    let apk_repos = Path::new("/etc/apk/repositories");
    if fs::symlink_metadata(apk_repos)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        if let Ok(content) = fs::read_to_string(apk_repos) {
            let has_active_community = content.lines().any(|l| {
                let t = l.trim();
                !t.is_empty() && !t.starts_with('#') && t.ends_with("/community")
            });
            if !has_active_community {
                let mut updated = String::new();
                let mut added_community = false;
                for line in content.lines() {
                    let t = line.trim();
                    if t.starts_with('#') && t.ends_with("/community") {
                        updated.push_str(t.trim_start_matches('#').trim());
                        updated.push('\n');
                        added_community = true;
                    } else {
                        updated.push_str(line);
                        updated.push('\n');
                        if !added_community && !t.starts_with('#') && t.ends_with("/main") {
                            let comm = format!("{}/community", t.trim_end_matches("/main"));
                            updated.push_str(&comm);
                            updated.push('\n');
                            added_community = true;
                        }
                    }
                }
                if added_community {
                    let _ = write_file_no_symlink(apk_repos, updated.as_bytes());
                }
            }
        }
    }

    // Ensure valid non-zero 32-hex /etc/machine-id (+ /var/lib/dbus/machine-id) for D-Bus / xfconfd / Qt.
    // Note: runs inside chroot where /dev/urandom does not exist yet, so use Linux getrandom(2) directly!
    let mid_path = Path::new("/etc/machine-id");
    let mid_valid = fs::read_to_string(mid_path)
        .map(|s| {
            let t = s.trim();
            t.len() == 32 && t.bytes().all(|b| b.is_ascii_hexdigit()) && t.bytes().any(|b| b != b'0')
        })
        .unwrap_or(false);
    if !mid_valid {
        let mut raw = [0u8; 16];
        let mut filled = 0usize;
        while filled < raw.len() {
            let r = unsafe {
                libc::syscall(
                    libc::SYS_getrandom,
                    raw[filled..].as_mut_ptr(),
                    raw.len() - filled,
                    0usize,
                )
            };
            if r > 0 {
                filled += r as usize;
            } else if r == -1 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            } else {
                break;
            }
        }
        if raw.iter().all(|&b| b == 0) {
            let pid = unsafe { libc::getpid() } as u64;
            let now = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(1);
            let mix = (now ^ ((pid as u128) << 64) ^ 0x6165_6769_7362_6f78u128).to_le_bytes();
            raw.copy_from_slice(&mix);
        }
        let mut hex = String::with_capacity(33);
        for b in raw {
            hex.push_str(&format!("{b:02x}"));
        }
        hex.push('\n');
        let _ = write_file_no_symlink(mid_path, hex.as_bytes());
        let _ = fs::set_permissions(mid_path, fs::Permissions::from_mode(0o644));
        if fs::symlink_metadata("/var/lib/dbus")
            .map(|m| m.is_dir())
            .unwrap_or(false)
        {
            let dbus_mid = Path::new("/var/lib/dbus/machine-id");
            let _ = write_file_no_symlink(dbus_mid, hex.as_bytes());
            let _ = fs::set_permissions(dbus_mid, fs::Permissions::from_mode(0o644));
        }
    }

    let pacman_conf = Path::new("/etc/pacman.conf");
    if fs::symlink_metadata(pacman_conf)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        if let Ok(conf) = fs::read_to_string(pacman_conf) {
            if !conf.lines().any(|l| l.trim() == "DisableSandbox") {
                let patched = if conf.contains("#DisableSandbox") {
                    conf.replacen("#DisableSandbox", "DisableSandbox", 1)
                } else {
                    conf.replacen("[options]", "[options]\nDisableSandbox", 1)
                };
                let _ = write_file_no_symlink(pacman_conf, patched.as_bytes());
            }
        }
        let locale_gen = Path::new("/etc/locale.gen");
        if fs::symlink_metadata(locale_gen)
            .map(|m| m.is_file())
            .unwrap_or(false)
        {
            if let Ok(lg) = fs::read_to_string(locale_gen) {
                if lg.contains("#en_US.UTF-8 UTF-8") {
                    let _ = write_file_no_symlink(
                        locale_gen,
                        lg.replacen("#en_US.UTF-8 UTF-8", "en_US.UTF-8 UTF-8", 1)
                            .as_bytes(),
                    );
                }
            }
        }
    }

    let profile_16k = format!(
        "# AegisBox host environment profile (page_size={host_page_size})\n\
         export AEGIS_PAGE_SIZE={host_page_size}\n\
         export PATH=\"$PATH:/run/aegis/bin\"\n\
         # For OpenCL GPU compute on Adreno Turnip, install distro `mesa-opencl-icd` and run with:\n\
         #   export RUSTICL_ENABLE=zink\n\
         # (Gallium freedreno does not support Android KGSL; Zink routes OpenCL cleanly over Turnip Vulkan.)\n"
    );
    let _ = write_file_no_symlink(
        Path::new("/etc/profile.d/aegis-host.sh"),
        profile_16k.as_bytes(),
    );

    seed_guest_ca_bundle(host_ca_bundle);

    let sudo_link = Path::new("/usr/local/bin/sudo");
    let _ = fs::remove_file(sudo_link);
    let _ = std::os::unix::fs::symlink("/run/aegis/bin/aegis-sudo", sudo_link);
    Ok(())
}
