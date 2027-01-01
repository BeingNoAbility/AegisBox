package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

data class DaemonExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/** Handle to an active reverse-connected `ExecStream` guest maintenance task. */
interface ExecStreamHandle : java.io.Closeable {
    /** Cancel the running guest process group (closes reverse socket -> SIGTERM 4s -> SIGKILL). */
    fun cancel()
    /** Block until the guest command finishes or is cancelled, returning its exit code. */
    fun awaitExit(timeoutMs: Long = 1_200_000L): Int
}

data class StorageOpResultDto(
    val logicalBytes: Long = 0L,
    val allocatedBytes: Long = 0L,
    val reclaimedBytes: Long = 0L,
)

@Serializable
data class ExchangeFileEntry(
    val name: String,
    @SerialName("size_bytes") val sizeBytes: Long = 0L,
    @SerialName("modified_epoch_secs") val modifiedEpochSecs: Long = 0L,
)

@Serializable
data class ExchangeExportResult(
    @SerialName("guest_filename") val guestFilename: String = "",
    @SerialName("bytes_exported") val bytesExported: Long = 0L,
)

@Serializable
data class ExternalInputDeviceDto(
    val path: String = "",
    val name: String = "",
    val bus: String = "usb",
    @SerialName("vendor_id") val vendorId: Int = 0,
    @SerialName("product_id") val productId: Int = 0,
    @SerialName("is_keyboard") val isKeyboard: Boolean = false,
    @SerialName("is_mouse") val isMouse: Boolean = false,
    val grabbed: Boolean = false,
)

@Serializable
data class ExternalInputStatusDto(
    val active: Boolean = false,
    @SerialName("instance_id") val instanceId: Int? = null,
    @SerialName("grabbed_count") val grabbedCount: Int = 0,
    @SerialName("grabbed_keyboard") val grabbedKeyboard: Boolean = false,
    @SerialName("grabbed_mouse") val grabbedMouse: Boolean = false,
    @SerialName("grab_epoch") val grabEpoch: Long = 0L,
    @SerialName("released_by_hotkey") val releasedByHotkey: Boolean = false,
    val devices: List<ExternalInputDeviceDto> = emptyList(),
)

@Serializable
data class UsbActiveHolderDto(
    @SerialName("pid") val pid: Int,
    @SerialName("comm") val comm: String = "",
)

@Serializable
data class UsbDeviceInfoDto(
    @SerialName("sysfs_id") val sysfsId: String = "",
    @SerialName("bus") val bus: Int = 0,
    @SerialName("devnum") val devnum: Int = 0,
    @SerialName("vendor_id") val vendorId: Int = 0,
    @SerialName("product_id") val productId: Int = 0,
    @SerialName("product_name") val productName: String = "",
    @SerialName("manufacturer") val manufacturer: String = "",
    @SerialName("kind") val kind: String = "vendor_raw",
    @SerialName("dev_node") val devNode: String = "",
    @SerialName("tty_nodes") val ttyNodes: List<String> = emptyList(),
    @SerialName("attached_instance_id") val attachedInstanceId: Int? = null,
    @SerialName("attached_paths") val attachedPaths: List<String> = emptyList(),
)

@Serializable
data class UsbDevicesSnapshotDto(
    @SerialName("generation") val generation: Long = 0L,
    val devices: List<UsbDeviceInfoDto> = emptyList(),
)

@Serializable
data class UsbDetachOutcomeDto(
    @SerialName("sysfs_id") val sysfsId: String = "",
    val detached: Boolean = true,
    @SerialName("nodes_removed") val nodesRemoved: Boolean = true,
    @SerialName("active_holders") val activeHolders: List<UsbActiveHolderDto> = emptyList(),
    val snapshot: UsbDevicesSnapshotDto = UsbDevicesSnapshotDto(),
)

data class MirroredPortEntry(
    val port: Int,
    val conflict: Boolean = false,
)

