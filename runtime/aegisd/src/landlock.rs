//! Linux Landlock LSM enforcement (ABI v1..v6).
//! - Dynamic top-level enumeration: readdir("/") \ {"proc", "sys"} gets full RW rights.
//! - "/" itself gets READ_DIR | READ_FILE | REFER | MAKE_DIR (STRICTLY NO WRITE_FILE).
//! - "/proc" and "/sys" get STRICTLY 0 write permission -> blocks open("/proc/*/mem", O_RDWR) with EACCES.
//! - Because host root is detached after pivot_root, /proc/1/root returns EACCES automatically.
//! - On Landlock ABI >= 6 (GKI 6.12+ / Android 16+): also enables LANDLOCK_SCOPE_SIGNAL
//!   and LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET.

use std::ffi::CString;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::FileTypeExt;
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd};

// Landlock syscall numbers are identical on aarch64 and x86_64 (Linux 5.13+)
const SYS_LANDLOCK_CREATE_RULESET: libc::c_long = 444;
const SYS_LANDLOCK_ADD_RULE: libc::c_long = 445;
const SYS_LANDLOCK_RESTRICT_SELF: libc::c_long = 446;

const LANDLOCK_CREATE_RULESET_VERSION: u32 = 1 << 0;
const LANDLOCK_RULE_PATH_BENEATH: u32 = 1;

const LANDLOCK_ACCESS_FS_EXECUTE: u64 = 1 << 0;
const LANDLOCK_ACCESS_FS_WRITE_FILE: u64 = 1 << 1;
const LANDLOCK_ACCESS_FS_READ_FILE: u64 = 1 << 2;
const LANDLOCK_ACCESS_FS_READ_DIR: u64 = 1 << 3;
const LANDLOCK_ACCESS_FS_REMOVE_DIR: u64 = 1 << 4;
const LANDLOCK_ACCESS_FS_REMOVE_FILE: u64 = 1 << 5;
const LANDLOCK_ACCESS_FS_MAKE_CHAR: u64 = 1 << 6;
const LANDLOCK_ACCESS_FS_MAKE_DIR: u64 = 1 << 7;
const LANDLOCK_ACCESS_FS_MAKE_REG: u64 = 1 << 8;
const LANDLOCK_ACCESS_FS_MAKE_SOCK: u64 = 1 << 9;
const LANDLOCK_ACCESS_FS_MAKE_FIFO: u64 = 1 << 10;
const LANDLOCK_ACCESS_FS_MAKE_BLOCK: u64 = 1 << 11;
const LANDLOCK_ACCESS_FS_MAKE_SYM: u64 = 1 << 12;
const LANDLOCK_ACCESS_FS_REFER: u64 = 1 << 13; // ABI v2
const LANDLOCK_ACCESS_FS_TRUNCATE: u64 = 1 << 14; // ABI v3
const LANDLOCK_ACCESS_FS_IOCTL_DEV: u64 = 1 << 15; // ABI v5

const LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET: u64 = 1 << 0; // ABI v6
const LANDLOCK_SCOPE_SIGNAL: u64 = 1 << 1; // ABI v6

#[repr(C)]
struct LandlockRulesetAttr {
    handled_access_fs: u64,
    handled_access_net: u64,
    scoped: u64,
}

#[repr(C, packed)]
struct LandlockPathBeneathAttr {
    allowed_access: u64,
    parent_fd: i32,
}

pub fn probe_landlock_abi() -> i32 {
    // SAFETY: `LANDLOCK_CREATE_RULESET_VERSION` queries the kernel Landlock ABI version
    // with NULL `attr` and `size == 0` per Linux Landlock UAPI.
    let rc = unsafe {
        libc::syscall(
            SYS_LANDLOCK_CREATE_RULESET,
            std::ptr::null::<libc::c_void>(),
            0usize,
            LANDLOCK_CREATE_RULESET_VERSION,
        )
    };
    if rc < 0 {
        0
    } else {
        rc as i32
    }
}

