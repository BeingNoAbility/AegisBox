//! Container system language (`guestLocale`) allowlist normalization and rootfs availability probe.
//! Pure Rust (zero `libc` / `std::os::unix`) so unit tests run identically on Windows and Linux hosts.

use std::fs;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

pub const DEFAULT_LOCALE: &str = "C.UTF-8";
pub const LOCALE_ZH_CN: &str = "zh_CN.UTF-8";
pub const LANGUAGE_ZH_CN: &str = "zh_CN:zh";
pub const MUSL_LOCPATH_DEFAULT: &str = "/usr/share/i18n/locales/musl";

const GLIBC_LOCALE_ARCHIVE_MAGIC: u32 = 0xde02_0109;
const GLIBC_LOCARHEAD_LEN: usize = 56;
const MAX_LOCALE_ARCHIVE_STRINGS_READ: usize = 4 * 1024 * 1024;

/// Strictly allowlist requested guest locale values after trimming whitespace.
pub fn normalize_guest_locale(raw: Option<&str>) -> Option<&'static str> {
    match raw.map(str::trim) {
        Some(DEFAULT_LOCALE) => Some(DEFAULT_LOCALE),
        Some(LOCALE_ZH_CN) => Some(LOCALE_ZH_CN),
        _ => None,
    }
}

/// Effective locale environment resolved against a container rootfs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ResolvedGuestLocale {
    pub lang: &'static str,
    pub language: Option<&'static str>,
    pub musl_locpath: Option<&'static str>,
    pub degraded: bool,
}

impl Default for ResolvedGuestLocale {
    fn default() -> Self {
        Self {
            lang: DEFAULT_LOCALE,
            language: None,
            musl_locpath: None,
            degraded: false,
        }
    }
}

fn is_musl_rootfs(root: &Path) -> bool {
    for rel in ["lib", "usr/lib"] {
        let Ok(entries) = fs::read_dir(root.join(rel)) else {
            continue;
        };
        for ent in entries.flatten() {
            if let Some(name) = ent.file_name().to_str() {
                if name.starts_with("ld-musl-") && name.ends_with(".so.1") {
                    return true;
                }
            }
        }
    }
    false
}

fn has_glibc_zh_cn_loose_dir(root: &Path) -> bool {
    for rel in [
        "usr/lib/locale/zh_CN.utf8/LC_CTYPE",
        "usr/lib/locale/zh_CN.UTF-8/LC_CTYPE",
    ] {
        if fs::metadata(root.join(rel))
            .map(|m| m.is_file())
            .unwrap_or(false)
        {
            return true;
        }
    }
    false
}

fn locale_archive_has_zh_cn(archive_path: &Path) -> bool {
    let Ok(mut file) = fs::File::open(archive_path) else {
        return false;
    };
    let mut hdr = [0u8; GLIBC_LOCARHEAD_LEN];
    if file.read_exact(&mut hdr).is_err() {
        return false;
    }
    let magic = u32::from_le_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
    if magic != GLIBC_LOCALE_ARCHIVE_MAGIC {
        return false;
    }
    let string_offset = u32::from_le_bytes([hdr[20], hdr[21], hdr[22], hdr[23]]) as u64;
    let string_used = u32::from_le_bytes([hdr[24], hdr[25], hdr[26], hdr[27]]) as usize;
    let cap = string_used.min(MAX_LOCALE_ARCHIVE_STRINGS_READ);
    if cap == 0 {
        return false;
    }
    if file.seek(SeekFrom::Start(string_offset)).is_err() {
        return false;
    }
    let mut buf = Vec::with_capacity(cap.min(64 * 1024));
    let mut limited = file.take(cap as u64);
    let _ = limited.read_to_end(&mut buf);
    buf.split(|&b| b == 0)
        .any(|entry| entry == b"zh_CN.utf8" || entry == b"zh_CN.UTF-8")
}

