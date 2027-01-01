//! Hardened Native OCI & Opt-In Pod protocol types and UID/GID block validators.

use serde::{Deserialize, Serialize};

use crate::{
    AID_INET_GID, ANDROID_AID_USER_OFFSET, NOBODY_UID_GID, OCI_APPID_OFFSET, OCI_SYNTH_USER_BASE,
    OCI_SYNTH_USER_SLOTS, OCI_UID_BLOCK_SIZE,
};

/// Compute a deterministic 100-ID Android-safe & `netd`-exempt UID/GID block `[base, max]` for an
/// OCI container using synthetic high UserIds (`200_008_000..=1_999_908_099`, `< i32::MAX`).
/// Every UID satisfies `(uid % 100_000) in 8000..=8099 < AID_APP_START (10_000)`, so Android 15+
/// `netd.c` `is_system_uid(uid)` permits egress across all firewall chains without touching any
/// host BPF map or `iptables` rule.
pub fn oci_uid_block_for_instance(inst_id: u32) -> (u32, u32) {
    let slot = inst_id.saturating_sub(100) % OCI_SYNTH_USER_SLOTS;
    let base = (OCI_SYNTH_USER_BASE + slot) * ANDROID_AID_USER_OFFSET + OCI_APPID_OFFSET;
    (base, base + OCI_UID_BLOCK_SIZE - 1)
}

/// Validate that a caller-supplied OCI UID/GID block `[uid_base, uid_max]` sits strictly inside
/// AegisBox's synthetic high-UserId `netd`-exempt range (`200_008_000..=1_999_908_099`, exact
/// `appId == 8000..=8099` within a single synthetic UserId `2000..=19999`, exact width 100, `< i32::MAX`).
/// Hard-rejects User 0 (`8000..8099`), legacy `61000..88999`, all real Android user/app/work/dual-app
/// UIDs, `65533..=65534`, misaligned blocks, and `> i32::MAX`.
pub fn is_valid_oci_uid_block(uid_base: u32, uid_max: u32) -> bool {
    if uid_max < uid_base || (uid_max - uid_base) != OCI_UID_BLOCK_SIZE - 1 {
        return false;
    }
    let new_min = OCI_SYNTH_USER_BASE * ANDROID_AID_USER_OFFSET + OCI_APPID_OFFSET;
    let new_max = (OCI_SYNTH_USER_BASE + OCI_SYNTH_USER_SLOTS - 1) * ANDROID_AID_USER_OFFSET
        + OCI_APPID_OFFSET
        + OCI_UID_BLOCK_SIZE
        - 1;
    uid_base >= new_min
        && uid_max <= new_max
        && (uid_base % ANDROID_AID_USER_OFFSET) == OCI_APPID_OFFSET
        && (uid_base / ANDROID_AID_USER_OFFSET) == (uid_max / ANDROID_AID_USER_OFFSET)
}

/// Check whether a single UID is permitted inside `LaneBOciService` (`0`, `65534`, or `[uid_base..=uid_max]`).
pub fn is_allowed_oci_uid(uid: u32, uid_base: u32, uid_max: u32) -> bool {
    uid == 0 || uid == NOBODY_UID_GID || (uid >= uid_base && uid <= uid_max)
}

