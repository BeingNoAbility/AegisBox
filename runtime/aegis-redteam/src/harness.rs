//! Shared test harness, RPC client, and fixtures for `aegis-redteam`.

#![cfg(unix)]

use aegis_proto::{
    oci_uid_block_for_instance, ControlRequest, ControlResponse, DesktopNetworkMode, ExecResult,
    GpuMode, OciLayerSpec, OciRunSpec, PowerProfile, ProbeReport, StartInstanceParams, SudoPolicy,
};
use flate2::write::GzEncoder;
use flate2::Compression;
use sha2::{Digest, Sha256};
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, Read, Write};
use std::os::unix::net::UnixStream;
use std::path::Path;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SuiteFilter {
    All,
    Core,
    Storage,
    Graphics,
    Oci,
    M5a,
}

impl SuiteFilter {
    pub fn parse(s: Option<&str>) -> Self {
        match s.unwrap_or("all").to_ascii_lowercase().as_str() {
            "core" => Self::Core,
            "storage" => Self::Storage,
            "graphics" => Self::Graphics,
            "oci" => Self::Oci,
            "m5a" => Self::M5a,
            _ => Self::All,
        }
    }

    pub fn includes(&self, target: SuiteFilter) -> bool {
        *self == Self::All || *self == target
    }
}

pub struct Client {
    pub reader: BufReader<UnixStream>,
    pub writer: UnixStream,
}

impl Client {
    pub fn rpc(&mut self, req: &ControlRequest) -> Result<ControlResponse, String> {
        let mut s = serde_json::to_string(req).map_err(|e| e.to_string())?;
        s.push('\n');
        self.writer.write_all(s.as_bytes()).map_err(|e| e.to_string())?;
        self.writer.flush().map_err(|e| e.to_string())?;
        let mut line = String::new();
        let n = self.reader.read_line(&mut line).map_err(|e| e.to_string())?;
        if n == 0 {
            return Err("EOF from aegisd".into());
        }
        serde_json::from_str(&line).map_err(|e| format!("bad JSON from aegisd: {e}: {line}"))
    }

    pub fn exec(&mut self, id: u32, lane_b: bool, shell: &str, cmd: &str) -> Result<ExecResult, String> {
        let wrapped = if shell.starts_with("/bin16k/") {
            format!("export PATH=/bin16k:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; {cmd}")
        } else {
            cmd.to_string()
        };
        let resp = self.rpc(&ControlRequest::ExecCommand {
            id,
            lane_b,
            argv: vec![shell.into(), "-c".into(), wrapped],
            cwd: Some("/".into()),
        })?;
        match resp {
            ControlResponse::Ok { exec: Some(e), .. } => Ok(e),
            ControlResponse::Ok { .. } => Err("missing exec result".into()),
            ControlResponse::Err { code, message } => Err(format!("{code}: {message}")),
        }
    }
}

pub struct OciFixture {
    pub oci_img1: String,
    pub vol_path: String,
    pub base_blob: String,
    pub l1_tar: String,
    pub l2_tar: String,
    pub ov_blob_cleanup: Option<String>,
    pub r_bad_sha: ControlResponse,
    pub r_bad_blob: ControlResponse,
    pub r_apply: ControlResponse,
    pub r_fmt_vol: ControlResponse,
}

pub struct RedTeamCtx {
    pub client: Client,
    pub probe: ProbeReport,
    pub aegisd_pid: i32,
    pub token: String,
    pub app_data_dir: String,
    pub oci_cache_dir: String,
    pub oci_vol_dir: String,
    pub work_dir: String,
    pub vault_img_dir: String,
    pub img1: String,
    pub ct1_sock_dir: String,
    pub ct2_sock_dir: String,
    pub helper_dir: String,
    pub tar_path: String,
    pub reuse_img: Option<String>,
    pub overlay_tar: Option<String>,
    pub shell_bin: String,
    pub keep_img: Option<String>,
    pub keep_abox: Option<String>,
    pub import_abox: Option<String>,
    pub results: Vec<(String, bool, String)>,
    pub oci_fixture: Option<OciFixture>,
}

