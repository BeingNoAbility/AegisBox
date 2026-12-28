use serde::{Deserialize, Serialize};

/// Base UID for Lane A container users (AOSP unallocated 60000..89999).
pub const CONTAINER_UID_BASE: u32 = 60000;
/// Explicit unused GID for procfs hidepid=2 so UID 0 / GID 0 cannot silently bypass it.
pub const PROCFS_HIDEPID_GID: u32 = 65533;
/// Nobody/nogroup standard unprivileged sentinel UID/GID.
pub const NOBODY_UID_GID: u32 = 65534;
/// Android AID_INET supplementary GID (allowed for GID syscalls only, never UID).
pub const AID_INET_GID: u32 = 3003;
/// Per-OCI-container UID/GID block size (100 distinct IDs per container, non-overlapping).
pub const OCI_UID_BLOCK_SIZE: u32 = 100;
/// Synthetic Android UserId range (`2000..=19999`) for OCI UID/GID blocks (`200_008_000..=1_999_908_099`).
/// Every ID has `uid % 100_000 in 8000..=8099 (< AID_APP_START 10_000)`, satisfying AOSP `netd.h`
/// `is_system_uid(uid)` (exempt from Android 15+ eBPF `BACKGROUND_MATCH` drops on `aegis0`) while
/// sitting in unassigned `8000..=9996` (`android_filesystem_config.h`) and synthetic UserIds far
/// above Owner (`0`), Work/Private (`10..99`), Samsung (`150`), and OEM Dual-App (`999`).
pub const OCI_SYNTH_USER_BASE: u32 = 2_000;
pub const OCI_SYNTH_USER_SLOTS: u32 = 18_000;
pub const OCI_APPID_OFFSET: u32 = 8_000;
pub const ANDROID_AID_USER_OFFSET: u32 = 100_000;
pub const ANDROID_AID_APP_START: u32 = 10_000;
/// Loopback address bound by aegisd for glibc port-53 DNS forwarding (avoids 127.0.0.1:53 Clash/AdGuard conflict).
pub const DNS_FORWARD_BIND_ADDR: &str = "127.0.53.1:53";
/// Minimum reserved space on host /data: max(8 GiB, 10%).
pub const HOST_DATA_MIN_RESERVE_BYTES: u64 = 8 * 1024 * 1024 * 1024;
pub const HOST_DATA_MIN_RESERVE_PCT: u64 = 10;

/// Compute the deterministic Lane A UID/GID for an instance slot.
pub fn instance_uid(inst_id: u32) -> u32 {
    CONTAINER_UID_BASE.saturating_add(inst_id)
}

/// Compute a deterministic 100-ID Android-safe & `netd`-exempt UID/GID block `[base, max]` for an
/// OCI container using synthetic high UserIds (`200_008_000..=1_999_908_099`, `< i32::MAX`).
/// Every UID satisfies `(uid % 100_000) in 8000..=8099 < AID_APP_START (10_000)`, so Android 15+
/// `netd.c` `is_system_uid(uid)` permits egress over private `CLONE_NEWNET` `aegis0` TUN without
/// touching any host BPF map or `iptables` rule.
pub fn oci_uid_block_for_instance(inst_id: u32) -> (u32, u32) {
    let slot = inst_id.saturating_sub(100) % OCI_SYNTH_USER_SLOTS;
    let base = (OCI_SYNTH_USER_BASE + slot) * ANDROID_AID_USER_OFFSET + OCI_APPID_OFFSET;
    (base, base + OCI_UID_BLOCK_SIZE - 1)
}