fn handled_fs_for_abi(abi: i32) -> u64 {
    let mut fs = LANDLOCK_ACCESS_FS_EXECUTE
        | LANDLOCK_ACCESS_FS_WRITE_FILE
        | LANDLOCK_ACCESS_FS_READ_FILE
        | LANDLOCK_ACCESS_FS_READ_DIR
        | LANDLOCK_ACCESS_FS_REMOVE_DIR
        | LANDLOCK_ACCESS_FS_REMOVE_FILE
        | LANDLOCK_ACCESS_FS_MAKE_CHAR
        | LANDLOCK_ACCESS_FS_MAKE_DIR
        | LANDLOCK_ACCESS_FS_MAKE_REG
        | LANDLOCK_ACCESS_FS_MAKE_SOCK
        | LANDLOCK_ACCESS_FS_MAKE_FIFO
        | LANDLOCK_ACCESS_FS_MAKE_BLOCK
        | LANDLOCK_ACCESS_FS_MAKE_SYM;
    if abi >= 2 {
        fs |= LANDLOCK_ACCESS_FS_REFER;
    }
    if abi >= 3 {
        fs |= LANDLOCK_ACCESS_FS_TRUNCATE;
    }
    if abi >= 5 {
        fs |= LANDLOCK_ACCESS_FS_IOCTL_DEV;
    }
    fs
}

pub(crate) fn compute_ruleset_layout(
    abi: i32,
    scope_signal: bool,
    scope_abstract_unix: bool,
) -> (u64, u64, usize) {
    if abi < 1 {
        return (0, 0, 0);
    }
    let handled_fs = handled_fs_for_abi(abi);
    let mut scoped = 0u64;
    if abi >= 6 {
        if scope_signal {
            scoped |= LANDLOCK_SCOPE_SIGNAL;
        }
        if scope_abstract_unix {
            scoped |= LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET;
        }
    }
    let attr_size = if abi >= 6 && scoped != 0 {
        std::mem::size_of::<LandlockRulesetAttr>()
    } else if abi >= 4 {
        16 // handled_access_fs + handled_access_net
    } else {
        8 // handled_access_fs only
    };
    (handled_fs, scoped, attr_size)
}