impl RedTeamCtx {
    pub fn record(&mut self, name: &str, ok: bool, detail: String) {
        let tag = if ok { "PASS" } else { "FAIL" };
        println!("[{tag}] {name}: {detail}");
        self.results.push((name.to_string(), ok, detail));
    }

    pub fn desktop_params(
        &self,
        id: u32,
        name: &str,
        image_path: &str,
        host_socket_dir: &str,
    ) -> StartInstanceParams {
        StartInstanceParams {
            id,
            name: name.into(),
            image_path: image_path.into(),
            overlay_delta_path: None,
            host_socket_dir: host_socket_dir.into(),
            memory_limit_mb: Some(512),
            gpu_mode: GpuMode::Track3Software,
            driver_overlay_dir: None,
            app_dns_port: None,
            helper_bin_dir: self.helper_dir.clone(),
            audio_token: None,
            sudo_policy: SudoPolicy::Passwordless,
            sudo_token: None,
            proxy_url: None,
            power_profile: PowerProfile::Balanced,
            net_relay_sock_path: None,
            net_relay_token: None,
            enable_oci_ctl: false,
            oci_ctl_token: None,
            timezone: None,
            tz_posix: None,
            locale: None,
            desktop_network_mode: DesktopNetworkMode::Transparent,
            published_ports: Vec::new(),
            oci: None,
        }
    }

    pub fn oci_params(
        &self,
        id: u32,
        name: &str,
        image_path: &str,
        host_socket_dir: &str,
        oci: OciRunSpec,
    ) -> StartInstanceParams {
        StartInstanceParams {
            id,
            name: name.into(),
            image_path: image_path.into(),
            overlay_delta_path: None,
            host_socket_dir: host_socket_dir.into(),
            memory_limit_mb: Some(128),
            gpu_mode: GpuMode::Track3Software,
            driver_overlay_dir: None,
            app_dns_port: None,
            helper_bin_dir: self.helper_dir.clone(),
            audio_token: None,
            sudo_policy: SudoPolicy::Disabled,
            sudo_token: None,
            proxy_url: None,
            power_profile: PowerProfile::Balanced,
            net_relay_sock_path: None,
            net_relay_token: None,
            enable_oci_ctl: false,
            oci_ctl_token: None,
            timezone: None,
            tz_posix: None,
            locale: None,
            desktop_network_mode: DesktopNetworkMode::default(),
            published_ports: Vec::new(),
            oci: Some(oci),
        }
    }

