package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Canonical JSON codecs backed by `kotlinx-serialization-json`.
 * - [AegisJson]: strict manifest persistence inside `vault/` (`ignoreUnknownKeys = false`).
 * - [DaemonJson]: IPC wire codec matching `runtime/aegis-proto/src/lib.rs`.
 */
@OptIn(ExperimentalSerializationApi::class)
val AegisJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
    explicitNulls = false
    prettyPrint = true
}

@OptIn(ExperimentalSerializationApi::class)
val DaemonJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
}

@Serializable
data class DistroSpec(
    val id: String,
    val displayName: String,
    val defaultInstanceName: String,
    val approxSizeMb: Int,
    val page16kReady: Boolean,
    val description: String,
)

@Serializable
data class InstanceSshConfig(
    val enabled: Boolean = false,
    val port: Int = 0, // 0 => auto (2200 + id)
    val bindLan: Boolean = false, // false => 127.0.0.1, true => 0.0.0.0 (opt-in)
    val authorizedKeys: List<String> = emptyList(),
)

@Serializable
data class InstanceConfig(
    val id: Int,
    val name: String,
    val distro: String,
    val sizeGb: Int,
    val imagePath: String = "",
    val deltaImagePath: String = "",
    val hasCheckpoint: Boolean = false,
    val hostSocketDir: String = "",
    val gpuMode: String = "auto",
    val driverProfile: String = "",
    val sudoPolicy: String = "passwordless",
    val powerProfile: String = "balanced",
    val autoStart: Boolean = false,
    val enableOciCtl: Boolean = false,
    val desktopProfile: String = "openbox",
    val distroId: String = "",
    val packageMirrorId: String = "",
    val customMirrorUrl: String = "",
    val appliedMirrorKey: String = "",
    val ssh: InstanceSshConfig = InstanceSshConfig(),
    val clipboardSync: Boolean = false,
    val guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    val networkMode: String = "transparent", // "transparent" | "host_shared"
)

@Serializable
data class OciHealthCheckConfig(
    val testCmd: List<String> = emptyList(),
    val tcpPort: Int? = null,
    val intervalSecs: Int = 30,
    val timeoutSecs: Int = 10,
    val startPeriodSecs: Int = 0,
    val retries: Int = 3,
)

@Serializable
data class OciPodRecord(
    val podId: String,
    val name: String,
    val memberIds: List<Int> = emptyList(),
)

@Serializable
data class OciImageRecord(
    val id: String,
    val reference: String,
    val arch: String,
    val configDigest: String,
    val layerDigests: List<String>,
    val entrypoint: List<String>,
    val cmd: List<String>,
    val env: List<String>,
    val workingDir: String,
    val user: String,
    val exposedPorts: List<Int>,
    val totalBytes: Long,
    val healthcheck: OciHealthCheckConfig? = null,
)

@Serializable
data class OciVolumeConfig(
    val name: String,
    val sizeGb: Int,
    val imagePath: String = "",
)

@Serializable
data class OciPortConfig(
    val hostPort: Int,
    val containerPort: Int,
    val protocol: String = "tcp", // "tcp" | "udp"
    val bindLan: Boolean = false, // false -> 127.0.0.1, true -> 0.0.0.0 (opt-in warning)
)

@Serializable
data class OciVolumeMountConfig(
    val volumeName: String,
    val targetPath: String,
    val readOnly: Boolean = false,
)

@Serializable
data class OciContainerConfig(
    val id: Int,
    val name: String,
    val imageRef: String,
    val sizeGb: Int,
    val imagePath: String = "",
    val hostSocketDir: String = "",
    val ociUidBase: Int,
    val entrypoint: List<String> = emptyList(),
    val cmd: List<String> = emptyList(),
    val env: List<String> = emptyList(),
    val workingDir: String = "",
    val user: String = "",
    val networkMode: String = "isolated_net_ns", // "isolated_net_ns" | "host_with_warning"
    val ports: List<OciPortConfig> = emptyList(),
    val volumes: List<OciVolumeMountConfig> = emptyList(),
    val memoryLimitMb: Int = 512, // 0 = auto (65% RAM)
    val powerProfile: String = "server", // "server" | "balanced" | "performance"
    val restartPolicy: String = "no", // "no" | "on_failure" | "unless_stopped"
    val secretEnvKeys: List<String> = emptyList(), // values stored strictly in Keystore OciSecretStore!
    val manuallyStopped: Boolean = false, // Docker `unless-stopped` semantics across reboot
    val podId: String? = null, // M5a explicit Opt-In Pod shared NetNS
    val serviceName: String? = null, // M5a sibling DNS name inside Pod
    val healthcheck: OciHealthCheckConfig? = null, // M5a unified OCI/Compose HEALTHCHECK
)

@Serializable
data class VaultSettings(
    val screenOffFreezeDelaySec: Int = 60,
    val bootAutoStartEnabled: Boolean = false,
    val themeMode: String = "system",
    val desktopAspectMode: String = "auto",
    val desktopDisplayScale: String = "125",
    val desktopInputMode: String = "trackpad",
    val desktopTouchSensitivity: Float = 1.0f,
    val desktopNaturalScroll: Boolean = true,
    val desktopZeroLatencyTap: Boolean = false,
    val desktopThreeFingerTap: String = "middle_click",
    val desktopTouchPinchMode: String = "desktop",
    val desktopAutoCaptureExternalInput: Boolean = false,
    val desktopCutoutSafeArea: Boolean = false,
    val desktopAutoFullscreen: Boolean = false,
    val desktopCanvasOrientation: String = "landscape",
    val desktopFullscreenOrientation: String = "landscape",
    val desktopKeepScreenOn: Boolean = false,
    val desktopHudStyle: String = "edge_tab",
    val desktopHudAnchorEdge: String = "right",
    val desktopHudAnchorYFraction: Float = 0.38f,
    val desktopHudQuickActions: List<String> = emptyList(),
    val terminalFontSizeSp: Int = 13,
    val terminalExtraKeysJson: String = "",
    val desktopExtraKeysJson: String = "",
    val shareExtraKeysLayout: Boolean = false,
    val defaultDistroMirrorId: String = "official",
)

@Serializable
data class BootGuardState(
    val consecutiveUnconfirmed: Int = 0,
    val tripped: Boolean = false,
    val lastAttemptMs: Long = 0L,
    val lastHealthyMs: Long = 0L,
)

/**
 * Exact wire-compatible representation of Rust `aegis_proto::BackupManifest`.
 */
@Serializable
data class BackupManifestDto(
    @SerialName("format_version") val formatVersion: Int = 1,
    @SerialName("aegisbox_version") val aegisboxVersion: String = "",
    val name: String = "",
    val distro: String = "",
    val arch: String = "",
    @SerialName("size_gb") val sizeGb: Int = 4,
    @SerialName("block_size") val blockSize: Int = 4096,
    @SerialName("source_page_size") val sourcePageSize: Long = 4096L,
    @SerialName("gpu_mode") val gpuMode: String = "auto",
    @SerialName("sudo_policy") val sudoPolicy: String = "passwordless",
    @SerialName("rootfs_logical_bytes") val rootfsLogicalBytes: Long = 0L,
    @SerialName("rootfs_allocated_bytes") val rootfsAllocatedBytes: Long = 0L,
    @SerialName("rootfs_sha256") val rootfsSha256: String = "",
    @SerialName("created_utc") val createdUtc: String = "",
)