data class LiveInstanceStatus(
    val id: Int,
    val name: String,
    val state: String,
    val laneAUid: Int,
    val securityTier: String,
    val leaderPid: Int?,
    val taskCount: Int,
    val memoryBytes: Long,
    val overlayActive: Boolean = false,
    val presenterPid: Int? = null,
    val xloriePid: Int? = null,
    val gpuModeActive: String = "auto",
    val virglPid: Int? = null,
    val powerProfile: String = "balanced",
    val pidNsActive: Boolean = false,
    val isOci: Boolean = false,
    val ociNetworkMode: String? = null,
    val ociUidBase: Int? = null,
    val ociExitCode: Int? = null,
    val ociRestartCount: Int = 0,
    val ociCrashLoop: Boolean = false,
    val ociPodId: String? = null,
    val ociServiceName: String? = null,
    val transparentNetActive: Boolean = false,
    val desktopNetworkMode: String = "transparent",
    val mirroredPorts: List<MirroredPortEntry> = emptyList(),
    val ociHealthStatus: String? = null, // "starting" | "healthy" | "unhealthy"
    val ociHealthFailingStreak: Int = 0,
    val ociCtlEnabled: Boolean = false,
    val diskUsedBytes: Long = 0L,
    val diskLogicalBytes: Long = 0L,
    val deltaUsedBytes: Long = 0L,
    val storageGuardFrozen: Boolean = false,
)

data class LivePodStatus(
    val podId: String,
    val name: String,
    val holderPid: Int,
    val memberIds: List<Int>,
    val serviceHosts: List<String>,
    val transparentNetActive: Boolean = false,
)

interface PtyHandle {
    fun sendInput(data: ByteArray)
    fun resize(cols: Int, rows: Int)
    fun resetTty()
    fun close()
}

class PtySession(
    private val socket: UnixClientSocket,
    private val server: UnixServerSocket,
    private val sockFile: File,
) : PtyHandle {
    private val closed = AtomicBoolean(false)

    override fun sendInput(data: ByteArray) {
        if (closed.get()) return
        val frame = ByteBuffer.allocate(5 + data.size)
            .put(0x01.toByte())
            .putInt(data.size)
            .put(data)
            .array()
        synchronized(socket) {
            runCatching { socket.outputStream.write(frame) }
        }
    }

    override fun resize(cols: Int, rows: Int) {
        if (closed.get()) return
        val frame = ByteBuffer.allocate(5)
            .put(0x02.toByte())
            .putShort(cols.coerceIn(10, 500).toShort())
            .putShort(rows.coerceIn(4, 200).toShort())
            .array()
        synchronized(socket) {
            runCatching { socket.outputStream.write(frame) }
        }
    }

    override fun resetTty() {
        if (closed.get()) return
        val frame = byteArrayOf(0x04.toByte())
        synchronized(socket) {
            runCatching { socket.outputStream.write(frame) }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { socket.close() }
            runCatching { server.close() }
            runCatching { sockFile.delete() }
        }
    }
}

/**
 * Clean injectable gateway to privileged `aegisd` RPCs & streams.
 * Implemented by [DaemonClient] in production and faked in pure-JVM `runTest` unit tests.
 */
interface DaemonGateway {
    val isConnected: Boolean

