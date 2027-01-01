//! Desktop Linux (Lane A, non-OCI) compatibility environment helpers.
//!
//! Pure-Rust, zero `libc` / zero `std::os::unix`, so all truth-table and caller-precedence
//! invariants are directly unit-tested on both Windows and Linux hosts.

/// Push `key=value` onto `env` only if no existing entry has an exact key match before `=`.
///
/// Uses `split_once('=')` so similar-prefix keys (e.g. `NO_AT_BRIDGE_EXTRA=1`) never shadow
/// `NO_AT_BRIDGE`, while an explicit empty override (e.g. `ELECTRON_DISABLE_SANDBOX=`) is honored.
pub fn push_env_if_absent(env: &mut Vec<String>, key: &str, value: &str) {
    let exists = env
        .iter()
        .any(|entry| entry.split_once('=').map(|(k, _)| k == key).unwrap_or(false));
    if !exists {
        env.push(format!("{key}={value}"));
    }
}

/// Append desktop Lane A compatibility variables without overwriting caller-supplied `extra_env`.
///
/// - Always adds headless/no-FUSE desktop compat defaults (`GVFS_DISABLE_FUSE`, `NO_AT_BRIDGE`,
///   `APPIMAGE_EXTRACT_AND_RUN`, `MOZ_USE_XINPUT2`).
/// - Conditionally disables Chromium/QtWebEngine sandboxes ONLY when the kernel lacks `USER_NS`
///   or `PID_NS` (`!has_user_ns || !has_pid_ns`).
/// - Intentionally NEVER emits any `WEBKIT_*` overrides.
pub fn append_desktop_compat_env(env: &mut Vec<String>, has_user_ns: bool, has_pid_ns: bool) {
    push_env_if_absent(env, "GVFS_DISABLE_FUSE", "1");
    push_env_if_absent(env, "NO_AT_BRIDGE", "1");
    push_env_if_absent(env, "APPIMAGE_EXTRACT_AND_RUN", "1");
    push_env_if_absent(env, "MOZ_USE_XINPUT2", "1");
    if !has_user_ns || !has_pid_ns {
        push_env_if_absent(env, "ELECTRON_DISABLE_SANDBOX", "1");
        push_env_if_absent(env, "QTWEBENGINE_DISABLE_SANDBOX", "1");
    }
}

#[cfg(test)]
mod tests {
    use super::{append_desktop_compat_env, push_env_if_absent};

    const UNCONDITIONAL: [&str; 4] = [
        "GVFS_DISABLE_FUSE=1",
        "NO_AT_BRIDGE=1",
        "APPIMAGE_EXTRACT_AND_RUN=1",
        "MOZ_USE_XINPUT2=1",
    ];
    const SANDBOX_COMPAT: [&str; 2] = [
        "ELECTRON_DISABLE_SANDBOX=1",
        "QTWEBENGINE_DISABLE_SANDBOX=1",
    ];

    #[test]
    fn truth_table_controls_sandbox_compat_vars_and_never_emits_webkit() {
        let cases = [
            (false, false, true),
            (false, true, true),
            (true, false, true),
            (true, true, false),
        ];

        for (has_user_ns, has_pid_ns, expect_sandbox_vars) in cases {
            let mut env = Vec::new();
            append_desktop_compat_env(&mut env, has_user_ns, has_pid_ns);

            for expected in UNCONDITIONAL {
                assert!(
                    env.iter().any(|e| e == expected),
                    "missing {expected} for ({has_user_ns}, {has_pid_ns})"
                );
            }

            if expect_sandbox_vars {
                assert_eq!(env.len(), 6, "expected 6 vars for ({has_user_ns}, {has_pid_ns})");
                for expected in SANDBOX_COMPAT {
                    assert!(
                        env.iter().any(|e| e == expected),
                        "missing {expected} for ({has_user_ns}, {has_pid_ns})"
                    );
                }
            } else {
                assert_eq!(env.len(), 4, "expected 4 vars for ({has_user_ns}, {has_pid_ns})");
                assert!(
                    !env.iter().any(|e| e.starts_with("ELECTRON_DISABLE_SANDBOX=")),
                    "ELECTRON_DISABLE_SANDBOX must be absent when both USER_NS and PID_NS exist"
                );
                assert!(
                    !env.iter().any(|e| e.starts_with("QTWEBENGINE_DISABLE_SANDBOX=")),
                    "QTWEBENGINE_DISABLE_SANDBOX must be absent when both USER_NS and PID_NS exist"
                );
            }

            assert!(
                !env.iter().any(|e| e.starts_with("WEBKIT_")),
                "WEBKIT_* must never be emitted for ({has_user_ns}, {has_pid_ns})"
            );
        }
    }

    #[test]
    fn push_env_if_absent_preserves_caller_overrides_and_exact_key_matching() {
        let mut env = vec![
            "ELECTRON_DISABLE_SANDBOX=".to_string(),
            "APPIMAGE_EXTRACT_AND_RUN=0".to_string(),
            "NO_AT_BRIDGE_EXTRA=1".to_string(),
            "FOO_BAR=1".to_string(),
        ];

        push_env_if_absent(&mut env, "FOO", "2");
        append_desktop_compat_env(&mut env, false, false);

        assert_eq!(
            env.iter().filter(|e| e.starts_with("ELECTRON_DISABLE_SANDBOX=")).count(),
            1
        );
        assert!(env.iter().any(|e| e == "ELECTRON_DISABLE_SANDBOX="));
        assert_eq!(
            env.iter().filter(|e| e.starts_with("APPIMAGE_EXTRACT_AND_RUN=")).count(),
            1
        );
        assert!(env.iter().any(|e| e == "APPIMAGE_EXTRACT_AND_RUN=0"));
        assert!(env.iter().any(|e| e == "NO_AT_BRIDGE_EXTRA=1"));
        assert!(env.iter().any(|e| e == "NO_AT_BRIDGE=1"));
        assert!(env.iter().any(|e| e == "FOO_BAR=1"));
        assert!(env.iter().any(|e| e == "FOO=2"));
        assert!(env.iter().any(|e| e == "GVFS_DISABLE_FUSE=1"));
        assert!(env.iter().any(|e| e == "MOZ_USE_XINPUT2=1"));
        assert!(env.iter().any(|e| e == "QTWEBENGINE_DISABLE_SANDBOX=1"));
        assert!(!env.iter().any(|e| e.starts_with("WEBKIT_")));
    }
}