    /// Lazily create and apply the OCI base image + synthetic whiteout/SUID layers + Named Volume
    /// once so `--suite=oci`, `--suite=m5a`, and `--suite=all` can each run cleanly!
    pub fn ensure_oci_fixture(&mut self) {
        if self.oci_fixture.is_some() {
            return;
        }
        let oci_cache_dir = self.oci_cache_dir.clone();
        let oci_vol_dir = self.oci_vol_dir.clone();
        let _ = fs::create_dir_all(&oci_cache_dir);
        let _ = fs::create_dir_all(&oci_vol_dir);

        let base_sha = sha256_file(&self.tar_path);
        let base_blob = format!("{oci_cache_dir}/{base_sha}");
        fs::copy(&self.tar_path, &base_blob).expect("copy base blob to oci_cache");

        // Synthetic OCI Layer 1: SUID 06755 owned by UID/GID 1000, whiteout target, opaque dir target
        let l1_tar = format!("{oci_cache_dir}/rt_oci_l1.tar.gz");
        let l1_sha = write_oci_layer_gz(
            &l1_tar,
            &[
                ("app/suid_bin", b"SUID_TEST", 1000, 1000, 0o6755),
                ("app/to_delete.txt", b"OLD", 101, 101, 0o644),
                ("var/opq/stale.txt", b"STALE", 101, 101, 0o644),
            ],
        );

        // Synthetic OCI Layer 2: `.wh.to_delete.txt` + `.wh..wh..opq` + `fresh.txt`
        let l2_tar = format!("{oci_cache_dir}/rt_oci_l2.tar.gz");
        let l2_sha = write_oci_layer_gz(
            &l2_tar,
            &[
                ("app/.wh.to_delete.txt", b"", 0, 0, 0o644),
                ("var/opq/.wh..wh..opq", b"", 0, 0, 0o644),
                ("var/opq/fresh.txt", b"AEGIS_M4_OCI_HTTP_OK\n", 0, 0, 0o644),
            ],
        );

        let oci_img1 = format!("{}/oci_101.img", self.vault_img_dir);
        make_sparse_file(&oci_img1, 256 * 1024 * 1024).expect("make oci_101.img");
        let _ = self.client.rpc(&ControlRequest::FormatExt4 {
            image_path: oci_img1.clone(),
            label: "aegisoci101".into(),
            reserved_blocks_pct: 0,
        });

        let (oci_uid_base, _) = oci_uid_block_for_instance(101);

        let r_bad_sha = self
            .client
            .rpc(&ControlRequest::ApplyOciLayers {
                image_path: oci_img1.clone(),
                layers: vec![OciLayerSpec {
                    digest: "sha256:0000000000000000000000000000000000000000000000000000000000000000".into(),
                    blob_path: l1_tar.clone(),
                }],
                inst_id: 101,
                oci_uid_base,
            })
            .expect("bad sha rpc");
        let r_bad_blob = self
            .client
            .rpc(&ControlRequest::ApplyOciLayers {
                image_path: oci_img1.clone(),
                layers: vec![OciLayerSpec {
                    digest: format!("sha256:{base_sha}"),
                    blob_path: self.tar_path.clone(),
                }],
                inst_id: 101,
                oci_uid_base,
            })
            .expect("bad blob path rpc");

        let mut oci_layers = vec![
            OciLayerSpec {
                digest: format!("sha256:{base_sha}"),
                blob_path: base_blob.clone(),
            },
            OciLayerSpec {
                digest: format!("sha256:{l1_sha}"),
                blob_path: l1_tar.clone(),
            },
            OciLayerSpec {
                digest: format!("sha256:{l2_sha}"),
                blob_path: l2_tar.clone(),
            },
        ];
        let mut ov_blob_cleanup: Option<String> = None;
        if let Some(ref ov_tar) = self.overlay_tar {
            let ov_sha = sha256_file(ov_tar);
            let ov_blob = format!("{oci_cache_dir}/{ov_sha}");
            fs::copy(ov_tar, &ov_blob).expect("copy 16k overlay blob");
            oci_layers.push(OciLayerSpec {
                digest: format!("sha256:{ov_sha}"),
                blob_path: ov_blob.clone(),
            });
            ov_blob_cleanup = Some(ov_blob);
        }

        let r_apply = self
            .client
            .rpc(&ControlRequest::ApplyOciLayers {
                image_path: oci_img1.clone(),
                layers: oci_layers,
                inst_id: 101,
                oci_uid_base,
            })
            .expect("apply_oci_layers rpc");

        let vol_path = format!("{oci_vol_dir}/m4_vol.img");
        make_sparse_file(&vol_path, 64 * 1024 * 1024).expect("make m4_vol.img");
        let r_fmt_vol = self
            .client
            .rpc(&ControlRequest::FormatVolume {
                volume_name: "m4_vol".into(),
                volume_image_path: vol_path.clone(),
            })
            .expect("format_volume rpc");

        self.oci_fixture = Some(OciFixture {
            oci_img1,
            vol_path,
            base_blob,
            l1_tar,
            l2_tar,
            ov_blob_cleanup,
            r_bad_sha,
            r_bad_blob,
            r_apply,
            r_fmt_vol,
        });
    }