/// Resolve the effective guest locale environment against `root`.
///
/// - `None` or `"C.UTF-8"` -> non-degraded `C.UTF-8`.
/// - `"zh_CN.UTF-8"` on musl rootfs (`ld-musl-*.so.1`) -> non-degraded `zh_CN.UTF-8` + `LANGUAGE=zh_CN:zh`
///   (+ `MUSL_LOCPATH` when `/usr/share/i18n/locales/musl` exists as a directory).
/// - `"zh_CN.UTF-8"` on glibc rootfs -> checks loose `LC_CTYPE` dir or bounded `locale-archive` string table;
///   falls back to `C.UTF-8` with `degraded: true` when unavailable.
pub fn resolve_guest_locale_in_root(root: &Path, requested: Option<&str>) -> ResolvedGuestLocale {
    match normalize_guest_locale(requested) {
        None | Some(DEFAULT_LOCALE) => ResolvedGuestLocale::default(),
        Some(LOCALE_ZH_CN) => {
            if is_musl_rootfs(root) {
                let has_musl_dir = fs::metadata(root.join("usr/share/i18n/locales/musl"))
                    .map(|m| m.is_dir())
                    .unwrap_or(false);
                return ResolvedGuestLocale {
                    lang: LOCALE_ZH_CN,
                    language: Some(LANGUAGE_ZH_CN),
                    musl_locpath: if has_musl_dir {
                        Some(MUSL_LOCPATH_DEFAULT)
                    } else {
                        None
                    },
                    degraded: false,
                };
            }
            if has_glibc_zh_cn_loose_dir(root)
                || locale_archive_has_zh_cn(&root.join("usr/lib/locale/locale-archive"))
            {
                ResolvedGuestLocale {
                    lang: LOCALE_ZH_CN,
                    language: Some(LANGUAGE_ZH_CN),
                    musl_locpath: None,
                    degraded: false,
                }
            } else {
                ResolvedGuestLocale {
                    lang: DEFAULT_LOCALE,
                    language: None,
                    musl_locpath: None,
                    degraded: true,
                }
            }
        }
        _ => ResolvedGuestLocale::default(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TMP_SEQ: AtomicU64 = AtomicU64::new(1);

    struct TempRoot(PathBuf);

    impl TempRoot {
        fn new(tag: &str) -> Self {
            let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
            let dir = std::env::temp_dir().join(format!(
                "aegis_locale_ut_{}_{}_{}",
                std::process::id(),
                seq,
                tag
            ));
            let _ = fs::remove_dir_all(&dir);
            fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempRoot {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn build_locale_archive(magic: u32, string_offset: u32, string_used: u32, payload: &[u8]) -> Vec<u8> {
        let mut out = vec![0u8; GLIBC_LOCARHEAD_LEN];
        out[0..4].copy_from_slice(&magic.to_le_bytes());
        out[20..24].copy_from_slice(&string_offset.to_le_bytes());
        out[24..28].copy_from_slice(&string_used.to_le_bytes());
        let off = string_offset as usize;
        if off > out.len() {
            out.resize(off, 0);
        }
        out.extend_from_slice(payload);
        out
    }

    #[test]
    fn normalize_guest_locale_enforces_strict_allowlist() {
        assert_eq!(normalize_guest_locale(Some("C.UTF-8")), Some(DEFAULT_LOCALE));
        assert_eq!(normalize_guest_locale(Some("zh_CN.UTF-8")), Some(LOCALE_ZH_CN));
        assert_eq!(normalize_guest_locale(Some(" zh_CN.UTF-8 \n")), Some(LOCALE_ZH_CN));
        assert_eq!(normalize_guest_locale(Some("  C.UTF-8  ")), Some(DEFAULT_LOCALE));

        for bad in [
            None,
            Some(""),
            Some("   "),
            Some("en_US.UTF-8"),
            Some("zh_CN.utf8"),
            Some("zh_CN.UTF-8;id"),
            Some("zh_CN.UTF-8\0"),
            Some("C.UTF-8$(whoami)"),
            Some("../etc/passwd"),
        ] {
            assert_eq!(normalize_guest_locale(bad), None, "must reject {bad:?}");
        }
    }

    #[test]
    fn default_or_none_returns_non_degraded_c_utf8() {
        let root = TempRoot::new("default");
        assert_eq!(
            resolve_guest_locale_in_root(root.path(), None),
            ResolvedGuestLocale::default()
        );
        assert_eq!(
            resolve_guest_locale_in_root(root.path(), Some("C.UTF-8")),
            ResolvedGuestLocale {
                lang: DEFAULT_LOCALE,
                language: None,
                musl_locpath: None,
                degraded: false,
            }
        );
    }

    #[test]
    fn musl_rootfs_lib_and_usr_lib_detection_with_and_without_locpath() {
        // Case 1: lib/ld-musl-aarch64.so.1 WITHOUT musl locales dir
        let r1 = TempRoot::new("musl_lib");
        fs::create_dir_all(r1.path().join("lib")).unwrap();
        fs::write(r1.path().join("lib/ld-musl-aarch64.so.1"), b"ELF").unwrap();
        assert_eq!(
            resolve_guest_locale_in_root(r1.path(), Some(LOCALE_ZH_CN)),
            ResolvedGuestLocale {
                lang: LOCALE_ZH_CN,
                language: Some(LANGUAGE_ZH_CN),
                musl_locpath: None,
                degraded: false,
            }
        );

        // Case 2: usr/lib/ld-musl-x86_64.so.1 WITH usr/share/i18n/locales/musl directory
        let r2 = TempRoot::new("musl_usr_lib");
        fs::create_dir_all(r2.path().join("usr/lib")).unwrap();
        fs::write(r2.path().join("usr/lib/ld-musl-x86_64.so.1"), b"ELF").unwrap();
        fs::create_dir_all(r2.path().join("usr/share/i18n/locales/musl")).unwrap();
        assert_eq!(
            resolve_guest_locale_in_root(r2.path(), Some(LOCALE_ZH_CN)),
            ResolvedGuestLocale {
                lang: LOCALE_ZH_CN,
                language: Some(LANGUAGE_ZH_CN),
                musl_locpath: Some(MUSL_LOCPATH_DEFAULT),
                degraded: false,
            }
        );

        // Case 3: regular file at usr/share/i18n/locales/musl is NOT treated as a directory
        let r3 = TempRoot::new("musl_file_not_dir");
        fs::create_dir_all(r3.path().join("lib")).unwrap();
        fs::write(r3.path().join("lib/ld-musl-aarch64.so.1"), b"ELF").unwrap();
        fs::create_dir_all(r3.path().join("usr/share/i18n/locales")).unwrap();
        fs::write(r3.path().join("usr/share/i18n/locales/musl"), b"not-a-dir").unwrap();
        assert_eq!(
            resolve_guest_locale_in_root(r3.path(), Some(LOCALE_ZH_CN)).musl_locpath,
            None
        );
    }

    #[test]
    fn glibc_loose_dir_variants_enable_zh_cn() {
        for sub in ["zh_CN.utf8", "zh_CN.UTF-8"] {
            let root = TempRoot::new(sub);
            let dir = root.path().join("usr/lib/locale").join(sub);
            fs::create_dir_all(&dir).unwrap();
            fs::write(dir.join("LC_CTYPE"), b"ctype").unwrap();
            assert_eq!(
                resolve_guest_locale_in_root(root.path(), Some(LOCALE_ZH_CN)),
                ResolvedGuestLocale {
                    lang: LOCALE_ZH_CN,
                    language: Some(LANGUAGE_ZH_CN),
                    musl_locpath: None,
                    degraded: false,
                }
            );
        }
    }

    #[test]
    fn glibc_locale_archive_valid_entries_enable_zh_cn() {
        for payload in [
            b"C.utf8\0en_US.utf8\0zh_CN.utf8\0".as_slice(),
            b"en_US.UTF-8\0zh_CN.UTF-8\0".as_slice(),
        ] {
            let root = TempRoot::new("archive_ok");
            let loc_dir = root.path().join("usr/lib/locale");
            fs::create_dir_all(&loc_dir).unwrap();
            let bytes = build_locale_archive(
                GLIBC_LOCALE_ARCHIVE_MAGIC,
                64,
                payload.len() as u32,
                payload,
            );
            fs::write(loc_dir.join("locale-archive"), bytes).unwrap();
            assert_eq!(
                resolve_guest_locale_in_root(root.path(), Some(LOCALE_ZH_CN)),
                ResolvedGuestLocale {
                    lang: LOCALE_ZH_CN,
                    language: Some(LANGUAGE_ZH_CN),
                    musl_locpath: None,
                    degraded: false,
                }
            );
        }
    }

    #[test]
    fn glibc_locale_archive_malformed_missing_or_oversized_degrades_safely() {
        let degraded = ResolvedGuestLocale {
            lang: DEFAULT_LOCALE,
            language: None,
            musl_locpath: None,
            degraded: true,
        };

        // Empty rootfs -> degraded
        let empty = TempRoot::new("empty");
        assert_eq!(
            resolve_guest_locale_in_root(empty.path(), Some(LOCALE_ZH_CN)),
            degraded
        );

        // Wrong magic
        let r_magic = TempRoot::new("bad_magic");
        fs::create_dir_all(r_magic.path().join("usr/lib/locale")).unwrap();
        let bad_magic = build_locale_archive(0x1234_5678, 64, 11, b"zh_CN.utf8\0");
        fs::write(r_magic.path().join("usr/lib/locale/locale-archive"), bad_magic).unwrap();
        assert_eq!(
            resolve_guest_locale_in_root(r_magic.path(), Some(LOCALE_ZH_CN)),
            degraded
        );

        // Truncated header (< 56 bytes)
        let r_trunc = TempRoot::new("trunc");
        fs::create_dir_all(r_trunc.path().join("usr/lib/locale")).unwrap();
        fs::write(
            r_trunc.path().join("usr/lib/locale/locale-archive"),
            [0x09, 0x01, 0x02, 0xde, 0, 0, 0, 0],
        )
        .unwrap();
        assert_eq!(
            resolve_guest_locale_in_root(r_trunc.path(), Some(LOCALE_ZH_CN)),
            degraded
        );

        // Valid magic, only en_US.utf8 present (and partial substring zh_CN.utf8_extra must NOT match)
        let r_other = TempRoot::new("en_only");
        fs::create_dir_all(r_other.path().join("usr/lib/locale")).unwrap();
        let payload = b"C.utf8\0en_US.utf8\0zh_CN.utf8_extra\0";
        let only_en = build_locale_archive(
            GLIBC_LOCALE_ARCHIVE_MAGIC,
            64,
            payload.len() as u32,
            payload,
        );
        fs::write(r_other.path().join("usr/lib/locale/locale-archive"), only_en).unwrap();
        assert_eq!(
            resolve_guest_locale_in_root(r_other.path(), Some(LOCALE_ZH_CN)),
            degraded
        );

        // Oversized string_used (u32::MAX) with small file containing only en_US.utf8 -> capped, no OOM, degraded
        let r_big = TempRoot::new("oversized");
        fs::create_dir_all(r_big.path().join("usr/lib/locale")).unwrap();
        let oversized = build_locale_archive(
            GLIBC_LOCALE_ARCHIVE_MAGIC,
            64,
            u32::MAX,
            b"en_US.utf8\0",
        );
        fs::write(r_big.path().join("usr/lib/locale/locale-archive"), oversized).unwrap();
        assert_eq!(
            resolve_guest_locale_in_root(r_big.path(), Some(LOCALE_ZH_CN)),
            degraded
        );
    }
}
