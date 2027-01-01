package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.encodeToString
import java.util.TimeZone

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

    fun computePosixTz(
        tz: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis(),
    ): String = HostTimezoneHelper.computePosixTz(tz, nowMs)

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
        timezone: String? = null,
        tzPosix: String? = null,
        locale: String? = DistroLocaleScripts.normalizeLocale(cfg.guestLocale),
        netRelaySockPath: String? = null,
        netRelayToken: String? = null,
        publishedPorts: List<OciPortConfig> = emptyList(),
    ): String {
        val enableOciCtl = cfg.enableOciCtl && !ociCtlToken.isNullOrBlank()
        val hasRelay = !netRelaySockPath.isNullOrBlank() && !netRelayToken.isNullOrBlank()
        val safeNetMode = InstanceVault.normalizeNetworkMode(cfg.networkMode)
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
                netRelaySockPath = if (hasRelay) netRelaySockPath else null,
                netRelayToken = if (hasRelay) netRelayToken else null,
                enableOciCtl = enableOciCtl,
                ociCtlToken = if (enableOciCtl) ociCtlToken else null,
                timezone = timezone?.takeIf { it.isNotBlank() },
                tzPosix = tzPosix?.takeIf { it.isNotBlank() },
                locale = locale?.takeIf { it.isNotBlank() },
                desktopNetworkMode = safeNetMode,
                publishedPorts = publishedPorts.map {
                    OciPortMappingWire(it.hostPort, it.containerPort, it.protocol, it.bindLan)
                },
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
        timezone: String? = null,
        tzPosix: String? = null,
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
                timezone = timezone?.takeIf { it.isNotBlank() },
                tzPosix = tzPosix?.takeIf { it.isNotBlank() },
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

    fun updateVpnProxyBridge(sockPath: String?, token: String?): String {
        val hasBoth = !sockPath.isNullOrBlank() && !token.isNullOrBlank()
        return DaemonJson.encodeToString(
            UpdateVpnProxyBridgeRpc(
                sockPath = if (hasBoth) sockPath else null,
                token = if (hasBoth) token else null,
            )
        )
    }

    fun updateHostNetworkState(
        hasIpv6: Boolean,
        networkGeneration: Long,
        systemHttpProxy: String? = null,
    ): String = DaemonJson.encodeToString(
        UpdateHostNetworkStateRpc(
            hasIpv6 = hasIpv6,
            networkGeneration = networkGeneration,
            systemHttpProxy = systemHttpProxy?.takeIf { it.isNotBlank() },
        )
    )

    fun updatePublishedPorts(
        id: Int,
        ports: List<OciPortConfig>,
    ): String = DaemonJson.encodeToString(
        UpdatePublishedPortsRpc(
            id = id,
            ports = ports.map { OciPortMappingWire(it.hostPort, it.containerPort, it.protocol, it.bindLan) },
        )
    )

    fun updateProxyUrl(id: Int, proxyUrl: String?): String =
        DaemonJson.encodeToString(UpdateProxyUrlRpc(id = id, proxyUrl = proxyUrl?.takeIf { it.isNotBlank() }))

    fun updateInstanceLocale(id: Int, locale: String?): String =
        DaemonJson.encodeToString(UpdateInstanceLocaleRpc(id = id, locale = locale?.takeIf { it.isNotBlank() }))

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

    fun listExternalInputDevices(): String =
        DaemonJson.encodeToString(SimpleOpRpc("list_external_input_devices"))

    fun setExternalInputGrab(
        instanceId: Int,
        enabled: Boolean,
        grabKeyboard: Boolean = true,
        grabMouse: Boolean = true,
        devicePaths: List<String>? = null,
    ): String = DaemonJson.encodeToString(
        SetExternalInputGrabRpc(
            instanceId = instanceId,
            enabled = enabled,
            grabKeyboard = grabKeyboard,
            grabMouse = grabMouse,
            devicePaths = devicePaths,
        )
    )

    fun listUsbDevices(): String =
        DaemonJson.encodeToString(SimpleOpRpc("list_usb_devices"))

    fun attachUsbDevice(instanceId: Int, sysfsId: String): String =
        DaemonJson.encodeToString(AttachUsbDeviceRpc(instanceId = instanceId, sysfsId = sysfsId))

    fun detachUsbDevice(
        instanceId: Int,
        sysfsId: String,
        forceKillHolders: Boolean = false,
    ): String = DaemonJson.encodeToString(
        DetachUsbDeviceRpc(
            instanceId = instanceId,
            sysfsId = sysfsId,
            forceKillHolders = forceKillHolders,
        )
    )

    fun openPty(id: Int, ptySocketPath: String, cols: Int, rows: Int, shell: String? = null): String =
        DaemonJson.encodeToString(OpenPtyRpc(id = id, ptySocketPath = ptySocketPath, cols = cols, rows = rows, shell = shell))

    fun createCheckpoint(deltaPath: String, label: String): String =
        DaemonJson.encodeToString(CreateCheckpointRpc(deltaPath = deltaPath, label = label))

    fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String): String =
        DaemonJson.encodeToString(CommitCheckpointRpc(id = id, imagePath = imagePath, deltaPath = deltaPath))

    fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String =
        DaemonJson.encodeToString(CopyExchangeFileRpc(id = id, hostSrcPath = hostSrcPath, guestFilename = guestFilename))

    fun listExchangeFiles(id: Int): String =
        DaemonJson.encodeToString(ListExchangeFilesRpc(id = id))

    fun exportExchangeFile(
        id: Int,
        guestFilename: String,
        exportSockPath: String,
        token: String,
    ): String = DaemonJson.encodeToString(
        ExportExchangeFileRpc(
            id = id,
            guestFilename = guestFilename,
            exportSockPath = exportSockPath,
            token = token,
        )
    )

    fun launchPresenter(
        id: Int,
        displaySockPath: String,
        presenterBin: String,
        width: Int,
        height: Int,
        token: String,
        testPattern: Boolean = false,
        refreshHz: Int? = 60,
        dpi: Int = 96,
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
            dpi = dpi,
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
