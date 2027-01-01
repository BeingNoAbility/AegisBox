package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/* ==================== Wire Request DTOs (exact match to runtime/aegis-proto/src/lib.rs) ==================== */

@Serializable
internal data class SimpleOpRpc(val op: String)

@Serializable
internal data class AuthRpc(val op: String = "auth", val token: String)

@Serializable
internal data class UpdateDnsPortRpc(val op: String = "update_dns_port", val port: Int)

@Serializable
internal data class InstanceIdRpc(val op: String, val id: Int)

@Serializable
internal data class FormatExt4Rpc(
    val op: String = "format_ext4",
    @SerialName("image_path") val imagePath: String,
    val label: String,
    @SerialName("reserved_blocks_pct") val reservedBlocksPct: Int = 1,
)

@Serializable
internal data class ResizeTargetWire(
    val kind: String,
    val id: Int? = null,
    @SerialName("image_path") val imagePath: String? = null,
    @SerialName("volume_name") val volumeName: String? = null,
    @SerialName("volume_image_path") val volumeImagePath: String? = null,
)

@Serializable
internal data class ResizeImageRpc(
    val op: String = "resize_image",
    val target: ResizeTargetWire,
    @SerialName("new_size_gb") val newSizeGb: Int,
)

@Serializable
internal data class TrimImageRpc(
    val op: String = "trim_image",
    val target: ResizeTargetWire,
)

@Serializable
internal data class ExtractRootfsRpc(
    val op: String = "extract_rootfs",
    @SerialName("image_path") val imagePath: String,
    @SerialName("tar_path") val tarPath: String,
    @SerialName("inst_id") val instId: Int,
    val username: String,
)

@Serializable
internal data class OciPortMappingWire(
    @SerialName("host_port") val hostPort: Int,
    @SerialName("container_port") val containerPort: Int,
    val protocol: String = "tcp",
    @SerialName("bind_lan") val bindLan: Boolean = false,
)

@Serializable
internal data class OciVolumeMountWire(
    @SerialName("volume_name") val volumeName: String,
    @SerialName("volume_image_path") val volumeImagePath: String,
    @SerialName("target_path") val targetPath: String,
    @SerialName("read_only") val readOnly: Boolean = false,
)

@Serializable
internal data class OciHealthCheckSpecWire(
    @SerialName("test_cmd") val testCmd: List<String>,
    @SerialName("tcp_port") val tcpPort: Int? = null,
    @SerialName("interval_secs") val intervalSecs: Int = 30,
    @SerialName("timeout_secs") val timeoutSecs: Int = 10,
    @SerialName("start_period_secs") val startPeriodSecs: Int = 0,
    val retries: Int = 3,
)

@Serializable
internal data class OciRunSpecWire(
    val entrypoint: List<String>,
    val cmd: List<String>,
    val env: List<String>,
    @SerialName("working_dir") val workingDir: String,
    val user: String,
    @SerialName("network_mode") val networkMode: String,
    val ports: List<OciPortMappingWire>,
    val volumes: List<OciVolumeMountWire>,
    @SerialName("oci_uid_base") val ociUidBase: Int,
    @SerialName("restart_policy") val restartPolicy: String,
    @SerialName("pod_id") val podId: String? = null,
    @SerialName("service_name") val serviceName: String? = null,
    val healthcheck: OciHealthCheckSpecWire? = null,
)

