//! CLI argument parser for `aegis-sudo` / `su` invocations.
//! Hard security rule: `su` with any positional username != "root" is ALWAYS rejected with exit 1.

use std::path::Path;

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ParsedInvocation {
    pub(crate) argv: Vec<String>,
    pub(crate) interactive_root_shell: bool,
}

const INTERACTIVE_SHELLS: &[&str] = &["sh", "bash", "ash", "dash", "zsh", "fish", "ksh", "mksh"];

const INTERACTIVE_TUI_COMMANDS: &[&str] = &[
    "vi",
    "vim",
    "nvim",
    "nano",
    "less",
    "more",
    "top",
    "htop",
    "btop",
    "man",
    "passwd",
    "tmux",
    "screen",
    "mc",
    "visudo",
    "dpkg-reconfigure",
];

fn command_basename(cmd: &str) -> &str {
    cmd.rsplit('/').next().unwrap_or(cmd)
}

fn is_interactive_shell_invocation(basename: &str, args: &[String]) -> bool {
    let mut end_of_opts = false;
    let mut i = 0usize;

    while i < args.len() {
        let arg = args[i].as_str();
        if end_of_opts {
            // Any positional argument after `--` or `-` is a script file (non-interactive).
            return false;
        }
        match arg {
            "--" | "-" => {
                end_of_opts = true;
                i += 1;
            }
            "-c" | "--command" | "--version" | "--help" => {
                return false;
            }
            s if s.starts_with("--command=") => {
                return false;
            }
            "-o" | "+o" | "-O" | "+O" | "--rcfile" | "--init-file" | "--init-command" => {
                i += 2;
            }
            "-C" if basename == "fish" => {
                i += 2;
            }
            s if s.starts_with("--") => {
                i += 1;
            }
            s if (s.starts_with('-') || s.starts_with('+')) && s.len() > 1 => {
                let flags = &s[1..];
                if s.starts_with('-') && flags.contains('c') {
                    return false;
                }
                let takes_arg = flags.ends_with('o')
                    || flags.ends_with('O')
                    || (basename == "fish" && s.starts_with('-') && flags.ends_with('C'));
                i += if takes_arg { 2 } else { 1 };
            }
            _ => {
                // Any non-option positional argument indicates a script file (non-interactive).
                return false;
            }
        }
    }

    true
}

/// Decide whether `aegis-sudo` should request a nested PTY from `aegisd` when attached to a
/// foreground TTY.
///
/// Regular non-interactive commands (`sudo id`, `sudo apt update`, `su -c ...`, etc.) MUST use
/// direct FD passthrough (`false`) so `aegisd`'s nested PTY pump does not eagerly drain subsequent
/// lines from outer stdin during multi-line terminal pastes.
pub(crate) fn should_use_nested_pty(
    parsed: &ParsedInvocation,
    env_override: Option<&str>,
) -> bool {
    // Rule 1: Explicit `AEGIS_SUDO_PTY` environment override.
    if let Some(raw) = env_override {
        let normalized = raw.trim();
        if normalized.eq_ignore_ascii_case("1")
            || normalized.eq_ignore_ascii_case("true")
            || normalized.eq_ignore_ascii_case("yes")
        {
            return true;
        }
        if normalized.eq_ignore_ascii_case("0")
            || normalized.eq_ignore_ascii_case("false")
            || normalized.eq_ignore_ascii_case("no")
        {
            return false;
        }
    }

    // Rule 2: Explicit interactive root shell (`su`, `su -`, `sudo -i`, `sudo -s`).
    if parsed.interactive_root_shell {
        return true;
    }

    let Some(cmd) = parsed.argv.first() else {
        return false;
    };
    let basename = command_basename(cmd);

    // Rule 3: Bare interactive shell command (`sudo bash`, `sudo /bin/bash -l`, `sudo sh -i`)
    // without `-c`/`--command`/combined `-*c*` or a positional script file argument.
    if INTERACTIVE_SHELLS.contains(&basename) {
        return is_interactive_shell_invocation(basename, &parsed.argv[1..]);
    }

    // Rule 4: Compact fullscreen interactive TUI / `/dev/tty` whitelist.
    if INTERACTIVE_TUI_COMMANDS.contains(&basename) {
        return true;
    }

    // Rule 5: Everything else runs with direct FD passthrough.
    false
}