/// Check whether a single GID is permitted inside `LaneBOciService` (`0`, `3003`, `65534`, or `[uid_base..=uid_max]`).
pub fn is_allowed_oci_gid(gid: u32, uid_base: u32, uid_max: u32) -> bool {
    gid == 0 || gid == AID_INET_GID || gid == NOBODY_UID_GID || (gid >= uid_base && gid <= uid_max)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OciNetworkMode {
    /// Default isolated `CLONE_NEWNET` (isolates ports + Android abstract Unix sockets even on GKI 5.15)
    /// bridged via `aegisd` AnyIP-`lo` + `TPROXY` + App-minted socket FD broker (zero host `iptables`).
    #[default]
    IsolatedNetNs,
    /// Opt-in host network namespace (displays warning in UI; shares host loopback & abstract sockets on L1/L2).
    HostWithWarning,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum OciPortProtocol {
    #[default]
    Tcp,
    Udp,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OciPortMapping {
    /// Host port (`127.0.0.1:<host_port>` by default, or `0.0.0.0:<host_port>` if `bind_lan == true`; must be >= 1024).
    pub host_port: u16,
    /// Target port inside container (`127.0.0.1:<container_port>`, must be >= 1).
    pub container_port: u16,
    /// Transport protocol (`tcp` default, or `udp`).
    #[serde(default)]
    pub protocol: OciPortProtocol,
    /// Explicit per-port opt-in LAN bind (`0.0.0.0`); defaults to `false` (strictly `127.0.0.1`).
    #[serde(default)]
    pub bind_lan: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OciRestartPolicy {
    /// Never automatically restart when the workload exits.
    #[default]
    No,
    /// Automatically restart on non-zero exit code with exponential backoff (1s..60s) & 5-crash/60s circuit breaker.
    OnFailure,
    /// Automatically restart on any exit until explicitly stopped via `StopInstance` (same backoff & circuit breaker).
    UnlessStopped,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OciVolumeMount {
    /// Safe volume identifier (`^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$`).
    pub volume_name: String,
    /// Confined host path inside `<app_data_dir>/files/vault/volumes/<name>.img`.
    pub volume_image_path: String,
    /// Absolute mount destination inside container (e.g. `/data`, `/var/lib/postgresql/data`).
    pub target_path: String,
    #[serde(default)]
    pub read_only: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OciLayerSpec {
    /// Verified OCI digest (`sha256:<64 hex chars>`).
    pub digest: String,
    /// Confined host blob path inside `<app_data_dir>/files/vault/oci_cache/`.
    pub blob_path: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OciHealthStatus {
    Starting,
    Healthy,
    Unhealthy,
}

fn default_hc_interval() -> u32 {
    30
}
fn default_hc_timeout() -> u32 {
    10
}
fn default_hc_retries() -> u32 {
    3
}

/// Unified OCI/Compose healthcheck specification (command probe OR TCP port dial).
/// Healthcheck ONLY reports status (`Starting`/`Healthy`/`Unhealthy`) and gates `depends_on: service_healthy`;
/// it NEVER auto-kills unhealthy containers!
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OciHealthCheckSpec {
    /// Bounded command probe executed inside the container (empty when using `tcp_port`).
    #[serde(default)]
    pub test_cmd: Vec<String>,
    /// Optional TCP port inside container `127.0.0.1:<port>` (used when `test_cmd` is empty).
    #[serde(default)]
    pub tcp_port: Option<u16>,
    /// Seconds between health probes (clamped 5..=300, default 30).
    #[serde(default = "default_hc_interval")]
    pub interval_secs: u32,
    /// Per-probe execution/dial timeout in seconds (clamped 1..=60, default 10).
    #[serde(default = "default_hc_timeout")]
    pub timeout_secs: u32,
    /// Startup grace period in seconds during which failures keep status `Starting` (0..=600, default 0).
    #[serde(default)]
    pub start_period_secs: u32,
    /// Consecutive failures before transitioning to `Unhealthy` (1..=20, default 3).
    #[serde(default = "default_hc_retries")]
    pub retries: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PodSummary {
    pub pod_id: String,
    pub name: String,
    pub holder_pid: i32,
    pub member_ids: Vec<u32>,
    pub service_hosts: Vec<String>,
    pub transparent_net_active: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OciRunSpec {
    #[serde(default)]
    pub entrypoint: Vec<String>,
    #[serde(default)]
    pub cmd: Vec<String>,
    #[serde(default)]
    pub env: Vec<String>,
    #[serde(default)]
    pub working_dir: String,
    /// OCI `Config.User` (empty / `"0"` / `"root"` / `"nginx"` / `"1000:1000"`).
    #[serde(default)]
    pub user: String,
    #[serde(default)]
    pub network_mode: OciNetworkMode,
    #[serde(default)]
    pub ports: Vec<OciPortMapping>,
    #[serde(default)]
    pub volumes: Vec<OciVolumeMount>,
    /// Base of this container's dedicated 100-ID Android-safe & `netd`-exempt UID/GID block
    /// (`200_008_000..=1_999_908_000`).
    pub oci_uid_base: u32,
    /// Automatic restart policy enforced inside `aegisd` with backoff + circuit breaker.
    #[serde(default)]
    pub restart_policy: OciRestartPolicy,
    /// Optional explicit Opt-In Pod ID whose shared `pod_net_fd` this container joins.
    #[serde(default)]
    pub pod_id: Option<String>,
    /// Optional Compose service hostname registered inside the Pod's `127.0.53.1:53` DNS -> `127.0.0.1`.
    #[serde(default)]
    pub service_name: Option<String>,
    /// Optional unified OCI / Compose healthcheck configuration.
    #[serde(default)]
    pub healthcheck: Option<OciHealthCheckSpec>,
}