@Serializable
internal data class StartInstanceRpc(
    val op: String = "start_instance",
    val id: Int,
    val name: String,
    @SerialName("image_path") val imagePath: String,
    @SerialName("overlay_delta_path") val overlayDeltaPath: String? = null,
    @SerialName("host_socket_dir") val hostSocketDir: String,
    @SerialName("memory_limit_mb") val memoryLimitMb: Long? = null,
    @SerialName("gpu_mode") val gpuMode: String,
    @SerialName("driver_overlay_dir") val driverOverlayDir: String? = null,
    @SerialName("app_dns_port") val appDnsPort: Int? = null,
    @SerialName("helper_bin_dir") val helperBinDir: String,
    @SerialName("audio_token") val audioToken: String? = null,
    @SerialName("sudo_policy") val sudoPolicy: String,
    @SerialName("sudo_token") val sudoToken: String? = null,
    @SerialName("proxy_url") val proxyUrl: String? = null,
    @SerialName("power_profile") val powerProfile: String,
    val oci: OciRunSpecWire? = null,
    @SerialName("net_relay_sock_path") val netRelaySockPath: String? = null,
    @SerialName("net_relay_token") val netRelayToken: String? = null,
    @SerialName("enable_oci_ctl") val enableOciCtl: Boolean = false,
    @SerialName("oci_ctl_token") val ociCtlToken: String? = null,
    val timezone: String? = null,
    @SerialName("tz_posix") val tzPosix: String? = null,
    val locale: String? = null,
    @SerialName("desktop_network_mode") val desktopNetworkMode: String? = null,
    @SerialName("published_ports") val publishedPorts: List<OciPortMappingWire>? = null,
)

@Serializable
internal data class ExecCommandRpc(
    val op: String = "exec_command",
    val id: Int,
    @SerialName("lane_b") val laneB: Boolean,
    val argv: List<String>,
    val cwd: String? = null,
)

@Serializable
internal data class ExecStreamRpc(
    val op: String = "exec_stream",
    val id: Int,
    @SerialName("lane_b") val laneB: Boolean,
    val argv: List<String>,
    val cwd: String? = null,
    @SerialName("stream_socket_path") val streamSocketPath: String,
    val token: String,
    val exclusive: Boolean = true,
)

@Serializable
internal data class OpenPtyRpc(
    val op: String = "open_pty",
    val id: Int,
    @SerialName("pty_socket_path") val ptySocketPath: String,
    val cols: Int,
    val rows: Int,
    val shell: String? = null,
)

@Serializable
internal data class CreateCheckpointRpc(
    val op: String = "create_checkpoint",
    @SerialName("delta_path") val deltaPath: String,
    val label: String,
)

@Serializable
internal data class CommitCheckpointRpc(
    val op: String = "commit_checkpoint",
    val id: Int,
    @SerialName("image_path") val imagePath: String,
    @SerialName("delta_path") val deltaPath: String,
)

@Serializable
internal data class CopyExchangeFileRpc(
    val op: String = "copy_exchange_file",
    val id: Int,
    @SerialName("host_src_path") val hostSrcPath: String,
    @SerialName("guest_filename") val guestFilename: String,
)

@Serializable
internal data class ListExchangeFilesRpc(
    val op: String = "list_exchange_files",
    val id: Int,
)

@Serializable
internal data class ExportExchangeFileRpc(
    val op: String = "export_exchange_file",
    val id: Int,
    @SerialName("guest_filename") val guestFilename: String,
    @SerialName("export_sock_path") val exportSockPath: String,
    val token: String,
)

@Serializable
internal data class LaunchPresenterRpc(
    val op: String = "launch_presenter",
    val id: Int,
    @SerialName("display_sock_path") val displaySockPath: String,
    @SerialName("presenter_bin") val presenterBin: String,
    val width: Int,
    val height: Int,
    val token: String,
    @SerialName("test_pattern") val testPattern: Boolean = false,
    @SerialName("refresh_hz") val refreshHz: Int? = null,
    val dpi: Int = 96,
)

@Serializable
internal data class UpdateProxyUrlRpc(
    val op: String = "update_proxy_url",
    val id: Int,
    @SerialName("proxy_url") val proxyUrl: String? = null,
)

@Serializable
internal data class UpdateInstanceLocaleRpc(
    val op: String = "update_instance_locale",
    val id: Int,
    val locale: String? = null,
)