fn default_root_shell(has_bash: bool) -> String {
    if has_bash {
        "/bin/bash".into()
    } else {
        "/bin/sh".into()
    }
}

fn is_su_invocation(arg0: &str) -> bool {
    Path::new(arg0)
        .file_name()
        .and_then(|s| s.to_str())
        .map(|name| name == "su")
        .unwrap_or(false)
}

pub(crate) fn parse_invocation(
    arg0: &str,
    raw_args: &[String],
    has_bash: bool,
) -> Result<ParsedInvocation, (i32, String)> {
    if is_su_invocation(arg0) {
        return parse_su_args(raw_args, has_bash);
    }
    parse_sudo_args(raw_args, has_bash)
}

fn parse_su_args(raw_args: &[String], has_bash: bool) -> Result<ParsedInvocation, (i32, String)> {
    let mut target_user: Option<String> = None;
    let mut command: Option<String> = None;
    let mut custom_shell: Option<String> = None;
    let mut extra_args: Vec<String> = Vec::new();
    let mut end_of_opts = false;
    let mut i = 0usize;

    while i < raw_args.len() {
        let arg = &raw_args[i];
        if end_of_opts {
            if target_user.is_none() {
                target_user = Some(arg.clone());
            } else {
                extra_args.push(arg.clone());
            }
            i += 1;
            continue;
        }
        match arg.as_str() {
            "--" => {
                end_of_opts = true;
                i += 1;
            }
            "-" | "-l" | "--login" | "-p" | "-m" | "--preserve-environment" => {
                i += 1;
            }
            "-c" | "--command" => {
                let Some(val) = raw_args.get(i + 1) else {
                    return Err((2, "aegis-su: option '-c' requires a command argument".into()));
                };
                command = Some(val.clone());
                i += 2;
            }
            "-s" | "--shell" => {
                let Some(val) = raw_args.get(i + 1) else {
                    return Err((2, "aegis-su: option '-s' requires a shell argument".into()));
                };
                if val.is_empty() {
                    return Err((2, "aegis-su: shell path must not be empty".into()));
                }
                custom_shell = Some(val.clone());
                i += 2;
            }
            s if s.starts_with("--command=") => {
                command = Some(s["--command=".len()..].to_string());
                i += 1;
            }
            s if s.starts_with("--shell=") => {
                let val = &s["--shell=".len()..];
                if val.is_empty() {
                    return Err((2, "aegis-su: shell path must not be empty".into()));
                }
                custom_shell = Some(val.to_string());
                i += 1;
            }
            s if s.starts_with('-') && s.len() > 1 && !s.starts_with("--") => {
                let bytes = s.as_bytes();
                let mut j = 1usize;
                let mut consumed_next = false;
                while j < bytes.len() {
                    match bytes[j] {
                        b'l' | b'p' | b'm' => j += 1,
                        b'c' => {
                            let rest = &s[j + 1..];
                            if !rest.is_empty() {
                                command = Some(rest.to_string());
                            } else if let Some(val) = raw_args.get(i + 1) {
                                command = Some(val.clone());
                                consumed_next = true;
                            } else {
                                return Err((
                                    2,
                                    "aegis-su: option '-c' requires a command argument".into(),
                                ));
                            }
                            break;
                        }
                        b's' => {
                            let rest = &s[j + 1..];
                            if !rest.is_empty() {
                                custom_shell = Some(rest.to_string());
                            } else if let Some(val) = raw_args.get(i + 1) {
                                if val.is_empty() {
                                    return Err((2, "aegis-su: shell path must not be empty".into()));
                                }
                                custom_shell = Some(val.clone());
                                consumed_next = true;
                            } else {
                                return Err((
                                    2,
                                    "aegis-su: option '-s' requires a shell argument".into(),
                                ));
                            }
                            break;
                        }
                        _ => {
                            return Err((2, format!("aegis-su: unsupported option '{s}'")));
                        }
                    }
                }
                i += if consumed_next { 2 } else { 1 };
            }
            s if s.starts_with("--") => {
                return Err((2, format!("aegis-su: unsupported option '{s}'")));
            }
            _ => {
                if target_user.is_none() {
                    target_user = Some(arg.clone());
                } else {
                    extra_args.push(arg.clone());
                }
                i += 1;
            }
        }
    }

    // HARD SECURITY RULE: never silently escalate non-root usernames to root!
    if let Some(ref user) = target_user {
        if user != "root" {
            return Err((
                1,
                format!(
                    "aegis-su: switching to non-root user '{user}' is not supported; use 'su' or 'sudo' for root."
                ),
            ));
        }
    }
    if !extra_args.is_empty() && command.is_none() {
        return Err((
            2,
            format!(
                "aegis-su: unexpected argument '{}' (use -c '<command>' to run a command)",
                extra_args[0]
            ),
        ));
    }

    let shell = custom_shell.unwrap_or_else(|| default_root_shell(has_bash));
    if let Some(cmd) = command {
        Ok(ParsedInvocation {
            argv: vec![shell, "-c".into(), cmd],
            interactive_root_shell: false,
        })
    } else {
        Ok(ParsedInvocation {
            argv: vec![shell, "-l".into()],
            interactive_root_shell: true,
        })
    }
}

