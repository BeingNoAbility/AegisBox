//! aegis-oci: Strictly Opt-In, Non-SUID Controlled OCI CLI Helper for Desktop Linux Instances.
//! Compiled 100% statically with 16KB Bionic (`+crt-static`, `INTERP=0, DT_NEEDED=0`).
//! Connects to `/run/aegis/host/oci-ctl.sock` with `AEGIS_OCI_CTL_TOKEN` for strictly allowlisted
//! operations: `ps`, `inspect`, `health`, `logs`, `stop`, `restart`.
//! ZERO `docker build`, ZERO host mounts, ZERO privilege escalation, ZERO secret env disclosure!

#![cfg_attr(not(test), deny(clippy::unwrap_used, clippy::expect_used, clippy::undocumented_unsafe_blocks))]

#[cfg(unix)]
mod unix_impl {
    use aegis_proto::{OciCtlRequest, OciCtlResponse};
    use std::env;
    use std::io::{BufRead, BufReader, Write};
    use std::os::unix::net::UnixStream;
    use std::time::Duration;

    const DEFAULT_SOCK_PATH: &str = "/run/aegis/host/oci-ctl.sock";

    fn usage() {
        eprintln!(
            "Usage: aegis-oci <command> [args]\n\
             Commands:\n\
               ps [-a|--all]            List OCI containers\n\
               inspect <id|name>        Show non-secret metadata of an OCI container\n\
               health <id|name>         Show live HEALTHCHECK status of an OCI container\n\
               logs <id|name> [--tail N] Print bounded container logs (default 100 lines)\n\
               stop <id|name>           Stop a running OCI container\n\
               restart <id|name>        Restart a running OCI container"
        );
    }

    pub fn run() -> i32 {
        let args: Vec<String> = env::args().skip(1).collect();
        if args.is_empty() || args[0] == "-h" || args[0] == "--help" {
            usage();
            return if args.is_empty() { 2 } else { 0 };
        }

        let action = args[0].to_ascii_lowercase();
        let mut target: Option<String> = None;
        let mut tail_lines: Option<u32> = None;

        match action.as_str() {
            "ps" => {
                for arg in args.iter().skip(1) {
                    match arg.as_str() {
                        "-a" | "--all" => {}
                        "-h" | "--help" => {
                            usage();
                            return 0;
                        }
                        other => {
                            eprintln!("aegis-oci: unknown option '{other}' for 'ps' (supported: -a, --all)");
                            return 2;
                        }
                    }
                }
            }
            "inspect" | "health" | "stop" | "restart" => {
                if args.len() < 2 || args[1].trim().is_empty() {
                    eprintln!("aegis-oci: '{action}' requires <id|name>");
                    return 2;
                }
                target = Some(args[1].trim().to_string());
            }
            "logs" => {
                if args.len() < 2 || args[1].trim().is_empty() {
                    eprintln!("aegis-oci: 'logs' requires <id|name>");
                    return 2;
                }
                target = Some(args[1].trim().to_string());
                let mut i = 2;
                while i < args.len() {
                    if (args[i] == "--tail" || args[i] == "-n") && i + 1 < args.len() {
                        tail_lines = args[i + 1].parse::<u32>().ok();
                        i += 2;
                    } else if let Some(val) = args[i].strip_prefix("--tail=") {
                        tail_lines = val.parse::<u32>().ok();
                        i += 1;
                    } else {
                        i += 1;
                    }
                }
            }
            other => {
                eprintln!("aegis-oci: unsupported command '{other}' (allowed: ps, inspect, health, logs, stop, restart)");
                return 2;
            }
        }

        let token = match env::var("AEGIS_OCI_CTL_TOKEN") {
            Ok(t) if !t.trim().is_empty() => t.trim().to_string(),
            _ => {
                eprintln!("aegis-oci: AEGIS_OCI_CTL_TOKEN is not set (enable OCI CLI in AegisBox instance settings)");
                return 1;
            }
        };
        let sock_path = env::var("AEGIS_OCI_CTL_SOCK")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_SOCK_PATH.to_string());

        let mut stream = match UnixStream::connect(&sock_path) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("aegis-oci: cannot connect to {sock_path}: {e}");
                return 1;
            }
        };
        let _ = stream.set_read_timeout(Some(Duration::from_secs(15)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

        let req = OciCtlRequest {
            token,
            action,
            target,
            tail_lines,
        };
        let mut line = match serde_json::to_string(&req) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("aegis-oci: encode error: {e}");
                return 1;
            }
        };
        line.push('\n');
        if let Err(e) = stream.write_all(line.as_bytes()) {
            eprintln!("aegis-oci: write failed: {e}");
            return 1;
        }

        let mut reader = BufReader::new(stream);
        let mut resp_line = String::new();
        if let Err(e) = reader.read_line(&mut resp_line) {
            eprintln!("aegis-oci: read failed: {e}");
            return 1;
        }
        match serde_json::from_str::<OciCtlResponse>(resp_line.trim()) {
            Ok(resp) => {
                if !resp.output.is_empty() {
                    print!("{}", resp.output);
                    if !resp.output.ends_with('\n') {
                        println!();
                    }
                }
                if resp.ok {
                    0
                } else {
                    if let Some(err) = resp.error {
                        eprintln!("aegis-oci: {err}");
                    }
                    1
                }
            }
            Err(e) => {
                eprintln!("aegis-oci: invalid daemon response: {e}");
                1
            }
        }
    }
}

fn main() {
    #[cfg(unix)]
    std::process::exit(unix_impl::run());
    #[cfg(not(unix))]
    {
        eprintln!("aegis-oci is Linux-only");
        std::process::exit(1);
    }
}
