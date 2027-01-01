package io.github.beingnoability.aegisbox.core

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors

/**
 * Clean RPC facade implementing [DaemonGateway] over [DaemonTransport], [DaemonWireBuilder],
 * and [DaemonStreams]. Every outgoing/incoming wire frame matches `runtime/aegis-proto/src/lib.rs`.
 */
class DaemonClient(
    private val context: Context,
    private val vault: VaultStore,
    tokenManager: KeystoreTokenManager,
    liveDnsPortProvider: () -> Int = { 0 },
    onReconnected: (DaemonClient, Int) -> Unit = { _, _ -> },
) : DaemonGateway {
    private val executor = Executors.newCachedThreadPool()
    private val transport: DaemonTransport = DaemonTransport(
        context = context,
        vault = vault,
        tokenManager = tokenManager,
        executor = executor,
        liveDnsPortProvider = liveDnsPortProvider,
        onReconnected = { dnsPort -> onReconnected(this, dnsPort) },
    )
    private val streams = DaemonStreams(vault, transport, executor)

    @Volatile
    private var lastUsbSignal: Pair<Long, Int> = 0L to 0

    override val isConnected: Boolean
        get() = transport.isConnected

    private fun requireOk(resp: RpcResponseWire, fallbackError: String): RpcResponseWire {
        if (resp.status != "ok") {
            throw IOException(resp.message.ifBlank { fallbackError })
        }
        return resp
    }

    override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) =
        transport.clearStatusListener(expected)

    override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) =
        transport.startServerAndConnect(dnsPort, onStatusChanged)

    override fun probeRawJson(): String {
        val resp = requireOk(transport.sendRpc(DaemonWireBuilder.probe()), "probe failed")
        val probeObj = resp.probe ?: throw IOException("probe response missing probe payload")
        return probeObj.toString()
    }

    override fun listInstances(): List<LiveInstanceStatus> {
        val resp = transport.sendRpc(DaemonWireBuilder.listInstances())
        if (resp.status != "ok") return emptyList()
        lastUsbSignal = (resp.usbGeneration ?: 0L) to (resp.usbEligibleCount ?: 0)
        return resp.instances.orEmpty().map { it.toDomain() }
    }

    override fun updateNetRelay(sockPath: String?, token: String?) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.updateNetRelay(sockPath, token)),
            "update_net_relay failed",
        )
    }

    override fun updateVpnProxyBridge(sockPath: String?, token: String?) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.updateVpnProxyBridge(sockPath, token)),
            "update_vpn_proxy_bridge failed",
        )
    }

    override fun updateHostNetworkState(
        hasIpv6: Boolean,
        networkGeneration: Long,
        systemHttpProxy: String?,
    ) {
        requireOk(
            transport.sendRpc(
                DaemonWireBuilder.updateHostNetworkState(hasIpv6, networkGeneration, systemHttpProxy)
            ),
            "update_host_network_state failed",
        )
    }

    override fun updatePublishedPorts(id: Int, ports: List<OciPortConfig>) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.updatePublishedPorts(id, ports)),
            "update_published_ports failed",
        )
    }

    override fun createPod(
        podId: String,
        name: String,
        dnsPort: Int,
        proxyUrl: String?,
        netRelaySockPath: String?,
        netRelayToken: String?,
    ): LivePodStatus {
        val resp = requireOk(
            transport.sendRpc(
                DaemonWireBuilder.createPod(podId, name, dnsPort, proxyUrl, netRelaySockPath, netRelayToken)
            ),
            "create_pod failed",
        )
        return resp.pods?.firstOrNull()?.toDomain()
            ?: LivePodStatus(podId, name, 0, emptyList(), emptyList(), false)
    }

    override fun stopPod(podId: String) {
        requireOk(transport.sendRpc(DaemonWireBuilder.stopPod(podId)), "stop_pod failed")
    }

    override fun listPods(): List<LivePodStatus> {
        val resp = transport.sendRpc(DaemonWireBuilder.listPods())
        if (resp.status != "ok") return emptyList()
        return resp.pods.orEmpty().map { it.toDomain() }
    }

    override fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.formatExt4(imagePath, label, reservedBlocksPct)),
            "format_ext4 failed",
        )
    }

    override fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int): StorageOpResultDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.resizeInstanceRootfs(id, imagePath, newSizeGb)),
            "resize_image failed",
        )
        return resp.storageResult?.toDomain()
            ?: StorageOpResultDto(logicalBytes = newSizeGb.toLong() * DiskStorageStats.GIB)
    }

    override fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int): StorageOpResultDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.resizeOciVolume(volumeName, volumeImagePath, newSizeGb)),
            "resize_image (volume) failed",
        )
        return resp.storageResult?.toDomain()
            ?: StorageOpResultDto(logicalBytes = newSizeGb.toLong() * DiskStorageStats.GIB)
    }

    override fun trimInstanceOffline(id: Int, imagePath: String): StorageOpResultDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.trimInstanceOffline(id, imagePath)),
            "trim_image failed",
        )
        return resp.storageResult?.toDomain() ?: StorageOpResultDto()
    }

    override fun trimOciVolume(volumeName: String, volumeImagePath: String): StorageOpResultDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.trimOciVolume(volumeName, volumeImagePath)),
            "trim_image (volume) failed",
        )
        return resp.storageResult?.toDomain() ?: StorageOpResultDto()
    }

    override fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.extractRootfs(imagePath, tarPath, instId, username)),
            "extract_rootfs failed",
        )
    }

    override fun applyOciLayers(
        imagePath: String,
        layers: List<Pair<String, String>>,
        instId: Int,
        ociUidBase: Int,
    ) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.applyOciLayers(imagePath, layers, instId, ociUidBase)),
            "apply_oci_layers failed",
        )
    }

    override fun formatVolume(volumeName: String, volumeImagePath: String) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.formatVolume(volumeName, volumeImagePath)),
            "format_volume failed",
        )
    }

    override fun startOciContainer(
        cfg: OciContainerConfig,
        dnsPort: Int,
        proxyUrl: String?,
        vaultMgr: VaultStore,
        resolvedEnv: List<String>,
        netRelaySockPath: String?,
        netRelayToken: String?,
        timezone: String?,
        tzPosix: String?,
    ) {
        val (defaultTz, defaultPosix) = HostTimezoneHelper.currentTimezonePair()
        val payload = DaemonWireBuilder.startOciContainer(
            cfg = cfg,
            dnsPort = dnsPort,
            helperBinDir = context.applicationInfo.nativeLibraryDir,
            volumePathResolver = { name -> vaultMgr.volumeImageFile(name).absolutePath },
            resolvedEnv = resolvedEnv,
            proxyUrl = proxyUrl,
            netRelaySockPath = netRelaySockPath,
            netRelayToken = netRelayToken,
            timezone = timezone ?: defaultTz,
            tzPosix = tzPosix ?: defaultPosix,
        )
        requireOk(transport.sendRpc(payload), "start_instance (OCI) failed")
    }

    override fun startInstance(
        cfg: InstanceConfig,
        dnsPort: Int,
        audioToken: String?,
        driverOverlayDir: String?,
        sudoToken: String?,
        proxyUrl: String?,
        ociCtlToken: String?,
        timezone: String?,
        tzPosix: String?,
        netRelaySockPath: String?,
        netRelayToken: String?,
        publishedPorts: List<OciPortConfig>,
    ) {
        val (defaultTz, defaultPosix) = HostTimezoneHelper.currentTimezonePair()
        val payload = DaemonWireBuilder.startInstance(
            cfg = cfg,
            dnsPort = dnsPort,
            helperBinDir = context.applicationInfo.nativeLibraryDir,
            audioToken = audioToken,
            driverOverlayDir = driverOverlayDir,
            sudoToken = sudoToken,
            proxyUrl = proxyUrl,
            ociCtlToken = ociCtlToken,
            timezone = timezone ?: defaultTz,
            tzPosix = tzPosix ?: defaultPosix,
            locale = DistroLocaleScripts.normalizeLocale(cfg.guestLocale),
            netRelaySockPath = netRelaySockPath,
            netRelayToken = netRelayToken,
            publishedPorts = publishedPorts,
        )
        requireOk(transport.sendRpc(payload), "start_instance failed")
    }

    override fun updateProxyUrl(id: Int, proxyUrl: String?) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.updateProxyUrl(id, proxyUrl)),
            "update_proxy_url failed",
        )
    }

    override fun updateInstanceLocale(id: Int, locale: String?): Boolean {
        val resp = transport.sendRpc(DaemonWireBuilder.updateInstanceLocale(id, locale))
        return resp.status == "ok"
    }

    override fun setPowerProfile(id: Int, profile: String) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.setPowerProfile(id, profile)),
            "set_power_profile failed",
        )
    }

    override fun exportBackupToStream(
        cfg: InstanceConfig,
        output: OutputStream,
        onBytes: (Long) -> Unit,
    ): BackupManifestDto = streams.exportBackupToStream(cfg, output, onBytes)

    override fun importBackupFromStream(
        imagePath: String,
        input: InputStream,
        onBytes: (Long) -> Unit,
    ): BackupManifestDto = streams.importBackupFromStream(imagePath, input, onBytes)

    override fun createCheckpoint(deltaPath: String, label: String) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.createCheckpoint(deltaPath, label)),
            "create_checkpoint failed",
        )
    }

    override fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {
        requireOk(
            transport.sendRpc(DaemonWireBuilder.commitCheckpoint(id, imagePath, deltaPath)),
            "commit_checkpoint failed",
        )
    }

    override fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.copyExchangeFile(id, hostSrcPath, guestFilename)),
            "copy_exchange_file failed",
        )
        return resp.message.ifBlank { "copied" }
    }

    override fun listExchangeFiles(id: Int): List<ExchangeFileEntry> {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.listExchangeFiles(id)),
            "list_exchange_files failed",
        )
        return resp.exchangeFiles.orEmpty()
    }

    override fun exportExchangeFileToStream(
        id: Int,
        guestFilename: String,
        out: OutputStream,
        onProgress: (Long) -> Unit,
    ): ExchangeExportResult = streams.exportExchangeFileToStream(id, guestFilename, out, onProgress)

    override fun launchPresenter(
        id: Int,
        displaySockPath: String,
        width: Int,
        height: Int,
        token: String,
        testPattern: Boolean,
        refreshHz: Int,
        dpi: Int,
    ): String {
        val presenterBin = File(context.applicationInfo.nativeLibraryDir, "libaegis_presenter.so").absolutePath
        val resp = requireOk(
            transport.sendRpc(
                DaemonWireBuilder.launchPresenter(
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
            ),
            "launch_presenter failed",
        )
        return resp.message.ifBlank { "presenter started" }
    }

    override fun stopPresenter(id: Int) {
        runCatching { transport.sendRpc(DaemonWireBuilder.stopPresenter(id)) }
    }

    override fun stopInstance(id: Int) {
        requireOk(transport.sendRpc(DaemonWireBuilder.stopInstance(id)), "stop_instance failed")
    }

    override fun freezeInstance(id: Int) {
        requireOk(transport.sendRpc(DaemonWireBuilder.freezeInstance(id)), "freeze_instance failed")
    }

    override fun thawInstance(id: Int) {
        requireOk(transport.sendRpc(DaemonWireBuilder.thawInstance(id)), "thaw_instance failed")
    }

    override fun trimInstance(id: Int): StorageOpResultDto {
        val resp = requireOk(transport.sendRpc(DaemonWireBuilder.trimInstance(id)), "trim_instance failed")
        return resp.storageResult?.toDomain() ?: StorageOpResultDto()
    }

    override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.execCommand(id, laneB, argv, cwd)),
            "exec_command failed",
        )
        return resp.exec?.toDomain() ?: throw IOException("exec_command missing exec payload")
    }

    override fun openExecStream(
        id: Int,
        laneB: Boolean,
        argv: List<String>,
        cwd: String,
        exclusive: Boolean,
        onLine: (line: String, isStderr: Boolean) -> Unit,
        onExit: (exitCode: Int) -> Unit,
    ): ExecStreamHandle = streams.openExecStream(id, laneB, argv, cwd, exclusive, onLine, onExit)

    override fun refreshXlorieXkb(id: Int): Boolean {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.refreshXlorieXkb(id)),
            "refresh_xlorie_xkb failed",
        )
        return resp.message == "xlorie_xkb_restarted"
    }

    override fun listExternalInputDevices(): ExternalInputStatusDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.listExternalInputDevices()),
            "list_external_input_devices failed",
        )
        return resp.externalInput ?: ExternalInputStatusDto()
    }

    override fun setExternalInputGrab(
        instanceId: Int,
        enabled: Boolean,
        grabKeyboard: Boolean,
        grabMouse: Boolean,
        devicePaths: List<String>?,
    ): ExternalInputStatusDto {
        val resp = requireOk(
            transport.sendRpc(
                DaemonWireBuilder.setExternalInputGrab(
                    instanceId = instanceId,
                    enabled = enabled,
                    grabKeyboard = grabKeyboard,
                    grabMouse = grabMouse,
                    devicePaths = devicePaths,
                )
            ),
            "set_external_input_grab failed",
        )
        return resp.externalInput ?: ExternalInputStatusDto()
    }

    override fun lastObservedUsbSignal(): Pair<Long, Int> = lastUsbSignal

    override fun listUsbDevices(): UsbDevicesSnapshotDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.listUsbDevices()),
            "list_usb_devices failed",
        )
        return resp.usb ?: UsbDevicesSnapshotDto()
    }

    override fun attachUsbDevice(instanceId: Int, sysfsId: String): UsbDevicesSnapshotDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.attachUsbDevice(instanceId, sysfsId)),
            "attach_usb_device failed",
        )
        return resp.usb ?: UsbDevicesSnapshotDto()
    }

    override fun detachUsbDevice(
        instanceId: Int,
        sysfsId: String,
        forceKillHolders: Boolean,
    ): UsbDetachOutcomeDto {
        val resp = requireOk(
            transport.sendRpc(DaemonWireBuilder.detachUsbDevice(instanceId, sysfsId, forceKillHolders)),
            "detach_usb_device failed",
        )
        return resp.usbDetach ?: UsbDetachOutcomeDto(sysfsId = sysfsId)
    }

    override fun openPty(
        id: Int,
        cols: Int,
        rows: Int,
        onOutputBytes: (ByteArray) -> Unit,
        onExit: (Int) -> Unit,
    ): PtyHandle = streams.openPty(id, cols, rows, onOutputBytes, onExit)

    override fun shutdownDaemon() {
        runCatching { transport.sendRpc(DaemonWireBuilder.shutdownDaemon()) }
        closeLocalServer()
    }

    override fun shutdownDaemonOrCatchOrphan(catchTimeoutMs: Long): DaemonShutdownOutcome =
        transport.shutdownDaemonOrCatchOrphan(catchTimeoutMs)

    override fun closeLocalServer() {
        lastUsbSignal = 0L to 0
        transport.closeLocalServer()
    }
}