fn parse_sudo_args(raw_args: &[String], has_bash: bool) -> Result<ParsedInvocation, (i32, String)> {
    let mut args = raw_args.to_vec();
    let mut interactive_shell = false;
    while let Some(first) = args.first() {
        match first.as_str() {
            "-i" | "-s" => {
                interactive_shell = true;
                args.remove(0);
            }
            "-E" | "-H" | "-n" => {
                args.remove(0);
            }
            "--" => {
                args.remove(0);
                break;
            }
            _ => break,
        }
    }
    if args.is_empty() {
        if interactive_shell {
            Ok(ParsedInvocation {
                argv: vec![default_root_shell(has_bash), "-l".into()],
                interactive_root_shell: true,
            })
        } else {
            Err((2, "Usage: sudo <command> [args...]".into()))
        }
    } else {
        Ok(ParsedInvocation {
            argv: args,
            interactive_root_shell: false,
        })
    }
}

#[cfg(test)]
mod parse_tests {
    use super::*;

    fn vec_s(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn su_root_and_login_forms_work_with_bash_and_sh_fallback() {
        for args in [
            vec_s(&[]),
            vec_s(&["-"]),
            vec_s(&["-l"]),
            vec_s(&["--login"]),
            vec_s(&["root"]),
            vec_s(&["-", "root"]),
            vec_s(&["-l", "root"]),
            vec_s(&["--login", "root"]),
            vec_s(&["-p", "-m", "--preserve-environment", "-", "root"]),
            vec_s(&["-lp", "root"]),
        ] {
            let with_bash = parse_invocation("/usr/local/bin/su", &args, true).unwrap();
            assert_eq!(with_bash.argv, vec_s(&["/bin/bash", "-l"]));
            assert!(with_bash.interactive_root_shell);

            let no_bash = parse_invocation("su", &args, false).unwrap();
            assert_eq!(no_bash.argv, vec_s(&["/bin/sh", "-l"]));
            assert!(no_bash.interactive_root_shell);
        }
    }

    #[test]
    fn su_command_and_custom_shell_forms() {
        let r1 = parse_invocation("su", &vec_s(&["-c", "id"]), true).unwrap();
        assert_eq!(r1.argv, vec_s(&["/bin/bash", "-c", "id"]));
        assert!(!r1.interactive_root_shell);

        let r2 = parse_invocation("su", &vec_s(&["-", "root", "-c", "whoami"]), false).unwrap();
        assert_eq!(r2.argv, vec_s(&["/bin/sh", "-c", "whoami"]));
        assert!(!r2.interactive_root_shell);

        let r3 = parse_invocation("su", &vec_s(&["-s", "/bin/ash", "root"]), true).unwrap();
        assert_eq!(r3.argv, vec_s(&["/bin/ash", "-l"]));
        assert!(r3.interactive_root_shell);

        let r4 = parse_invocation("su", &vec_s(&["-s", "/bin/ash", "-c", "id"]), true).unwrap();
        assert_eq!(r4.argv, vec_s(&["/bin/ash", "-c", "id"]));
        assert!(!r4.interactive_root_shell);
    }

    #[test]
    fn su_refuses_non_root_usernames_hard() {
        for (args, bad_user) in [
            (vec_s(&["nobody"]), "nobody"),
            (vec_s(&["www-data"]), "www-data"),
            (vec_s(&["-", "nobody"]), "nobody"),
            (vec_s(&["-", "www-data", "-c", "id"]), "www-data"),
            (vec_s(&["-c", "id", "postgres"]), "postgres"),
            (vec_s(&["--", "aegis"]), "aegis"),
        ] {
            let err = parse_invocation("/usr/local/bin/su", &args, true).unwrap_err();
            assert_eq!(err.0, 1);
            assert_eq!(
                err.1,
                format!(
                    "aegis-su: switching to non-root user '{bad_user}' is not supported; use 'su' or 'sudo' for root."
                )
            );
        }
    }

    #[test]
    fn sudo_interactive_and_command_forms() {
        let i_bash = parse_invocation("sudo", &vec_s(&["-i"]), true).unwrap();
        assert_eq!(i_bash.argv, vec_s(&["/bin/bash", "-l"]));
        assert!(i_bash.interactive_root_shell);

        let s_sh = parse_invocation("/run/aegis/bin/aegis-sudo", &vec_s(&["-s"]), false).unwrap();
        assert_eq!(s_sh.argv, vec_s(&["/bin/sh", "-l"]));
        assert!(s_sh.interactive_root_shell);

        let cmd = parse_invocation("sudo", &vec_s(&["-E", "apt", "update"]), true).unwrap();
        assert_eq!(cmd.argv, vec_s(&["apt", "update"]));
        assert!(!cmd.interactive_root_shell);

        assert_eq!(parse_invocation("sudo", &vec_s(&[]), true).unwrap_err().0, 2);
    }

    fn parsed_sudo(args: &[&str]) -> ParsedInvocation {
        parse_invocation("sudo", &vec_s(args), true).unwrap()
    }

    fn parsed_su(args: &[&str]) -> ParsedInvocation {
        parse_invocation("su", &vec_s(args), true).unwrap()
    }

    #[test]
    fn nested_pty_enabled_for_explicit_interactive_root_shells() {
        for parsed in [
            parsed_su(&[]),
            parsed_su(&["-"]),
            parsed_su(&["-l", "root"]),
            parsed_su(&["-s", "/bin/ash", "root"]),
            parsed_sudo(&["-i"]),
            parsed_sudo(&["-s"]),
            parsed_sudo(&["-E", "-i"]),
        ] {
            assert!(
                should_use_nested_pty(&parsed, None),
                "expected nested PTY for {:?}",
                parsed
            );
        }
    }

    #[test]
    fn nested_pty_disabled_for_ordinary_non_interactive_commands() {
        for parsed in [
            parsed_sudo(&["id"]),
            parsed_sudo(&["whoami"]),
            parsed_sudo(&["apt", "update"]),
            parsed_sudo(&["-E", "env"]),
            parsed_sudo(&["chmod", "600", "/etc/hosts"]),
            parsed_sudo(&["tee", "/tmp/out"]),
            parsed_sudo(&["--", "id"]),
            parsed_su(&["-c", "echo hi"]),
            parsed_su(&["-", "root", "-c", "id"]),
            parsed_su(&["-s", "/bin/ash", "-c", "whoami"]),
        ] {
            assert!(
                !should_use_nested_pty(&parsed, None),
                "expected direct FD passthrough (use_pty=false) for {:?}",
                parsed
            );
        }
    }

    #[test]
    fn nested_pty_shell_command_distinguishes_interactive_vs_non_interactive() {
        // Bare / flag-only interactive shells -> true
        for args in [
            &["bash"][..],
            &["/bin/bash", "-l"][..],
            &["/usr/bin/zsh", "-l"][..],
            &["sh", "-i"][..],
            &["ash"][..],
            &["dash", "-i"][..],
            &["fish"][..],
            &["ksh", "-l"][..],
            &["mksh"][..],
            &["bash", "--norc", "--noprofile"][..],
            &["bash", "-o", "vi"][..],
            &["bash", "+o", "history"][..],
            &["bash", "-lo", "vi"][..],
            &["bash", "--rcfile", "/etc/bash.bashrc"][..],
            &["bash", "--init-file", "/tmp/rc"][..],
            &["fish", "-C", "set foo bar"][..],
            &["sh", "--"][..],
        ] {
            let parsed = parsed_sudo(args);
            assert!(
                should_use_nested_pty(&parsed, None),
                "expected nested PTY for interactive shell {:?}",
                args
            );
        }

        // Command-string (`-c` / `--command` / `-*c*`), `--version`/`--help`, or script file -> false
        for args in [
            &["bash", "-c", "id"][..],
            &["bash", "-c", "echo hi"][..],
            &["sh", "-lc", "apt update"][..],
            &["bash", "-ic", "echo"][..],
            &["bash", "-xc", "id"][..],
            &["bash", "-l", "-c", "id"][..],
            &["bash", "--command", "id"][..],
            &["bash", "--command=id"][..],
            &["bash", "--version"][..],
            &["bash", "--help"][..],
            &["bash", "script.sh"][..],
            &["sh", "/tmp/script.sh"][..],
            &["sh", "--", "script.sh"][..],
            &["sh", "--", "-i"][..],
            &["sh", "-", "script.sh"][..],
            &["sh", "-C", "/tmp/script.sh"][..],
            &["bash", "-o", "errexit", "/tmp/script.sh"][..],
            &["bash", "+o", "history", "script.sh"][..],
            &["bash", "-lo", "vi", "script.sh"][..],
            &["bash", "--rcfile", "/etc/bash.bashrc", "script.sh"][..],
            &["fish", "-C", "set foo bar", "script.fish"][..],
        ] {
            let parsed = parsed_sudo(args);
            assert!(
                !should_use_nested_pty(&parsed, None),
                "expected direct FD passthrough for non-interactive shell {:?}",
                args
            );
        }
    }

    #[test]
    fn nested_pty_enabled_for_fullscreen_tui_whitelist() {
        for args in [
            &["vi", "/etc/hosts"][..],
            &["vim", "/etc/hosts"][..],
            &["nvim", "init.lua"][..],
            &["/usr/bin/nano", "foo"][..],
            &["less", "/var/log/syslog"][..],
            &["more", "/etc/os-release"][..],
            &["top"][..],
            &["htop"][..],
            &["btop"][..],
            &["man", "ls"][..],
            &["passwd"][..],
            &["tmux", "attach"][..],
            &["screen", "-r"][..],
            &["mc"][..],
            &["/usr/sbin/visudo"][..],
            &["dpkg-reconfigure", "tzdata"][..],
        ] {
            let parsed = parsed_sudo(args);
            assert!(
                should_use_nested_pty(&parsed, None),
                "expected nested PTY for TUI command {:?}",
                args
            );
        }
    }

    #[test]
    fn nested_pty_env_override_takes_precedence_and_unknown_falls_through() {
        let sudo_id = parsed_sudo(&["id"]);
        let sudo_bash_c = parsed_sudo(&["bash", "-c", "id"]);
        let su_root = parsed_su(&[]);
        let sudo_vim = parsed_sudo(&["vim", "/etc/hosts"]);
        let sudo_bash = parsed_sudo(&["bash"]);

        for truthy in ["1", "true", "TRUE", "True", "yes", "YES", "  yes  "] {
            assert!(should_use_nested_pty(&sudo_id, Some(truthy)));
            assert!(should_use_nested_pty(&sudo_bash_c, Some(truthy)));
        }

        for falsy in ["0", "false", "FALSE", "False", "no", "NO", "  0  "] {
            assert!(!should_use_nested_pty(&su_root, Some(falsy)));
            assert!(!should_use_nested_pty(&sudo_vim, Some(falsy)));
            assert!(!should_use_nested_pty(&sudo_bash, Some(falsy)));
        }

        for unknown in ["", "   ", "auto", "2", "invalid"] {
            assert!(!should_use_nested_pty(&sudo_id, Some(unknown)));
            assert!(!should_use_nested_pty(&sudo_bash_c, Some(unknown)));
            assert!(should_use_nested_pty(&su_root, Some(unknown)));
            assert!(should_use_nested_pty(&sudo_vim, Some(unknown)));
            assert!(should_use_nested_pty(&sudo_bash, Some(unknown)));
        }

        // Defensive check: empty argv without interactive_root_shell returns false.
        let empty = ParsedInvocation {
            argv: Vec::new(),
            interactive_root_shell: false,
        };
        assert!(!should_use_nested_pty(&empty, None));
        assert!(should_use_nested_pty(&empty, Some("1")));
    }
}
