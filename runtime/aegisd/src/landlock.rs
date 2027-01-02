//! Linux Landlock LSM enforcement (ABI v1..v6).
//! - Dynamic top-level enumeration: readdir("/") \ {"proc", "sys"} gets full RW rights.
//! - Top-level symlinks (e.g. merged-`/usr` or malicious `/x -> /proc`) are skipped via
//!   `symlink_metadata`, and every rule path is opened strictly with `O_PATH | O_CLOEXEC | O_NOFOLLOW`
//!   plus `fstat` `S_IFLNK` refusal so no symlink can ever bypass `/proc`/`/sys` read-only confinement.
//! - "/" itself gets READ_DIR | READ_FILE | REFER | MAKE_DIR (STRICTLY NO WRITE_FILE).
//! - "/proc" and "/sys" get STRICTLY 0 write permission -> blocks open("/proc/*/mem", O_RDWR) with EACCES.
//! - Because host root is detached after pivot_root, /proc/1/root returns EACCES automatically.
//! - On Landlock ABI >= 6 (GKI 6.12+ / Android 16+): also enables LANDLOCK_SCOPE_SIGNAL
//!   and LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET.

use std::ffi::CString;
use std::fs;
use std::mem::MaybeUninit;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::FileTypeExt;
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd};
use std::path::Path;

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