/// Strict dual-range allowlist for caller-supplied OCI UID/GID blocks `[uid_base, uid_max]`:
/// 1) New Android 15+ `netd`-exempt synthetic high-UserId blocks (`200_008_000..=1_999_908_099`,
///    exact `appId == 8000..=8099` within a single synthetic UserId `2000..=19999`, `< i32::MAX`).
/// 2) Legacy M4/M4.5 compatibility blocks (`61_000..=88_999`, excluding `65533..=65534`).
/// Hard-rejects User 0 (`8000..9999`), all real Android user/app/work/dual-app UIDs, and `> i32::MAX`.
pub fn is_valid_oci_uid_block(uid_base: u32, uid_max: u32) -> bool {
    if uid_max < uid_base || (uid_max - uid_base) != OCI_UID_BLOCK_SIZE - 1 {
        return false;
    }
    let new_min = OCI_SYNTH_USER_BASE * ANDROID_AID_USER_OFFSET + OCI_APPID_OFFSET;
    let new_max = (OCI_SYNTH_USER_BASE + OCI_SYNTH_USER_SLOTS - 1) * ANDROID_AID_USER_OFFSET
        + OCI_APPID_OFFSET
        + OCI_UID_BLOCK_SIZE
        - 1;
    let is_new_block = uid_base >= new_min
        && uid_max <= new_max
        && (uid_base % ANDROID_AID_USER_OFFSET) == OCI_APPID_OFFSET
        && (uid_base / ANDROID_AID_USER_OFFSET) == (uid_max / ANDROID_AID_USER_OFFSET);

    let is_legacy_block = uid_base >= 61_000
        && uid_max <= 88_999
        && !(uid_base <= NOBODY_UID_GID && uid_max >= PROCFS_HIDEPID_GID);

    is_new_block || is_legacy_block
}

