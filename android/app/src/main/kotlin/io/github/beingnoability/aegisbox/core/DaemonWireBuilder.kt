package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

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
)

@Serializable
internal data class UpdateProxyUrlRpc(
    val op: String = "update_proxy_url",
    val id: Int,
    @SerialName("proxy_url") val proxyUrl: String? = null,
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

/**
 * Pure Kotlin JSON wire serializer for every `aegis-proto::ControlRequest` variant.
 * Enables exhaustive JVM golden-contract testing against `runtime/aegis-proto/src/lib.rs`.
 */
object DaemonWireBuilder {
    fun auth(token: String): String = DaemonJson.encodeToString(AuthRpc(token = token))
    fun ping(): String = DaemonJson.encodeToString(SimpleOpRpc("ping"))
    fun probe(): String = DaemonJson.encodeToString(SimpleOpRpc("probe"))
    fun listInstances(): String = DaemonJson.encodeToString(SimpleOpRpc("list_instances"))
    fun listPods(): String = DaemonJson.encodeToString(SimpleOpRpc("list_pods"))
    fun shutdownDaemon(): String = DaemonJson.encodeToString(SimpleOpRpc("shutdown_daemon"))
    fun updateDnsPort(port: Int): String = DaemonJson.encodeToString(UpdateDnsPortRpc(port = port))
    fun stopInstance(id: Int): String = DaemonJson.encodeToString(InstanceIdRpc("stop_instance", id))
    fun freezeInstance(id: Int): String = DaemonJson.encodeToString(InstanceIdRpc("freeze_instance", id))
    fun thawInstance(id: Int): String = DaemonJson.encodeToString(InstanceIdRpc("thaw_instance", id))
    fun trimInstance(id: Int): String = DaemonJson.encodeToString(InstanceIdRpc("trim_instance", id))
    fun stopPresenter(id: Int): String = DaemonJson.encodeToString(InstanceIdRpc("stop_presenter", id))

    fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int = 1): String =
        DaemonJson.encodeToString(
            FormatExt4Rpc(imagePath = imagePath, label = label, reservedBlocksPct = reservedBlocksPct)
        )

    fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int): String =
        DaemonJson.encodeToString(
            ResizeImageRpc(
                target = ResizeTargetWire(kind = "instance_rootfs", id = id, imagePath = imagePath),
                newSizeGb = newSizeGb,
            )
        )

    fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int): String =
        DaemonJson.encodeToString(
            ResizeImageRpc(
                target = ResizeTargetWire(
                    kind = "oci_volume",
                    volumeName = volumeName,
                    volumeImagePath = volumeImagePath,
                ),
                newSizeGb = newSizeGb,
            )
        )

    fun trimInstanceOffline(id: Int, imagePath: String): String =
        DaemonJson.encodeToString(
            TrimImageRpc(
                target = ResizeTargetWire(kind = "instance_rootfs", id = id, imagePath = imagePath),
            )
        )

    fun trimOciVolume(volumeName: String, volumeImagePath: String): String =
        DaemonJson.encodeToString(
            TrimImageRpc(
                target = ResizeTargetWire(
                    kind = "oci_volume",
                    volumeName = volumeName,
                    volumeImagePath = volumeImagePath,
                ),
            )
        )

    fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String): String =
        DaemonJson.encodeToString(ExtractRootfsRpc(imagePath = imagePath, tarPath = tarPath, instId = instId, username = username))

    fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int): String =
        DaemonJson.encodeToString(
            ApplyOciLayersRpc(
                imagePath = imagePath,
                layers = layers.map { (d, p) -> OciLayerSpecWire(d, p) },
                instId = instId,
                ociUidBase = ociUidBase,
            )
        )

    fun formatVolume(volumeName: String, volumeImagePath: String): String =
        DaemonJson.encodeToString(FormatVolumeRpc(volumeName = volumeName, volumeImagePath = volumeImagePath))

    fun startInstance(
        cfg: InstanceConfig,
        dnsPort: Int,
        helperBinDir: String,
        audioToken: String? = null,
        driverOverlayDir: String? = null,
        sudoToken: String? = null,
        proxyUrl: String? = null,
        ociCtlToken: String? = null,
    ): String {
        val enableOciCtl = cfg.enableOciCtl && !ociCtlToken.isNullOrBlank()
        return DaemonJson.encodeToString(
            StartInstanceRpc(
                id = cfg.id,
                name = cfg.name,
                imagePath = cfg.imagePath,
                overlayDeltaPath = if (cfg.hasCheckpoint) cfg.deltaImagePath else null,
                hostSocketDir = cfg.hostSocketDir,
                gpuMode = cfg.gpuMode,
                driverOverlayDir = driverOverlayDir?.takeIf { it.isNotBlank() },
                appDnsPort = dnsPort,
                helperBinDir = helperBinDir,
                audioToken = audioToken?.takeIf { it.isNotBlank() },
                sudoPolicy = cfg.sudoPolicy,
                sudoToken = sudoToken?.takeIf { it.isNotBlank() },
                proxyUrl = proxyUrl?.takeIf { it.isNotBlank() },
                powerProfile = cfg.powerProfile,
                enableOciCtl = enableOciCtl,
                ociCtlToken = if (enableOciCtl) ociCtlToken else null,
            )
        )
    }

    fun startOciContainer(
        cfg: OciContainerConfig,
        dnsPort: Int,
        helperBinDir: String,
        volumePathResolver: (String) -> String,
        resolvedEnv: List<String> = cfg.env,
        proxyUrl: String? = null,
        netRelaySockPath: String? = null,
        netRelayToken: String? = null,
    ): String {
        val hasRelay = !netRelaySockPath.isNullOrBlank() && !netRelayToken.isNullOrBlank()
        val ociSpec = OciRunSpecWire(
            entrypoint = cfg.entrypoint,
            cmd = cfg.cmd,
            env = resolvedEnv,
            workingDir = cfg.workingDir,
            user = cfg.user,
            networkMode = cfg.networkMode,
            ports = cfg.ports.map { OciPortMappingWire(it.hostPort, it.containerPort, it.protocol, it.bindLan) },
            volumes = cfg.volumes.map {
                OciVolumeMountWire(it.volumeName, volumePathResolver(it.volumeName), it.targetPath, it.readOnly)
            },
            ociUidBase = cfg.ociUidBase,
            restartPolicy = cfg.restartPolicy,
            podId = cfg.podId?.takeIf { it.isNotBlank() },
            serviceName = cfg.serviceName?.takeIf { it.isNotBlank() },
            healthcheck = cfg.healthcheck?.let { hc ->
                OciHealthCheckSpecWire(
                    testCmd = hc.testCmd,
                    tcpPort = hc.tcpPort,
                    intervalSecs = hc.intervalSecs,
                    timeoutSecs = hc.timeoutSecs,
                    startPeriodSecs = hc.startPeriodSecs,
                    retries = hc.retries,
                )
            },
        )
        return DaemonJson.encodeToString(
            StartInstanceRpc(
                id = cfg.id,
                name = cfg.name,
                imagePath = cfg.imagePath,
                hostSocketDir = cfg.hostSocketDir,
                memoryLimitMb = cfg.memoryLimitMb.takeIf { it > 0 }?.toLong(),
                gpuMode = "track3_software",
                appDnsPort = dnsPort,
                helperBinDir = helperBinDir,
                sudoPolicy = "disabled",
                proxyUrl = proxyUrl?.takeIf { it.isNotBlank() },
                powerProfile = cfg.powerProfile,
                oci = ociSpec,
                netRelaySockPath = if (hasRelay) netRelaySockPath else null,
                netRelayToken = if (hasRelay) netRelayToken else null,
            )
        )
    }

    fun createPod(
        podId: String,
        name: String,
        dnsPort: Int,
        proxyUrl: String?,
        netRelaySockPath: String?,
        netRelayToken: String?,
    ): String {
        val hasRelay = !netRelaySockPath.isNullOrBlank() && !netRelayToken.isNullOrBlank()
        return DaemonJson.encodeToString(
            CreatePodRpc(
                podId = podId,
                name = name,
                netRelaySockPath = if (hasRelay) netRelaySockPath else null,
                netRelayToken = if (hasRelay) netRelayToken else null,
                proxyUrl = proxyUrl?.takeIf { it.isNotBlank() },
                appDnsPort = dnsPort,
            )
        )
    }

    fun stopPod(podId: String): String = DaemonJson.encodeToString(StopPodRpc(podId = podId))

    fun updateNetRelay(sockPath: String?, token: String?): String {
        val hasBoth = !sockPath.isNullOrBlank() && !token.isNullOrBlank()
        return DaemonJson.encodeToString(
            UpdateNetRelayRpc(
                sockPath = if (hasBoth) sockPath else null,
                token = if (hasBoth) token else null,
            )
        )
    }

    fun updateProxyUrl(id: Int, proxyUrl: String?): String =
        DaemonJson.encodeToString(UpdateProxyUrlRpc(id = id, proxyUrl = proxyUrl?.takeIf { it.isNotBlank() }))

    fun setPowerProfile(id: Int, profile: String): String =
        DaemonJson.encodeToString(SetPowerProfileRpc(id = id, profile = profile))

    fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String? = "/"): String =
        DaemonJson.encodeToString(ExecCommandRpc(id = id, laneB = laneB, argv = argv, cwd = cwd))

    fun execStream(
        id: Int,
        laneB: Boolean,
        argv: List<String>,
        cwd: String? = "/",
        streamSocketPath: String,
        token: String,
        exclusive: Boolean = true,
    ): String = DaemonJson.encodeToString(
        ExecStreamRpc(
            id = id,
            laneB = laneB,
            argv = argv,
            cwd = cwd,
            streamSocketPath = streamSocketPath,
            token = token,
            exclusive = exclusive,
        )
    )

    fun refreshXlorieXkb(id: Int): String =
        DaemonJson.encodeToString(InstanceIdRpc("refresh_xlorie_xkb", id))

    fun openPty(id: Int, ptySocketPath: String, cols: Int, rows: Int, shell: String? = "/bin/sh"): String =
        DaemonJson.encodeToString(OpenPtyRpc(id = id, ptySocketPath = ptySocketPath, cols = cols, rows = rows, shell = shell))

    fun createCheckpoint(deltaPath: String, label: String): String =
        DaemonJson.encodeToString(CreateCheckpointRpc(deltaPath = deltaPath, label = label))

    fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String): String =
        DaemonJson.encodeToString(CommitCheckpointRpc(id = id, imagePath = imagePath, deltaPath = deltaPath))

    fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String =
        DaemonJson.encodeToString(CopyExchangeFileRpc(id = id, hostSrcPath = hostSrcPath, guestFilename = guestFilename))

    fun launchPresenter(
        id: Int,
        displaySockPath: String,
        presenterBin: String,
        width: Int,
        height: Int,
        token: String,
        testPattern: Boolean = false,
        refreshHz: Int? = 60,
    ): String = DaemonJson.encodeToString(
        LaunchPresenterRpc(
            id = id,
            displaySockPath = displaySockPath,
            presenterBin = presenterBin,
            width = width,
            height = height,
            token = token,
            testPattern = testPattern,
            refreshHz = refreshHz,
        )
    )

    fun exportBackup(
        cfg: InstanceConfig,
        backupSockPath: String,
        token: String,
    ): String = DaemonJson.encodeToString(
        ExportBackupRpc(
            id = cfg.id,
            imagePath = cfg.imagePath,
            backupSockPath = backupSockPath,
            token = token,
            name = cfg.name,
            distro = cfg.distro,
            sizeGb = cfg.sizeGb,
            gpuMode = cfg.gpuMode,
            sudoPolicy = cfg.sudoPolicy,
        )
    )

    fun importBackup(imagePath: String, backupSockPath: String, token: String): String =
        DaemonJson.encodeToString(ImportBackupRpc(imagePath = imagePath, backupSockPath = backupSockPath, token = token))

    fun decodeResponse(jsonLine: String): RpcResponseWire =
        DaemonJson.decodeFromString(jsonLine)
}