    fun clearStatusListener(expected: ((Boolean, String) -> Unit)? = null)
    fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)? = null)
    fun probeRawJson(): String
    fun listInstances(): List<LiveInstanceStatus>
    fun updateNetRelay(sockPath: String?, token: String?)
    fun updateVpnProxyBridge(sockPath: String?, token: String?) {}
    fun updateHostNetworkState(
        hasIpv6: Boolean,
        networkGeneration: Long,
        systemHttpProxy: String? = null,
    ) {}
    fun updatePublishedPorts(id: Int, ports: List<OciPortConfig>) {}
    fun createPod(
        podId: String,
        name: String,
        dnsPort: Int,
        proxyUrl: String?,
        netRelaySockPath: String?,
        netRelayToken: String?,
    ): LivePodStatus
    fun stopPod(podId: String)
    fun listPods(): List<LivePodStatus>
    fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int = 1)
    fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int): StorageOpResultDto
    fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int): StorageOpResultDto
    fun trimInstanceOffline(id: Int, imagePath: String): StorageOpResultDto
    fun trimOciVolume(volumeName: String, volumeImagePath: String): StorageOpResultDto
    fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String = "aegis")
    fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int)
    fun formatVolume(volumeName: String, volumeImagePath: String)
    fun startOciContainer(
        cfg: OciContainerConfig,
        dnsPort: Int,
        proxyUrl: String?,
        vaultMgr: VaultStore,
        resolvedEnv: List<String> = cfg.env,
        netRelaySockPath: String? = null,
        netRelayToken: String? = null,
        timezone: String? = null,
        tzPosix: String? = null,
    )
    fun startInstance(
        cfg: InstanceConfig,
        dnsPort: Int,
        audioToken: String? = null,
        driverOverlayDir: String? = null,
        sudoToken: String? = null,
        proxyUrl: String? = null,
        ociCtlToken: String? = null,
        timezone: String? = null,
        tzPosix: String? = null,
        netRelaySockPath: String? = null,
        netRelayToken: String? = null,
        publishedPorts: List<OciPortConfig> = emptyList(),
    )
    fun updateProxyUrl(id: Int, proxyUrl: String?)
    fun updateInstanceLocale(id: Int, locale: String?): Boolean = false
    fun setPowerProfile(id: Int, profile: String)
    fun exportBackupToStream(cfg: InstanceConfig, output: OutputStream, onBytes: (Long) -> Unit = {}): BackupManifestDto
    fun importBackupFromStream(imagePath: String, input: InputStream, onBytes: (Long) -> Unit = {}): BackupManifestDto
    fun createCheckpoint(deltaPath: String, label: String)
    fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String)
    fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String
    fun listExchangeFiles(id: Int): List<ExchangeFileEntry>
    fun exportExchangeFileToStream(
        id: Int,
        guestFilename: String,
        out: OutputStream,
        onProgress: (Long) -> Unit = {},
    ): ExchangeExportResult
    fun launchPresenter(
        id: Int,
        displaySockPath: String,
        width: Int,
        height: Int,
        token: String,
        testPattern: Boolean = false,
        refreshHz: Int = 60,
        dpi: Int = 96,
    ): String
    fun stopPresenter(id: Int)
    fun stopInstance(id: Int)
    fun freezeInstance(id: Int)
    fun thawInstance(id: Int)
    fun trimInstance(id: Int): StorageOpResultDto
    fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String = "/"): DaemonExecResult
    fun openExecStream(
        id: Int,
        laneB: Boolean,
        argv: List<String>,
        cwd: String = "/",
        exclusive: Boolean = true,
        onLine: (line: String, isStderr: Boolean) -> Unit,
        onExit: (exitCode: Int) -> Unit = {},
    ): ExecStreamHandle
    fun refreshXlorieXkb(id: Int): Boolean
    fun listExternalInputDevices(): ExternalInputStatusDto = ExternalInputStatusDto()
    fun setExternalInputGrab(
        instanceId: Int,
        enabled: Boolean,
        grabKeyboard: Boolean = true,
        grabMouse: Boolean = true,
        devicePaths: List<String>? = null,
    ): ExternalInputStatusDto = ExternalInputStatusDto()
    fun listUsbDevices(): UsbDevicesSnapshotDto = UsbDevicesSnapshotDto()
    fun attachUsbDevice(instanceId: Int, sysfsId: String): UsbDevicesSnapshotDto = UsbDevicesSnapshotDto()
    fun detachUsbDevice(instanceId: Int, sysfsId: String, forceKillHolders: Boolean = false): UsbDetachOutcomeDto =
        UsbDetachOutcomeDto(sysfsId = sysfsId)
    fun lastObservedUsbSignal(): Pair<Long, Int> = 0L to 0
    fun openPty(
        id: Int,
        cols: Int,
        rows: Int,
        onOutputBytes: (ByteArray) -> Unit,
        onExit: (Int) -> Unit,
    ): PtyHandle
    fun shutdownDaemon()
    fun shutdownDaemonOrCatchOrphan(catchTimeoutMs: Long = 1500L): DaemonShutdownOutcome {
        shutdownDaemon()
        return DaemonShutdownOutcome.STOPPED_BY_RPC
    }
    fun closeLocalServer()
}

/** Deterministic outcome of daemon shutdown during traceless uninstall preparation. */
enum class DaemonShutdownOutcome {
    /** Active or passively-caught `aegisd` acknowledged `ShutdownDaemon` cleanly. */
    STOPPED_BY_RPC,
    /** No `.aegisd.lock` or auth token existed; no background daemon was running. */
    NO_DAEMON_LOCK_PRESENT,
    /** Lock + token existed, but no daemon connected within the passive catch window. */
    NO_PEER_CONNECTED_ON_LOCK,
}

/* ==================== Wire Response DTOs (exact match to runtime/aegis-proto/src/lib.rs) ==================== */

@Serializable
data class ExecResultWire(
    @SerialName("exit_code") val exitCode: Int,
    val stdout: String,
    val stderr: String,
) {
    fun toDomain(): DaemonExecResult = DaemonExecResult(exitCode, stdout, stderr)
}