fn open_path_nofollow(path: &Path) -> std::io::Result<OwnedFd> {
    let cpath = CString::new(path.as_os_str().as_bytes())
        .map_err(|_| std::io::Error::new(std::io::ErrorKind::InvalidInput, "NUL in path"))?;
    // SAFETY: `cpath` is a valid NUL-terminated path string; `open` without `O_CREAT` takes no
    // variadic mode argument and `O_PATH | O_CLOEXEC | O_NOFOLLOW` never follows a final symlink.
    let fd = unsafe {
        libc::open(
            cpath.as_ptr(),
            libc::O_PATH | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if fd < 0 {
        return Err(std::io::Error::last_os_error());
    }
    // SAFETY: `libc::open` succeeded and returned a newly created, exclusively owned FD.
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}

fn add_path_rule_path(
    ruleset_fd: BorrowedFd<'_>,
    path: &Path,
    allowed: u64,
) -> Result<(), String> {
    let path_fd = match open_path_nofollow(path) {
        Ok(fd) => fd,
        Err(err) if err.raw_os_error() == Some(libc::ENOENT) => return Ok(()),
        Err(err) => return Err(format!("open O_PATH {} failed: {err}", path.display())),
    };
    // Defense against TOCTOU symlink replacement between `symlink_metadata` and `open`:
    // Linux `open(symlink, O_PATH | O_NOFOLLOW)` returns an FD to the symlink itself (`S_IFLNK`).
    let mut st = MaybeUninit::<libc::stat>::uninit();
    // SAFETY: `path_fd` is a valid owned `O_PATH` FD (supported by `fstat(2)` since Linux 3.6)
    // and `st` points to writable `libc::stat` storage.
    if unsafe { libc::fstat(path_fd.as_raw_fd(), st.as_mut_ptr()) } != 0 {
        return Err(format!(
            "fstat O_PATH {} failed: {}",
            path.display(),
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: `libc::fstat` returned 0, guaranteeing `st` is fully initialized.
    let st = unsafe { st.assume_init() };
    if (st.st_mode & libc::S_IFMT) == libc::S_IFLNK {
        return Ok(());
    }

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
            "landlock_add_rule({}) failed: {}",
            path.display(),
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

fn create_ruleset(
    abi: i32,
    scope_signal: bool,
    scope_abstract_unix: bool,
) -> Result<(OwnedFd, u64), String> {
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
    Ok((unsafe { OwnedFd::from_raw_fd(raw_ruleset_fd) }, handled_fs))
}

fn rights_for_entry_type(ft: fs::FileType, rw_rights: u64) -> u64 {
    // Note: Landlock ABI v5+ returns EINVAL if LANDLOCK_ACCESS_FS_IOCTL_DEV is requested on a regular file!
    if ft.is_dir() {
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
    }
}

fn populate_root_dir_rules(
    ruleset_fd: BorrowedFd<'_>,
    root_dir: &Path,
    abi: i32,
    handled_fs: u64,
    ro_top_names: &[&str],
) -> Result<(), String> {
    // 1. Root itself: READ_DIR | READ_FILE | REFER | MAKE_DIR (STRICTLY NO WRITE_FILE / NO TRUNCATE!)
    let mut root_rights = LANDLOCK_ACCESS_FS_READ_DIR
        | LANDLOCK_ACCESS_FS_READ_FILE
        | LANDLOCK_ACCESS_FS_MAKE_DIR;
    if abi >= 2 {
        root_rights |= LANDLOCK_ACCESS_FS_REFER;
    }
    root_rights &= handled_fs;

    // 2. Normal top-level dirs (readdir(root) \ ro_top_names):
    //    Full RW (excluding MAKE_CHAR/MAKE_BLOCK so device nodes can't be fabricated!)
    let rw_rights = handled_fs & !(LANDLOCK_ACCESS_FS_MAKE_CHAR | LANDLOCK_ACCESS_FS_MAKE_BLOCK);

    // 3. Protected top-level dirs ("proc", "sys"):
    //    STRICTLY read-only (0 WRITE_FILE -> blocks /proc/*/mem write with EACCES!)
    let ro_rights = (LANDLOCK_ACCESS_FS_READ_DIR | LANDLOCK_ACCESS_FS_READ_FILE) & handled_fs;

    add_path_rule_path(ruleset_fd, root_dir, root_rights)?;

    let entries = fs::read_dir(root_dir)
        .map_err(|e| format!("read_dir({}) for landlock failed: {e}", root_dir.display()))?;
    for ent in entries.flatten() {
        let name_os = ent.file_name();
        let full_path = root_dir.join(&name_os);
        if ro_top_names.iter().any(|ro| name_os == *ro) {
            add_path_rule_path(ruleset_fd, &full_path, ro_rights)?;
        } else {
            // Strictly inspect without following symlinks and skip ALL top-level symlinks
            // (closes bypass where `/x -> /proc` would otherwise receive `rw_rights`; merged-`/usr`
            // links like `/bin -> usr/bin` are already covered by granting `rw_rights` to `/usr`).
            let meta = match fs::symlink_metadata(&full_path) {
                Ok(m) => m,
                Err(_) => continue,
            };
            let ft = meta.file_type();
            if ft.is_symlink() {
                continue;
            }
            let rights = rights_for_entry_type(ft, rw_rights);
            add_path_rule_path(ruleset_fd, &full_path, rights)?;
        }
    }
    Ok(())
}

fn restrict_self(ruleset_fd: BorrowedFd<'_>) -> Result<(), String> {
    // SAFETY: `ruleset_fd` is a live borrowed Landlock ruleset FD and flags == 0 per Landlock UAPI.
    let rc = unsafe { libc::syscall(SYS_LANDLOCK_RESTRICT_SELF, ruleset_fd.as_raw_fd(), 0u32) };
    if rc != 0 {
        return Err(format!(
            "landlock_restrict_self failed: {}",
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
    let (ruleset_fd, handled_fs) = create_ruleset(abi, scope_signal, scope_abstract_unix)?;
    populate_root_dir_rules(
        ruleset_fd.as_fd(),
        Path::new("/"),
        abi,
        handled_fs,
        &["proc", "sys"],
    )?;
    restrict_self(ruleset_fd.as_fd())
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

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn live_linux_kernel_landlock_enforces_rules_and_blocks_symlink_bypass() {
        use std::os::unix::fs::symlink;
        use std::time::{SystemTime, UNIX_EPOCH};

        fn fail_child(code: i32, msg: &[u8]) -> ! {
            // SAFETY: `msg` is a valid static byte slice written to stderr before immediate `_exit`.
            unsafe {
                let _ = libc::write(2, msg.as_ptr().cast::<libc::c_void>(), msg.len());
                libc::_exit(code);
            }
        }
        fn expect_eacces(p: &CString, flags: libc::c_int, mode: libc::c_uint, code: i32, msg: &[u8]) {
            // SAFETY: `p` is a pre-built NUL-terminated CString; `mode` is promoted to `c_uint`.
            let fd = unsafe { libc::open(p.as_ptr(), flags, mode) };
            if fd >= 0 {
                // SAFETY: Closing freshly opened `fd`.
                unsafe { libc::close(fd) };
                fail_child(code, msg);
            }
            if std::io::Error::last_os_error().raw_os_error() != Some(libc::EACCES) {
                fail_child(code + 50, msg);
            }
        }
        fn expect_open_ok(p: &CString, flags: libc::c_int, code: i32, msg: &[u8]) -> libc::c_int {
            // SAFETY: `p` is a pre-built NUL-terminated CString (`flags` has no `O_CREAT`).
            let fd = unsafe { libc::open(p.as_ptr(), flags) };
            if fd < 0 {
                fail_child(code, msg);
            }
            fd
        }

        let krel = fs::read_to_string("/proc/sys/kernel/osrelease").unwrap_or_else(|_| "unknown".into());
        let abi = probe_landlock_abi();
        println!("[landlock-live] kernel={} landlock_abi={abi}", krel.trim());
        if abi < 1 {
            println!("[landlock-live] kernel lacks Landlock (abi={abi}); skipping live assertions");
            return;
        }

        let nonce = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_nanos());
        let sandbox = std::env::temp_dir().join(format!("aegis_ll_live_{}_{nonce}", std::process::id()));
        let (rw_dir, ro_dir) = (sandbox.join("rw_dir"), sandbox.join("ro_dir"));
        let (rw_sub, ro_existing) = (rw_dir.join("sub"), ro_dir.join("existing.txt"));
        let (top_file, evil_proc) = (sandbox.join("top_file.txt"), sandbox.join("evil_proc"));
        fs::create_dir_all(&rw_sub).expect("mkdir rw_dir/sub");
        fs::create_dir_all(&ro_dir).expect("mkdir ro_dir");
        fs::write(&ro_existing, b"readonly").expect("write ro_dir/existing.txt");
        fs::write(&top_file, b"init").expect("write top_file.txt");
        symlink("/proc", &evil_proc).expect("symlink evil_proc -> /proc");

        // Build the exact production ruleset BEFORE `fork()` (zero child heap allocations).
        let (ruleset_fd, handled_fs) = create_ruleset(abi, abi >= 6, abi >= 6).expect("create_ruleset");
        populate_root_dir_rules(ruleset_fd.as_fd(), &sandbox, abi, handled_fs, &["ro_dir"])
            .expect("populate_root_dir_rules");
        let rw_rights = handled_fs & !(LANDLOCK_ACCESS_FS_MAKE_CHAR | LANDLOCK_ACCESS_FS_MAKE_BLOCK);
        let ro_rights = (LANDLOCK_ACCESS_FS_READ_DIR | LANDLOCK_ACCESS_FS_READ_FILE) & handled_fs;
        let dev_rights = rw_rights
            & (LANDLOCK_ACCESS_FS_WRITE_FILE
                | LANDLOCK_ACCESS_FS_READ_FILE
                | LANDLOCK_ACCESS_FS_TRUNCATE
                | LANDLOCK_ACCESS_FS_IOCTL_DEV);
        // Also verify TOCTOU `O_NOFOLLOW` + `S_IFLNK` refusal when passing symlink directly.
        add_path_rule_path(ruleset_fd.as_fd(), &evil_proc, rw_rights).expect("skip symlink");
        add_path_rule_path(ruleset_fd.as_fd(), Path::new("/proc"), ro_rights).expect("/proc RO");
        add_path_rule_path(ruleset_fd.as_fd(), Path::new("/dev/null"), dev_rights).expect("/dev/null");

        let to_c = |p: &Path| CString::new(p.as_os_str().as_bytes()).expect("valid CString");
        let rw_hello_c = to_c(&rw_dir.join("hello.txt"));
        let rw_moved_c = to_c(&rw_sub.join("moved.txt"));
        let top_file_c = to_c(&top_file);
        let top_denied_c = to_c(&sandbox.join("top_denied.txt"));
        let ro_denied_c = to_c(&ro_dir.join("denied.txt"));
        let ro_existing_c = to_c(&ro_existing);
        let proc_attr_c = CString::new("/proc/self/attr/current").expect("CString");
        let evil_attr_c = to_c(&evil_proc.join("self/attr/current"));
        let proc_mem_c = CString::new("/proc/self/mem").expect("CString");
        let evil_mem_c = to_c(&evil_proc.join("self/mem"));
        let evil_stat_c = to_c(&evil_proc.join("self/stat"));
        let dev_null_c = CString::new("/dev/null").expect("CString");
        let ruleset_raw = ruleset_fd.as_raw_fd();

        // SAFETY: Child executes strictly async-signal-safe raw `libc` syscalls and exits via `_exit`.
        let child = unsafe { libc::fork() };
        assert!(child >= 0, "fork failed: {}", std::io::Error::last_os_error());
        if child == 0 {
            // SAFETY: Required `PR_SET_NO_NEW_PRIVS` before `landlock_restrict_self`.
            if unsafe { libc::prctl(libc::PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) } != 0 {
                fail_child(10, b"PR_SET_NO_NEW_PRIVS failed\n");
            }
            // SAFETY: `ruleset_raw` is a live Landlock ruleset FD inherited across `fork()`.
            if unsafe { libc::syscall(SYS_LANDLOCK_RESTRICT_SELF, ruleset_raw, 0u32) } != 0 {
                fail_child(11, b"landlock_restrict_self failed\n");
            }

            // (a) Create, write, truncate, cross-subdir rename inside `rw_dir`, and `top_file` RW.
            // SAFETY: Pre-built CString path + static buffer.
            let rw_fd = unsafe {
                libc::open(rw_hello_c.as_ptr(), libc::O_CREAT | libc::O_WRONLY | libc::O_TRUNC, 0o644 as libc::c_uint)
            };
            if rw_fd < 0 { fail_child(12, b"create rw_dir/hello.txt failed\n"); }
            // SAFETY: Valid writable `rw_fd` and static slice.
            let w1 = unsafe { libc::write(rw_fd, b"aegis".as_ptr().cast::<libc::c_void>(), 5) };
            // SAFETY: Closing `rw_fd`.
            unsafe { libc::close(rw_fd) };
            if w1 != 5 { fail_child(13, b"write rw_dir/hello.txt failed\n"); }
            // SAFETY: Both CString paths are valid.
            if unsafe { libc::rename(rw_hello_c.as_ptr(), rw_moved_c.as_ptr()) } != 0 {
                fail_child(14, b"rename inside rw_dir failed\n");
            }
            let tf_fd = expect_open_ok(&top_file_c, libc::O_RDWR | libc::O_TRUNC, 15, b"top_file RW failed\n");
            // SAFETY: Valid writable `tf_fd`.
            let w2 = unsafe { libc::write(tf_fd, b"ok".as_ptr().cast::<libc::c_void>(), 2) };
            // SAFETY: Closing `tf_fd`.
            unsafe { libc::close(tf_fd) };
            if w2 != 2 { fail_child(16, b"write top_file failed\n"); }

            // (b) Root create, `ro_dir` write, `/proc` write, and `evil_proc` symlink bypass MUST return EACCES.
            expect_eacces(&top_denied_c, libc::O_CREAT | libc::O_WRONLY, 0o644, 20, b"root create allowed\n");
            expect_eacces(&ro_denied_c, libc::O_CREAT | libc::O_WRONLY, 0o644, 21, b"ro_dir create allowed\n");
            expect_eacces(&ro_existing_c, libc::O_WRONLY, 0, 22, b"ro_dir write allowed\n");
            // SAFETY: Closing read-only FDs proving both `ro_dir` and `evil_proc -> /proc` resolve cleanly.
            unsafe {
                libc::close(expect_open_ok(&ro_existing_c, libc::O_RDONLY, 23, b"ro_dir read failed\n"));
                libc::close(expect_open_ok(&evil_stat_c, libc::O_RDONLY, 24, b"evil_proc read failed\n"));
            }
            expect_eacces(&proc_attr_c, libc::O_WRONLY, 0, 25, b"/proc/self/attr/current write allowed\n");
            expect_eacces(&evil_attr_c, libc::O_WRONLY, 0, 26, b"evil_proc attr write allowed (bypass!)\n");
            expect_eacces(&proc_mem_c, libc::O_RDWR, 0, 27, b"/proc/self/mem O_RDWR allowed\n");
            expect_eacces(&evil_mem_c, libc::O_RDWR, 0, 28, b"evil_proc mem O_RDWR allowed (bypass!)\n");

            // (c) `/dev/null` open + write MUST succeed.
            let dn_fd = expect_open_ok(&dev_null_c, libc::O_RDWR, 30, b"open /dev/null failed\n");
            // SAFETY: Valid writable `dn_fd` and 1-byte static slice.
            let w3 = unsafe { libc::write(dn_fd, b"x".as_ptr().cast::<libc::c_void>(), 1) };
            // SAFETY: Closing `dn_fd`.
            unsafe { libc::close(dn_fd) };
            if w3 != 1 { fail_child(31, b"write /dev/null failed\n"); }
            // SAFETY: All live Landlock assertions succeeded.
            unsafe { libc::_exit(0) };
        }

        drop(ruleset_fd);
        let mut status: libc::c_int = 0;
        // SAFETY: `child > 0` and `&mut status` is valid writable `c_int` storage.
        let wpid = unsafe { libc::waitpid(child, &mut status, 0) };
        let _ = fs::remove_dir_all(&sandbox);
        assert_eq!(wpid, child, "waitpid failed");
        assert!(
            libc::WIFEXITED(status) && libc::WEXITSTATUS(status) == 0,
            "live Landlock child failed (status={status})"
        );
        println!(
            "[landlock-live] PASS: kernel={} abi={abi} — rw_dir RW/rename OK, top_file OK, /dev/null OK, ro_dir + /proc + evil_proc bypass EACCES",
            krel.trim()
        );
    }
}