fn add_path_rule(ruleset_fd: BorrowedFd<'_>, path: &str, allowed: u64) -> Result<(), String> {
    let cpath = CString::new(path).map_err(|_| format!("invalid path {path}"))?;
    let path_fd = match crate::sys::open_cloexec(&cpath, libc::O_PATH, 0) {
        Ok(fd) => fd,
        Err(err) if err.raw_os_error() == Some(libc::ENOENT) => return Ok(()),
        Err(err) => return Err(format!("open O_PATH {path} failed: {err}")),
    };
    let attr = LandlockPathBeneathAttr {
        allowed_access: allowed,
        parent_fd: path_fd.as_raw_fd(),
    };
    // SAFETY: `ruleset_fd` and `path_fd` are valid open descriptors for the duration of the
    // syscall, and `&attr` points to a packed `LandlockPathBeneathAttr` for `LANDLOCK_RULE_PATH_BENEATH`.
    let rc = unsafe {
        libc::syscall(
            SYS_LANDLOCK_ADD_RULE,
            ruleset_fd.as_raw_fd(),
            LANDLOCK_RULE_PATH_BENEATH,
            &attr as *const LandlockPathBeneathAttr,
            0u32,
        )
    };
    if rc != 0 {
        return Err(format!(
            "landlock_add_rule({path}) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

/// Apply AegisBox Landlock policy AFTER pivot_root("/") + chdir("/").
/// Requires PR_SET_NO_NEW_PRIVS to have already been set.
/// - `scope_signal`: enable `LANDLOCK_SCOPE_SIGNAL` (shared L3 anchor domain; false for independent Tier 2 PID_NS children)
/// - `scope_abstract_unix`: enable `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET` (isolates Android `@jdwp`/`@adbd` on ABI >= 6!)
pub fn apply_container_landlock(
    abi: i32,
    scope_signal: bool,
    scope_abstract_unix: bool,
) -> Result<(), String> {
    if abi < 1 {
        return Ok(());
    }

    // Match attr struct size to kernel ABI so older kernels (ABI 1-3) accept it cleanly.
    let (handled_fs, scoped, attr_size) =
        compute_ruleset_layout(abi, scope_signal, scope_abstract_unix);
    let attr = LandlockRulesetAttr {
        handled_access_fs: handled_fs,
        handled_access_net: 0,
        scoped,
    };

    // SAFETY: `&attr` is a valid `#[repr(C)]` `LandlockRulesetAttr` whose prefix of length
    // `attr_size` (`<= size_of::<LandlockRulesetAttr>()`) matches the probed kernel Landlock ABI.
    let raw_ruleset_fd = unsafe {
        libc::syscall(
            SYS_LANDLOCK_CREATE_RULESET,
            &attr as *const LandlockRulesetAttr,
            attr_size,
            0u32,
        )
    } as i32;
    if raw_ruleset_fd < 0 {
        return Err(format!(
            "landlock_create_ruleset(abi={abi}) failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: `landlock_create_ruleset` succeeded and returned a newly created, exclusively owned FD.
    let ruleset_fd = unsafe { OwnedFd::from_raw_fd(raw_ruleset_fd) };

    // 1. "/" itself: READ_DIR | READ_FILE | REFER | MAKE_DIR (STRICTLY NO WRITE_FILE / NO TRUNCATE!)
    let mut root_rights = LANDLOCK_ACCESS_FS_READ_DIR
        | LANDLOCK_ACCESS_FS_READ_FILE
        | LANDLOCK_ACCESS_FS_MAKE_DIR;
    if abi >= 2 {
        root_rights |= LANDLOCK_ACCESS_FS_REFER;
    }
    root_rights &= handled_fs;

    // 2. Normal container top-level dirs (readdir("/") \ {"proc", "sys"}):
    //    Full RW (excluding MAKE_CHAR/MAKE_BLOCK so device nodes can't be fabricated!)
    let rw_rights = handled_fs & !(LANDLOCK_ACCESS_FS_MAKE_CHAR | LANDLOCK_ACCESS_FS_MAKE_BLOCK);

    // 3. "/proc" and "/sys": STRICTLY read-only (0 WRITE_FILE -> blocks /proc/*/mem write with EACCES!)
    let ro_rights = (LANDLOCK_ACCESS_FS_READ_DIR | LANDLOCK_ACCESS_FS_READ_FILE) & handled_fs;

    add_path_rule(ruleset_fd.as_fd(), "/", root_rights)?;

    let entries = fs::read_dir("/").map_err(|e| format!("read_dir(/) for landlock failed: {e}"))?;
    for ent in entries.flatten() {
        let name_os = ent.file_name();
        let name_bytes = name_os.as_bytes();
        let name_str = String::from_utf8_lossy(name_bytes);
        let full_path = format!("/{name_str}");
        if name_str == "proc" || name_str == "sys" {
            add_path_rule(ruleset_fd.as_fd(), &full_path, ro_rights)?;
        } else {
            // Follow symlinks (e.g. merged-usr /bin -> usr/bin) so file-type rights match O_PATH target.
            // Note: Landlock ABI v5+ returns EINVAL if LANDLOCK_ACCESS_FS_IOCTL_DEV is requested on a regular file!
            let meta = match fs::metadata(&full_path) {
                Ok(m) => m,
                Err(_) => continue,
            };
            let ft = meta.file_type();
            let rights = if ft.is_dir() {
                rw_rights
            } else if ft.is_char_device() || ft.is_block_device() {
                rw_rights
                    & (LANDLOCK_ACCESS_FS_WRITE_FILE
                        | LANDLOCK_ACCESS_FS_READ_FILE
                        | LANDLOCK_ACCESS_FS_TRUNCATE
                        | LANDLOCK_ACCESS_FS_IOCTL_DEV)
            } else {
                rw_rights
                    & (LANDLOCK_ACCESS_FS_EXECUTE
                        | LANDLOCK_ACCESS_FS_WRITE_FILE
                        | LANDLOCK_ACCESS_FS_READ_FILE
                        | LANDLOCK_ACCESS_FS_TRUNCATE)
            };
            add_path_rule(ruleset_fd.as_fd(), &full_path, rights)?;
        }
    }

    // SAFETY: `ruleset_fd` is a live owned Landlock ruleset FD and flags == 0 per Landlock UAPI.
    let rc = unsafe { libc::syscall(SYS_LANDLOCK_RESTRICT_SELF, ruleset_fd.as_raw_fd(), 0u32) };
    if rc != 0 {
        return Err(format!(
            "landlock_restrict_self failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn landlock_abi_tiers_compute_exact_struct_sizes_and_masks() {
        // L1 (ABI 0): disabled
        assert_eq!(compute_ruleset_layout(0, false, false), (0, 0, 0));

        // L2 (ABI 1..3): 8-byte attr, no net/scope
        let (fs1, sc1, sz1) = compute_ruleset_layout(1, false, false);
        assert_eq!(sz1, 8);
        assert_eq!(sc1, 0);
        assert_eq!(fs1 & LANDLOCK_ACCESS_FS_REFER, 0);

        let (fs3, sc3, sz3) = compute_ruleset_layout(3, false, false);
        assert_eq!(sz3, 8);
        assert_eq!(sc3, 0);
        assert_ne!(fs3 & LANDLOCK_ACCESS_FS_REFER, 0);
        assert_ne!(fs3 & LANDLOCK_ACCESS_FS_TRUNCATE, 0);
        assert_eq!(fs3 & LANDLOCK_ACCESS_FS_IOCTL_DEV, 0);

        // L2 (ABI 4..5): 16-byte attr
        let (fs5, sc5, sz5) = compute_ruleset_layout(5, false, false);
        assert_eq!(sz5, 16);
        assert_eq!(sc5, 0);
        assert_ne!(fs5 & LANDLOCK_ACCESS_FS_IOCTL_DEV, 0);

        // L3 shared anchor (ABI 6+): 24-byte attr with SCOPE_SIGNAL | SCOPE_ABSTRACT_UNIX_SOCKET
        let (fs6, sc6, sz6) = compute_ruleset_layout(6, true, true);
        assert_eq!(sz6, 24);
        assert_eq!(
            sc6,
            LANDLOCK_SCOPE_SIGNAL | LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET
        );

        // L3 Tier 2 PID_NS child (ABI 6+): 24-byte attr with SCOPE_ABSTRACT_UNIX_SOCKET only
        let (_fs6p, sc6p, sz6p) = compute_ruleset_layout(6, false, true);
        assert_eq!(sz6p, 24);
        assert_eq!(sc6p, LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET);

        // Verify /proc ro_rights strictly has 0 write/truncate permission and rw_rights blocks device creation
        let ro_rights = (LANDLOCK_ACCESS_FS_READ_DIR | LANDLOCK_ACCESS_FS_READ_FILE) & fs6;
        assert_eq!(ro_rights & LANDLOCK_ACCESS_FS_WRITE_FILE, 0);
        assert_eq!(ro_rights & LANDLOCK_ACCESS_FS_TRUNCATE, 0);
        let rw_rights = fs6 & !(LANDLOCK_ACCESS_FS_MAKE_CHAR | LANDLOCK_ACCESS_FS_MAKE_BLOCK);
        assert_eq!(rw_rights & LANDLOCK_ACCESS_FS_MAKE_CHAR, 0);
        assert_eq!(rw_rights & LANDLOCK_ACCESS_FS_MAKE_BLOCK, 0);
    }
}