@Serializable
data class ProbeReportWire(
    @SerialName("kernel_release") val kernelRelease: String = "",
    val arch: String = "",
    @SerialName("page_size") val pageSize: Long = 4096L,
    @SerialName("selinux_enforcing") val selinuxEnforcing: Boolean = false,
    @SerialName("selinux_label") val selinuxLabel: String = "",
    @SerialName("landlock_abi") val landlockAbi: Int = 0,
    @SerialName("security_tier") val securityTier: String = "",
    @SerialName("has_uts_ns") val hasUtsNs: Boolean = false,
    @SerialName("has_pid_ns") val hasPidNs: Boolean = false,
    @SerialName("has_ipc_ns") val hasIpcNs: Boolean = false,
    @SerialName("has_net_ns") val hasNetNs: Boolean = false,
    @SerialName("has_netns_tproxy") val hasNetnsTproxy: Boolean = false,
    @SerialName("has_netns_tproxy_v6") val hasNetnsTproxyV6: Boolean = false,
    @SerialName("has_user_ns") val hasUserNs: Boolean = false,
    @SerialName("has_sysvipc") val hasSysvipc: Boolean = false,
    @SerialName("has_seccomp_unotify") val hasSeccompUnotify: Boolean = false,
    @SerialName("has_binfmt_misc") val hasBinfmtMisc: Boolean = false,
    @SerialName("has_kgsl") val hasKgsl: Boolean = false,
    @SerialName("has_mali") val hasMali: Boolean = false,
    @SerialName("has_dma_heap_system") val hasDmaHeapSystem: Boolean = false,
    @SerialName("has_dma_heap_qcom") val hasDmaHeapQcom: Boolean = false,
    @SerialName("gpu_egl_hardware") val gpuEglHardware: String = "",
    @SerialName("recommended_gpu_mode") val recommendedGpuMode: String = "auto",
    @SerialName("data_total_bytes") val dataTotalBytes: Long = 0L,
    @SerialName("data_avail_bytes") val dataAvailBytes: Long = 0L,
    @SerialName("data_reserve_bytes") val dataReserveBytes: Long = 0L,
    @SerialName("safe_max_disk_gb") val safeMaxDiskGb: Int = 0,
    @SerialName("has_resize2fs") val hasResize2fs: Boolean = false,
    @SerialName("host_low_storage") val hostLowStorage: Boolean = false,
    @SerialName("daemon_protocol_rev") val daemonProtocolRev: Int = 1,
    @SerialName("daemon_exe_deleted") val daemonExeDeleted: Boolean = false,
)

@Serializable
data class MirroredPortEntryWire(
    val port: Int,
    val conflict: Boolean = false,
) {
    fun toDomain(): MirroredPortEntry = MirroredPortEntry(port = port, conflict = conflict)
}