    pub fn cleanup_oci_fixture(&mut self) {
        if let Some(fix) = self.oci_fixture.take() {
            let _ = fs::remove_file(&fix.vol_path);
            let _ = fs::remove_file(&fix.base_blob);
            let _ = fs::remove_file(&fix.l1_tar);
            let _ = fs::remove_file(&fix.l2_tar);
            if let Some(ob) = fix.ov_blob_cleanup {
                let _ = fs::remove_file(ob);
            }
        }
    }
}

pub fn parse_arg(args: &[String], flag: &str) -> Option<String> {
    let prefix = format!("{flag}=");
    for i in 0..args.len() {
        if args[i] == flag && i + 1 < args.len() {
            return Some(args[i + 1].clone());
        }
        if let Some(rest) = args[i].strip_prefix(&prefix) {
            return Some(rest.to_string());
        }
    }
    None
}

pub fn find_pid_by_comm(target: &str) -> Option<i32> {
    let rd = fs::read_dir("/proc").ok()?;
    for e in rd.flatten() {
        if let Ok(pid) = e.file_name().to_string_lossy().parse::<i32>() {
            if let Ok(comm) = fs::read_to_string(format!("/proc/{pid}/comm")) {
                if comm.trim() == target {
                    return Some(pid);
                }
            }
        }
    }
    None
}

pub fn pid_alive(pid: i32) -> bool {
    Path::new(&format!("/proc/{pid}")).exists()
}

pub fn count_aegisd_seccomp_fds(aegisd_pid: i32) -> (usize, usize) {
    let mut total = 0usize;
    let mut seccomp = 0usize;
    if let Ok(rd) = fs::read_dir(format!("/proc/{aegisd_pid}/fd")) {
        for e in rd.flatten() {
            total += 1;
            if let Ok(link) = fs::read_link(e.path()) {
                if link.to_string_lossy().contains("seccomp") {
                    seccomp += 1;
                }
            }
        }
    }
    (total, seccomp)
}

pub fn make_sparse_file(path: &str, bytes: u64) -> Result<(), String> {
    if let Some(parent) = Path::new(path).parent() {
        fs::create_dir_all(parent).map_err(|e| format!("mkdir {}: {e}", parent.display()))?;
    }
    let f = OpenOptions::new()
        .create(true)
        .truncate(true)
        .read(true)
        .write(true)
        .open(path)
        .map_err(|e| format!("create sparse {path}: {e}"))?;
    f.set_len(bytes).map_err(|e| format!("set_len {path}: {e}"))?;
    Ok(())
}

pub fn sha256_file(p: &str) -> String {
    let mut f = fs::File::open(p).expect("open for sha256");
    let mut h = Sha256::new();
    let mut b = [0u8; 65536];
    loop {
        let n = f.read(&mut b).unwrap_or(0);
        if n == 0 {
            break;
        }
        h.update(&b[..n]);
    }
    h.finalize().iter().map(|x| format!("{x:02x}")).collect()
}

pub fn write_oci_layer_gz(path: &str, entries: &[(&str, &[u8], u64, u64, u32)]) -> String {
    let out_f = fs::File::create(path).expect("create oci layer gz");
    let enc = GzEncoder::new(out_f, Compression::fast());
    let mut tb = tar::Builder::new(enc);
    for (name, data, uid, gid, mode) in entries {
        let mut hdr = tar::Header::new_gnu();
        hdr.set_size(data.len() as u64);
        hdr.set_uid(*uid);
        hdr.set_gid(*gid);
        hdr.set_mode(*mode);
        hdr.set_cksum();
        tb.append_data(&mut hdr, *name, *data).expect("append tar entry");
    }
    let enc = tb.into_inner().expect("finish tar");
    let _ = enc.finish().expect("finish gz");
    sha256_file(path)
}