@Serializable
internal data class SetPowerProfileRpc(
    val op: String = "set_power_profile",
    val id: Int,
    val profile: String,
)

@Serializable
internal data class ExportBackupRpc(
    val op: String = "export_backup",
    val id: Int,
    @SerialName("image_path") val imagePath: String,
    @SerialName("backup_sock_path") val backupSockPath: String,
    val token: String,
    val name: String,
    val distro: String,
    @SerialName("size_gb") val sizeGb: Int,
    @SerialName("gpu_mode") val gpuMode: String,
    @SerialName("sudo_policy") val sudoPolicy: String,
)

@Serializable
internal data class ImportBackupRpc(
    val op: String = "import_backup",
    @SerialName("image_path") val imagePath: String,
    @SerialName("backup_sock_path") val backupSockPath: String,
    val token: String,
)

@Serializable
internal data class OciLayerSpecWire(
    val digest: String,
    @SerialName("blob_path") val blobPath: String,
)

@Serializable
internal data class ApplyOciLayersRpc(
    val op: String = "apply_oci_layers",
    @SerialName("image_path") val imagePath: String,
    val layers: List<OciLayerSpecWire>,
    @SerialName("inst_id") val instId: Int,
    @SerialName("oci_uid_base") val ociUidBase: Int,
)

@Serializable
internal data class FormatVolumeRpc(
    val op: String = "format_volume",
    @SerialName("volume_name") val volumeName: String,
    @SerialName("volume_image_path") val volumeImagePath: String,
)

@Serializable
internal data class CreatePodRpc(
    val op: String = "create_pod",
    @SerialName("pod_id") val podId: String,
    val name: String,
    @SerialName("net_relay_sock_path") val netRelaySockPath: String? = null,
    @SerialName("net_relay_token") val netRelayToken: String? = null,
    @SerialName("proxy_url") val proxyUrl: String? = null,
    @SerialName("app_dns_port") val appDnsPort: Int? = null,
)

@Serializable
internal data class StopPodRpc(
    val op: String = "stop_pod",
    @SerialName("pod_id") val podId: String,
)

@Serializable
internal data class UpdateNetRelayRpc(
    val op: String = "update_net_relay",
    @SerialName("sock_path") val sockPath: String? = null,
    val token: String? = null,
)

@Serializable
internal data class UpdateVpnProxyBridgeRpc(
    val op: String = "update_vpn_proxy_bridge",
    @SerialName("sock_path") val sockPath: String? = null,
    val token: String? = null,
)

@Serializable
internal data class UpdateHostNetworkStateRpc(
    val op: String = "update_host_network_state",
    @SerialName("has_ipv6") val hasIpv6: Boolean,
    @SerialName("network_generation") val networkGeneration: Long,
    @SerialName("system_http_proxy") val systemHttpProxy: String? = null,
)

@Serializable
internal data class UpdatePublishedPortsRpc(
    val op: String = "update_published_ports",
    val id: Int,
    val ports: List<OciPortMappingWire>,
)

@Serializable
internal data class SetExternalInputGrabRpc(
    val op: String = "set_external_input_grab",
    @SerialName("instance_id") val instanceId: Int,
    val enabled: Boolean,
    @SerialName("grab_keyboard") val grabKeyboard: Boolean = true,
    @SerialName("grab_mouse") val grabMouse: Boolean = true,
    @SerialName("device_paths") val devicePaths: List<String>? = null,
)

@Serializable
internal data class AttachUsbDeviceRpc(
    val op: String = "attach_usb_device",
    @SerialName("instance_id") val instanceId: Int,
    @SerialName("sysfs_id") val sysfsId: String,
)

@Serializable
internal data class DetachUsbDeviceRpc(
    val op: String = "detach_usb_device",
    @SerialName("instance_id") val instanceId: Int,
    @SerialName("sysfs_id") val sysfsId: String,
    @SerialName("force_kill_holders") val forceKillHolders: Boolean = false,
)