@Serializable
data class InstanceSummaryWire(
    val id: Int,
    val name: String,
    val state: String,
    @SerialName("lane_a_uid") val laneAUid: Int,
    @SerialName("security_tier") val securityTier: String,
    @SerialName("leader_pid") val leaderPid: Int? = null,
    @SerialName("task_count") val taskCount: Int = 0,
    @SerialName("memory_bytes") val memoryBytes: Long = 0L,
    @SerialName("overlay_active") val overlayActive: Boolean = false,
    @SerialName("presenter_pid") val presenterPid: Int? = null,
    @SerialName("xlorie_pid") val xloriePid: Int? = null,
    @SerialName("gpu_mode_active") val gpuModeActive: String = "auto",
    @SerialName("virgl_pid") val virglPid: Int? = null,
    @SerialName("power_profile") val powerProfile: String = "balanced",
    @SerialName("pid_ns_active") val pidNsActive: Boolean = false,
    @SerialName("is_oci") val isOci: Boolean = false,
    @SerialName("oci_network_mode") val ociNetworkMode: String? = null,
    @SerialName("oci_uid_base") val ociUidBase: Int? = null,
    @SerialName("oci_exit_code") val ociExitCode: Int? = null,
    @SerialName("oci_restart_count") val ociRestartCount: Int = 0,
    @SerialName("oci_crash_loop") val ociCrashLoop: Boolean = false,
    @SerialName("oci_pod_id") val ociPodId: String? = null,
    @SerialName("oci_service_name") val ociServiceName: String? = null,
    @SerialName("transparent_net_active") val transparentNetActive: Boolean = false,
    @SerialName("desktop_network_mode") val desktopNetworkMode: String = "transparent",
    @SerialName("mirrored_ports") val mirroredPorts: List<MirroredPortEntryWire> = emptyList(),
    @SerialName("oci_health_status") val ociHealthStatus: String? = null,
    @SerialName("oci_health_failing_streak") val ociHealthFailingStreak: Int = 0,
    @SerialName("oci_ctl_enabled") val ociCtlEnabled: Boolean = false,
    @SerialName("disk_used_bytes") val diskUsedBytes: Long = 0L,
    @SerialName("disk_logical_bytes") val diskLogicalBytes: Long = 0L,
    @SerialName("delta_used_bytes") val deltaUsedBytes: Long = 0L,
    @SerialName("storage_guard_frozen") val storageGuardFrozen: Boolean = false,
) {
    fun toDomain(): LiveInstanceStatus = LiveInstanceStatus(
        id = id,
        name = name,
        state = state,
        laneAUid = laneAUid,
        securityTier = securityTier,
        leaderPid = leaderPid,
        taskCount = taskCount,
        memoryBytes = memoryBytes,
        overlayActive = overlayActive,
        presenterPid = presenterPid,
        xloriePid = xloriePid,
        gpuModeActive = gpuModeActive,
        virglPid = virglPid,
        powerProfile = powerProfile,
        pidNsActive = pidNsActive,
        isOci = isOci,
        ociNetworkMode = ociNetworkMode,
        ociUidBase = ociUidBase,
        ociExitCode = ociExitCode,
        ociRestartCount = ociRestartCount,
        ociCrashLoop = ociCrashLoop,
        ociPodId = ociPodId?.takeIf { it.isNotBlank() },
        ociServiceName = ociServiceName?.takeIf { it.isNotBlank() },
        transparentNetActive = transparentNetActive,
        desktopNetworkMode = desktopNetworkMode,
        mirroredPorts = mirroredPorts.map { it.toDomain() },
        ociHealthStatus = ociHealthStatus?.takeIf { it.isNotBlank() },
        ociHealthFailingStreak = ociHealthFailingStreak,
        ociCtlEnabled = ociCtlEnabled,
        diskUsedBytes = diskUsedBytes,
        diskLogicalBytes = diskLogicalBytes,
        deltaUsedBytes = deltaUsedBytes,
        storageGuardFrozen = storageGuardFrozen,
    )
}

@Serializable
data class StorageOpResultWire(
    @SerialName("logical_bytes") val logicalBytes: Long = 0L,
    @SerialName("allocated_bytes") val allocatedBytes: Long = 0L,
    @SerialName("reclaimed_bytes") val reclaimedBytes: Long = 0L,
) {
    fun toDomain(): StorageOpResultDto = StorageOpResultDto(
        logicalBytes = logicalBytes,
        allocatedBytes = allocatedBytes,
        reclaimedBytes = reclaimedBytes,
    )
}

@Serializable
data class PodSummaryWire(
    @SerialName("pod_id") val podId: String,
    val name: String = "",
    @SerialName("holder_pid") val holderPid: Int = 0,
    @SerialName("member_ids") val memberIds: List<Int> = emptyList(),
    @SerialName("service_hosts") val serviceHosts: List<String> = emptyList(),
    @SerialName("transparent_net_active") val transparentNetActive: Boolean = false,
) {
    fun toDomain(): LivePodStatus = LivePodStatus(
        podId = podId,
        name = name.ifBlank { podId },
        holderPid = holderPid,
        memberIds = memberIds,
        serviceHosts = serviceHosts.filter { it.isNotEmpty() },
        transparentNetActive = transparentNetActive,
    )
}

@Serializable
data class RpcResponseWire(
    val status: String,
    val code: String? = null,
    val message: String = "",
    val probe: JsonObject? = null,
    val instances: List<InstanceSummaryWire>? = null,
    val exec: ExecResultWire? = null,
    @SerialName("backup_manifest") val backupManifest: BackupManifestDto? = null,
    val pods: List<PodSummaryWire>? = null,
    @SerialName("storage_result") val storageResult: StorageOpResultWire? = null,
    @SerialName("exchange_files") val exchangeFiles: List<ExchangeFileEntry>? = null,
    @SerialName("exchange_export") val exchangeExport: ExchangeExportResult? = null,
    @SerialName("external_input") val externalInput: ExternalInputStatusDto? = null,
    val usb: UsbDevicesSnapshotDto? = null,
    @SerialName("usb_detach") val usbDetach: UsbDetachOutcomeDto? = null,
    @SerialName("usb_generation") val usbGeneration: Long? = null,
    @SerialName("usb_eligible_count") val usbEligibleCount: Int? = null,
)