/// Returns true iff a validated OCI UID block satisfies AOSP `netd.h` `is_system_uid(uid)`
/// (`(uid % 100_000) < 10_000`), making it safe for transparent non-`lo` `aegis0` TUN egress on
/// Android 15/16+ devices enforcing eBPF `BACKGROUND_MATCH`. Legacy `61000..=88999` blocks return
/// `false` and automatically keep `HTTP_PROXY` over `127.0.53.2` (`lo`, `ifindex == 1`).
pub fn is_oci_uid_block_tun_safe(uid_base: u32) -> bool {
    let uid_max = uid_base.saturating_add(OCI_UID_BLOCK_SIZE - 1);
    is_valid_oci_uid_block(uid_base, uid_max)
        && (uid_base % ANDROID_AID_USER_OFFSET) < ANDROID_AID_APP_START
        && (uid_max % ANDROID_AID_USER_OFFSET) < ANDROID_AID_APP_START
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
    /// Default M4 mode: isolated `CLONE_NEWNET` (isolates ports + Android abstract Unix sockets even on GKI 5.15)
    /// bridged via `aegisd` `setns(net)` DNS/port-publish/App-UID egress relay (zero host `iptables`).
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

/// M5a (v1.2a): Unified OCI/Compose healthcheck specification (command probe OR TCP port dial).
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
    pub tun_active: bool,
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
    /// (`200_008_000..=1_999_908_000`, or legacy `61000..=88900` skipping `65533..=65534`).
    pub oci_uid_base: u32,
    /// M4.5 (v1.1.x): automatic restart policy enforced inside `aegisd` with backoff + circuit breaker.
    #[serde(default)]
    pub restart_policy: OciRestartPolicy,
    /// M5a (v1.2a): optional explicit Opt-In Pod ID whose shared `pod_net_fd` this container joins.
    #[serde(default)]
    pub pod_id: Option<String>,
    /// M5a (v1.2a): optional Compose service hostname registered inside the Pod's `127.0.53.1:53` DNS -> `127.0.0.1`.
    #[serde(default)]
    pub service_name: Option<String>,
    /// M5a (v1.2a): optional unified OCI / Compose healthcheck configuration.
    #[serde(default)]
    pub healthcheck: Option<OciHealthCheckSpec>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PowerProfile {
    /// Default balanced power: full CPU mask, normal weight, screen-off auto-freeze after idle delay.
    #[default]
    Balanced,
    /// Maximum responsiveness: full CPU mask, elevated CPU weight, no screen-off auto-freeze.
    Performance,
    /// 72h headless background server: efficiency/little core affinity when available, lower CPU weight, no auto-freeze.
    Server,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackupManifest {
    pub format_version: u32,
    pub aegisbox_version: String,
    pub name: String,
    pub distro: String,
    pub arch: String,
    pub size_gb: u32,
    pub block_size: u32,
    pub source_page_size: u64,
    #[serde(default)]
    pub gpu_mode: GpuMode,
    #[serde(default)]
    pub sudo_policy: SudoPolicy,
    pub rootfs_logical_bytes: u64,
    pub rootfs_sha256: String,
    pub created_utc: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum GpuMode {
    /// Automatically choose Track 1 on Adreno KGSL, Track 2 (virglrenderer) on non-Adreno, or Track 3 if GPU disabled.
    #[default]
    Auto,
    /// Track 1: Qualcomm Adreno KGSL (/dev/kgsl-3d0 + /dev/dma_heap) + Turnip/Zink read-only driver overlay.
    Track1AdrenoTurnip,
    /// Track 2: Brand-agnostic upstream virglrenderer (VirGL EGL/GLES + Venus Vulkan) over virgl.sock.
    Track2VirglVenus,
    /// Track 3: Zero-fail CPU llvmpipe software rendering (no host GPU nodes exposed).
    Track3Software,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SecurityTier {
    /// GKI 5.15 (Android 13 or GRF Android 15 on 5.15): no Landlock, no PID_NS.
    L1Stock515,
    /// GKI 6.1-6.6 (Landlock ABI 1..5): Landlock FS + 4-branch SECCOMP_RET_USER_NOTIF.
    L2LandlockFs,
    /// GKI 6.12+ (Landlock ABI >= 6): Landlock FS + SCOPE_SIGNAL + SCOPE_ABSTRACT_UNIX_SOCKET.
    L3LandlockV6,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CgroupProbe {
    pub v2_root: String,
    pub v2_has_kill: bool,
    pub v2_has_freeze: bool,
    pub v2_has_memory: bool,
    pub v2_has_cpuset: bool,
    pub v2_has_cpu: bool,
    pub v1_memcg_root: Option<String>,
    pub v1_cpuset_root: Option<String>,
    pub v1_cpuset_noprefix: bool,
    pub v1_cpuctl_root: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProbeReport {
    pub kernel_release: String,
    pub arch: String,
    pub page_size: u64,
    pub selinux_enforcing: bool,
    pub selinux_label: String,
    pub landlock_abi: i32,
    pub security_tier: SecurityTier,
    pub has_uts_ns: bool,
    pub has_pid_ns: bool,
    pub has_ipc_ns: bool,
    pub has_net_ns: bool,
    #[serde(default)]
    pub has_netns_tun: bool,
    pub has_user_ns: bool,
    pub has_sysvipc: bool,
    pub has_seccomp_unotify: bool,
    pub has_binfmt_misc: bool,
    pub has_kgsl: bool,
    pub has_mali: bool,
    pub has_dma_heap_system: bool,
    pub has_dma_heap_qcom: bool,
    #[serde(default)]
    pub gpu_egl_hardware: String,
    #[serde(default)]
    pub recommended_gpu_mode: GpuMode,
    pub data_total_bytes: u64,
    pub data_avail_bytes: u64,
    pub cgroup: CgroupProbe,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum InstanceState {
    Stopped,
    Running,
    Frozen,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct InstanceSummary {
    pub id: u32,
    pub name: String,
    pub state: InstanceState,
    pub lane_a_uid: u32,
    pub security_tier: SecurityTier,
    pub leader_pid: Option<i32>,
    pub task_count: usize,
    pub memory_bytes: u64,
    #[serde(default)]
    pub overlay_active: bool,
    #[serde(default)]
    pub presenter_pid: Option<i32>,
    #[serde(default)]
    pub xlorie_pid: Option<i32>,
    #[serde(default)]
    pub gpu_mode_active: GpuMode,
    #[serde(default)]
    pub virgl_pid: Option<i32>,
    #[serde(default)]
    pub power_profile: PowerProfile,
    #[serde(default)]
    pub pid_ns_active: bool,
    #[serde(default)]
    pub is_oci: bool,
    #[serde(default)]
    pub oci_network_mode: Option<OciNetworkMode>,
    #[serde(default)]
    pub oci_ports: Vec<OciPortMapping>,
    #[serde(default)]
    pub oci_uid_base: Option<u32>,
    #[serde(default)]
    pub oci_exit_code: Option<i32>,
    #[serde(default)]
    pub oci_restart_count: u32,
    #[serde(default)]
    pub oci_crash_loop: bool,
    #[serde(default)]
    pub oci_pod_id: Option<String>,
    #[serde(default)]
    pub oci_service_name: Option<String>,
    #[serde(default)]
    pub oci_tun_active: bool,
    #[serde(default)]
    pub oci_health_status: Option<OciHealthStatus>,
    #[serde(default)]
    pub oci_health_failing_streak: u32,
    #[serde(default)]
    pub oci_ctl_enabled: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SudoPolicy {
    /// Allow container-internal `aegis-sudo` elevation after SO_PEERCRED + cgroup + env allowlist checks.
    #[default]
    Passwordless,
    /// Require a matching per-session authorization token (`AEGIS_SUDO_TOKEN`) in `SudoProxyRequest.token`.
    RequireToken,
    /// Disable Lane A -> Lane B elevation via `/run/aegis/sudo.sock` entirely.
    Disabled,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StartInstanceParams {
    pub id: u32,
    pub name: String,
    pub image_path: String,
    /// Optional single-layer OverlayFS RW delta image (`base.img` RO + `delta.img` RW).
    #[serde(default)]
    pub overlay_delta_path: Option<String>,
    /// Single empty instance socket directory created by App under /data/user/0/<pkg>/cache/run/ct_<id>/
    pub host_socket_dir: String,
    /// Optional memory cap in MiB (defaults to 65% of RAM if None)
    pub memory_limit_mb: Option<u64>,
    /// Enable optional GPU nodes (/dev/kgsl-3d0 + dma_heap) when present
    pub enable_gpu_passthrough: bool,
    /// Requested GPU acceleration track (Auto / Track1AdrenoTurnip / Track2VirglVenus / Track3Software)
    #[serde(default)]
    pub gpu_mode: GpuMode,
    /// Optional read-only external GPU driver overlay dir (vault/drivers/<profile>/ -> /run/aegis/drivers/)
    #[serde(default)]
    pub driver_overlay_dir: Option<String>,
    /// Optional App-side DNS backend port (127.0.0.1:<port>)
    pub app_dns_port: Option<u16>,
    /// Optional read-only path containing aegis-init, aegis-sudo, libaegis-sysvshm binaries (nativeLibraryDir)
    pub helper_bin_dir: String,
    /// Optional session token for container -> App AAudio bridge (/run/aegis/host/pulse.sock)
    #[serde(default)]
    pub audio_token: Option<String>,
    /// Elevation policy for `/run/aegis/sudo.sock`
    #[serde(default)]
    pub sudo_policy: SudoPolicy,
    /// Optional authorization token required when `sudo_policy == SudoPolicy::RequireToken`
    #[serde(default)]
    pub sudo_token: Option<String>,
    /// Optional App-UID VPN proxy URL (`http://aegis:<token>@127.0.0.1:<port>`)
    #[serde(default)]
    pub proxy_url: Option<String>,
    /// Power / CPU scheduling profile (Balanced / Performance / Server)
    #[serde(default)]
    pub power_profile: PowerProfile,
    /// Tier 2 opt-in: when host kernel supports `CONFIG_PID_NS=y`, boot native `/sbin/init` (`systemd`) as PID 1
    #[serde(default)]
    pub enable_systemd: bool,
    /// M4 (v1.1): optional Hardened Native OCI container specification (`LaneBOciService` + `CLONE_NEWNET` + Named Volumes)
    #[serde(default)]
    pub oci: Option<OciRunSpec>,
    /// M5a (v1.2a): optional App-owned `0700` reverse-connect `AF_UNIX` net relay socket path for `smoltcp` `tun0` outbound.
    #[serde(default)]
    pub net_relay_sock_path: Option<String>,
    /// M5a (v1.2a): 256-bit Keystore-derived mutual auth token for `net_relay_sock_path` (volatile-zeroized in daemon).
    #[serde(default)]
    pub net_relay_token: Option<String>,
    /// M5a (v1.2a): strictly opt-in (default OFF) controlled `/run/aegis/host/oci-ctl.sock` CLI for desktop Linux instances.
    #[serde(default)]
    pub enable_oci_ctl: bool,
    /// M5a (v1.2a): per-instance auth token for `oci-ctl.sock` (`AEGIS_OCI_CTL_TOKEN`, volatile-zeroized on stop).
    #[serde(default)]
    pub oci_ctl_token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub enum ControlRequest {
    Auth {
        token: String,
    },
    Ping,
    Probe,
    ListInstances,
    UpdateDnsPort {
        port: u16,
    },
    FormatExt4 {
        image_path: String,
        label: String,
    },
    ExtractRootfs {
        image_path: String,
        tar_path: String,
        inst_id: u32,
        username: String,
    },
    StartInstance(StartInstanceParams),
    StopInstance {
        id: u32,
    },
    FreezeInstance {
        id: u32,
    },
    ThawInstance {
        id: u32,
    },
    TrimInstance {
        id: u32,
    },
    /// Run a one-shot command inside Lane A (UID 60000+id) or Lane B (UID 0) and capture stdout/stderr
    ExecCommand {
        id: u32,
        lane_b: bool,
        argv: Vec<String>,
        cwd: Option<String>,
    },
    /// Attach an interactive PTY session; daemon connects back to App's PTY socket path
    OpenPty {
        id: u32,
        pty_socket_path: String,
        cols: u16,
        rows: u16,
        shell: Option<String>,
    },
    /// Format & initialize an App-created sparse delta.img for single-layer OverlayFS checkpoint mode
    CreateCheckpoint {
        delta_path: String,
        label: String,
    },
    /// Cold-merge single-layer OverlayFS delta.img changes back into base.img (container must be stopped)
    CommitCheckpoint {
        id: u32,
        image_path: String,
        delta_path: String,
    },
    /// Safely copy a single SAF-staged file into running container's /home/aegis/Exchange/
    CopyExchangeFile {
        id: u32,
        host_src_path: String,
        guest_filename: String,
    },
    /// Launch crash-isolated `aegis-presenter` (libaegis_presenter.so) + headless `Xlorie` (libaegis_xlorie.so)
    LaunchPresenter {
        id: u32,
        display_sock_path: String,
        presenter_bin: String,
        width: u32,
        height: u32,
        token: String,
        #[serde(default)]
        test_pattern: bool,
        #[serde(default)]
        refresh_hz: Option<u32>,
    },
    /// Stop attached `aegis-presenter` for instance `id` (keeps headless `Xlorie` alive across SurfaceView detach/rotation)
    StopPresenter {
        id: u32,
    },
    /// Update App-UID VPN proxy URL for a running instance (applied to newly spawned commands/PTYs)
    UpdateProxyUrl {
        id: u32,
        #[serde(default)]
        proxy_url: Option<String>,
    },
    /// Dynamically adjust CPU scheduling / affinity power profile for a running instance
    SetPowerProfile {
        id: u32,
        profile: PowerProfile,
    },
    /// Stream a stopped instance's sparse ext4 rootfs as a `.abox` (zstd + AGSP + SHA-256) archive to App SAF socket
    ExportBackup {
        id: u32,
        image_path: String,
        backup_sock_path: String,
        token: String,
        name: String,
        distro: String,
        size_gb: u32,
        #[serde(default)]
        gpu_mode: GpuMode,
        #[serde(default)]
        sudo_policy: SudoPolicy,
    },
    /// Stream-restore a `.abox` archive from App SAF socket into an App-preallocated sparse ext4 rootfs
    ImportBackup {
        image_path: String,
        backup_sock_path: String,
        token: String,
    },
    /// M4 (v1.1): Apply verified OCI image layers in-process (pure Rust, inside `pivot_root`'d Mount NS)
    /// with OCI whiteouts, SUID/SGID/device stripping, and Android-safe UID/GID rewrite (`1..=59999 -> 61xxx`).
    ApplyOciLayers {
        image_path: String,
        layers: Vec<OciLayerSpec>,
        inst_id: u32,
        oci_uid_base: u32,
    },
    /// M4 (v1.1): Format an App-preallocated Named Volume (`vault/volumes/<name>.img`) as `ext4 -b 4096`.
    FormatVolume {
        volume_name: String,
        volume_image_path: String,
    },
    /// M5a (v1.2a): Create an explicit Opt-In Pod holding a shared `CLONE_NEWNET` (`pod_net_fd`) + Pod DNS + `tun0`.
    CreatePod {
        pod_id: String,
        name: String,
        #[serde(default)]
        net_relay_sock_path: Option<String>,
        #[serde(default)]
        net_relay_token: Option<String>,
        #[serde(default)]
        proxy_url: Option<String>,
        #[serde(default)]
        app_dns_port: Option<u16>,
    },
    /// M5a (v1.2a): Stop an Opt-In Pod and all member containers cleanly.
    StopPod {
        pod_id: String,
    },
    /// M5a (v1.2a): List active Opt-In Pods.
    ListPods,
    /// M5a (v1.2a): Update daemon's active App `0700` reverse-connect `AF_UNIX` net relay endpoint (for App restart reconnect).
    UpdateNetRelay {
        #[serde(default)]
        sock_path: Option<String>,
        #[serde(default)]
        token: Option<String>,
    },
    ShutdownDaemon,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum ControlResponse {
    Ok {
        #[serde(default)]
        message: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        probe: Option<ProbeReport>,
        #[serde(skip_serializing_if = "Option::is_none")]
        instances: Option<Vec<InstanceSummary>>,
        #[serde(skip_serializing_if = "Option::is_none")]
        exec: Option<ExecResult>,
        #[serde(skip_serializing_if = "Option::is_none")]
        backup_manifest: Option<BackupManifest>,
        #[serde(skip_serializing_if = "Option::is_none")]
        pods: Option<Vec<PodSummary>>,
    },
    Err {
        code: String,
        message: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExecResult {
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
}

/// Request sent from container-internal non-SUID `aegis-sudo` to `aegisd` over `/run/aegis/sudo.sock`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SudoProxyRequest {
    pub argv: Vec<String>,
    pub cwd: String,
    pub env: Vec<String>,
    #[serde(default)]
    pub token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SudoProxyResponse {
    pub ok: bool,
    pub exit_code: i32,
    pub error: Option<String>,
}

/// M5a (v1.2a): Request sent from desktop-container `aegis-oci` CLI to `aegisd` over opt-in
/// `/run/aegis/host/oci-ctl.sock`. Strictly allowlisted: `ps`, `inspect`, `health`, `logs`, `stop`, `restart`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OciCtlRequest {
    pub token: String,
    pub action: String,
    #[serde(default)]
    pub target: Option<String>,
    #[serde(default)]
    pub tail_lines: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OciCtlResponse {
    pub ok: bool,
    #[serde(default)]
    pub output: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// Binary framing for interactive PTY socket (App <-> aegisd):
///   0x01 + u32_be(len) + raw terminal bytes (bidirectional)
///   0x02 + u16_be(cols) + u16_be(rows)      (App -> aegisd resize)
///   0x03 + i32_be(exit_code)                (aegisd -> App exited)
pub const PTY_MSG_DATA: u8 = 0x01;
pub const PTY_MSG_RESIZE: u8 = 0x02;
pub const PTY_MSG_EXIT: u8 = 0x03;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uid_and_security_constants_never_collide_with_android() {
        assert_eq!(instance_uid(1), 60001);
        assert_ne!(instance_uid(1), 1000); // Never AID_SYSTEM!
        assert_eq!(PROCFS_HIDEPID_GID, 65533); // Non-zero unused gid
        assert_eq!(DNS_FORWARD_BIND_ADDR, "127.0.53.1:53");
        assert_eq!(GpuMode::default(), GpuMode::Auto);
    }

    #[test]
    fn oci_uid_blocks_strictly_avoid_android_and_hidepid_ranges() {
        for inst_id in 100..500u32 {
            let (base, max) = oci_uid_block_for_instance(inst_id);
            assert!(is_valid_oci_uid_block(base, max), "invalid block for {inst_id}: {base}..={max}");
            assert!(base >= 200_008_000 && max <= 1_999_908_099);
            assert!(max < i32::MAX as u32);
            assert_eq!(base % ANDROID_AID_USER_OFFSET, OCI_APPID_OFFSET);
            assert_eq!(base / ANDROID_AID_USER_OFFSET, max / ANDROID_AID_USER_OFFSET);
            assert!(is_oci_uid_block_tun_safe(base));
            assert!(!is_allowed_oci_uid(1000, base, max));
            assert!(!is_allowed_oci_uid(8000, base, max));
            assert!(!is_allowed_oci_uid(10001, base, max));
            assert!(!is_allowed_oci_uid(3003, base, max));
            assert!(!is_allowed_oci_uid(PROCFS_HIDEPID_GID, base, max));
            assert!(!is_allowed_oci_uid(90001, base, max));
            assert!(!is_allowed_oci_uid(99_910_000, base, max));
            assert!(is_allowed_oci_uid(0, base, max));
            assert!(is_allowed_oci_uid(NOBODY_UID_GID, base, max));
            assert!(is_allowed_oci_uid(base, base, max));
            assert!(is_allowed_oci_uid(max, base, max));
            assert!(is_allowed_oci_gid(AID_INET_GID, base, max));
            assert!(!is_allowed_oci_gid(PROCFS_HIDEPID_GID, base, max));
        }
        // Check upper-bound slot wraps cleanly and stays < i32::MAX
        let (last_base, last_max) = oci_uid_block_for_instance(100 + OCI_SYNTH_USER_SLOTS - 1);
        assert_eq!((last_base, last_max), (1_999_908_000, 1_999_908_099));
        assert!(is_valid_oci_uid_block(last_base, last_max));
        assert!(is_oci_uid_block_tun_safe(last_base));

        // Legacy M4/M4.5 compatibility blocks remain valid for existing containers, but NOT tun-safe!
        assert!(is_valid_oci_uid_block(61_000, 61_099));
        assert!(!is_oci_uid_block_tun_safe(61_000));
        assert!(is_valid_oci_uid_block(66_000, 66_099));
        assert!(!is_oci_uid_block_tun_safe(66_000));

        // Strict rejections: User 0 8000..8099, real Android users (1, 10, 150, 999), hidepid, misaligned, overflow
        assert!(!is_valid_oci_uid_block(1000, 1099));
        assert!(!is_valid_oci_uid_block(8000, 8099));
        assert!(!is_valid_oci_uid_block(65500, 65599));
        assert!(!is_valid_oci_uid_block(90000, 90099));
        assert!(!is_valid_oci_uid_block(110_000, 110_099));
        assert!(!is_valid_oci_uid_block(1_008_000, 1_008_099));
        assert!(!is_valid_oci_uid_block(15_008_000, 15_008_099));
        assert!(!is_valid_oci_uid_block(99_908_000, 99_908_099));
        assert!(!is_valid_oci_uid_block(99_910_000, 99_910_099));
        assert!(!is_valid_oci_uid_block(200_010_000, 200_010_099));
        assert!(!is_valid_oci_uid_block(200_008_001, 200_008_100));
        assert!(!is_valid_oci_uid_block(2_000_008_000, 2_000_008_099));
        assert!(!is_valid_oci_uid_block(200_008_000, 200_008_050));
    }

    #[test]
    fn control_rpc_roundtrip_json() {
        let req = ControlRequest::ExecCommand {
            id: 1,
            lane_b: true,
            argv: vec!["/bin/sh".into(), "-c".into(), "id".into()],
            cwd: Some("/".into()),
        };
        let raw = serde_json::to_string(&req).unwrap();
        assert!(raw.contains("\"op\":\"exec_command\""));
        let decoded: ControlRequest = serde_json::from_str(&raw).unwrap();
        match decoded {
            ControlRequest::ExecCommand { id, lane_b, argv, .. } => {
                assert_eq!(id, 1);
                assert!(lane_b);
                assert_eq!(argv.len(), 3);
            }
            _ => panic!("wrong variant"),
        }
    }

    #[test]
    fn oci_m45_port_and_restart_policy_serde_backwards_compatible() {
        // v1.1.0 legacy JSON omitting protocol, bind_lan, and restart_policy MUST deserialize cleanly!
        let legacy = r#"{"host_port":18080,"container_port":80}"#;
        let pm: OciPortMapping = serde_json::from_str(legacy).unwrap();
        assert_eq!(pm.host_port, 18080);
        assert_eq!(pm.container_port, 80);
        assert_eq!(pm.protocol, OciPortProtocol::Tcp);
        assert!(!pm.bind_lan);

        let full = OciPortMapping {
            host_port: 15353,
            container_port: 53,
            protocol: OciPortProtocol::Udp,
            bind_lan: true,
        };
        let enc = serde_json::to_string(&full).unwrap();
        let dec: OciPortMapping = serde_json::from_str(&enc).unwrap();
        assert_eq!(dec, full);

        let spec_json = r#"{"oci_uid_base":61000}"#;
        let spec: OciRunSpec = serde_json::from_str(spec_json).unwrap();
        assert_eq!(spec.restart_policy, OciRestartPolicy::No);
        assert!(spec.pod_id.is_none());
        assert!(spec.service_name.is_none());
        assert!(spec.healthcheck.is_none());
    }

    #[test]
    fn oci_m5a_pod_healthcheck_and_ctl_serde_roundtrip() {
        let hc: OciHealthCheckSpec = serde_json::from_str(r#"{"tcp_port":80}"#).unwrap();
        assert_eq!(hc.tcp_port, Some(80));
        assert_eq!(hc.interval_secs, 30);
        assert_eq!(hc.timeout_secs, 10);
        assert_eq!(hc.start_period_secs, 0);
        assert_eq!(hc.retries, 3);

        let req = ControlRequest::CreatePod {
            pod_id: "stack_web".into(),
            name: "Web Stack".into(),
            net_relay_sock_path: Some("/data/user/0/com.aegisbox.app/cache/run/net_relay.sock".into()),
            net_relay_token: None,
            proxy_url: None,
            app_dns_port: Some(5353),
        };
        let raw = serde_json::to_string(&req).unwrap();
        assert!(raw.contains("\"op\":\"create_pod\""));
        let dec: ControlRequest = serde_json::from_str(&raw).unwrap();
        match dec {
            ControlRequest::CreatePod { pod_id, .. } => assert_eq!(pod_id, "stack_web"),
            _ => panic!("expected CreatePod"),
        }

        let ctl = OciCtlRequest {
            token: "tok123".into(),
            action: "ps".into(),
            target: None,
            tail_lines: None,
        };
        let ctl_raw = serde_json::to_string(&ctl).unwrap();
        let ctl_dec: OciCtlRequest = serde_json::from_str(&ctl_raw).unwrap();
        assert_eq!(ctl_dec.action, "ps");
    }
}
