package io.github.beingnoability.aegisbox.ui

import android.app.Application
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AegisAppContainer
import io.github.beingnoability.aegisbox.core.AegisForegroundService
import io.github.beingnoability.aegisbox.core.AppLocaleHelper
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val REQUIRED_DAEMON_PROTOCOL_REV: Int = 8

internal fun isStaleDaemonProbe(probe: JSONObject): Boolean =
    probe.optInt("daemon_protocol_rev", 1) < REQUIRED_DAEMON_PROTOCOL_REV ||
        probe.optBoolean("daemon_exe_deleted", false)

internal enum class DaemonUpgradeDecision {
    CURRENT,
    UPGRADE_NOW,
    SHOW_PENDING_BANNER,
    NO_OP,
}

/**
 * Pure, 1-shot guarded state machine deciding when a stale pre-upgrade `aegisd` can safely hand
 * off to the new APK's binary (ONLY when 0 containers/pods are active) vs. showing a calm pending
 * notice while keeping running containers completely untouched.
 */
internal class DaemonUpgradeCoordinator {
    private val upgradeTriggered = AtomicBoolean(false)
    private val pendingNotified = AtomicBoolean(false)

    fun resetTriggerForManualRetry() {
        upgradeTriggered.set(false)
    }

    fun evaluate(
        probe: JSONObject,
        live: Map<Int, LiveInstanceStatus>,
        livePods: Map<String, LivePodStatus>,
    ): DaemonUpgradeDecision {
        if (!isStaleDaemonProbe(probe)) {
            upgradeTriggered.set(false)
            pendingNotified.set(false)
            return DaemonUpgradeDecision.CURRENT
        }
        val hasActiveWorkloads = live.values.any { it.state != "Stopped" } || livePods.isNotEmpty()
        if (!hasActiveWorkloads) {
            return if (upgradeTriggered.compareAndSet(false, true)) {
                DaemonUpgradeDecision.UPGRADE_NOW
            } else {
                DaemonUpgradeDecision.NO_OP
            }
        }
        return if (pendingNotified.compareAndSet(false, true)) {
            DaemonUpgradeDecision.SHOW_PENDING_BANNER
        } else {
            DaemonUpgradeDecision.NO_OP
        }
    }
}

/**
 * Owns dual-track storage accounting, live daemon telemetry polling, seamless stale-daemon
 * upgrade handoff, and foreground service notification synchronization for [AegisViewModel].
 */
internal class AegisTelemetryController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val container: AegisAppContainer,
    private val desktopController: DesktopSessionController,
    private val effectiveProxyUrlProvider: () -> String?,
    private val ociEgressProxyUrlProvider: () -> String?,
    private val netRelayProvider: () -> Pair<String, String>?,
    private val onUpgradeStaleDaemon: () -> Unit = {},
    private val onUsbTelemetrySignal: (Long, Int) -> Unit = { _, _ -> },
    private val wipeEpoch: AtomicLong = AtomicLong(0L),
) {
    private val liveTelemetryInFlight = AtomicBoolean(false)
    private val upgradeCoordinator = DaemonUpgradeCoordinator()

    @Volatile
    private var lastNotifStateKey: String = ""

    fun resetNotificationCache() {
        lastNotifStateKey = ""
    }

    private fun handleStaleDaemonHandoff(
        probe: JSONObject,
        live: Map<Int, LiveInstanceStatus>,
        livePods: Map<String, LivePodStatus>,
        userInitiated: Boolean = false,
    ): Boolean {
        if (userInitiated) upgradeCoordinator.resetTriggerForManualRetry()
        return when (upgradeCoordinator.evaluate(probe, live, livePods)) {
            DaemonUpgradeDecision.UPGRADE_NOW -> {
                onUpgradeStaleDaemon()
                true
            }
            DaemonUpgradeDecision.SHOW_PENDING_BANNER -> {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_daemon_upgrade_pending), busy = false) }
                false
            }
            DaemonUpgradeDecision.CURRENT, DaemonUpgradeDecision.NO_OP -> false
        }
    }

    fun refreshConfigs() {
        val vault = container.vaultStore
        val configs = vault.listConfigs()
        val ociContainers = vault.listOciContainers()
        val ociVolumes = vault.listOciVolumes()
        val live = stateFlow.value.liveStatuses
        val (instDisk, volAlloc) = computeDualTrackStorageMaps(configs, ociContainers, ociVolumes, live)
        val hostStorage = DiskStorageStats.fromProbeOrFallback(stateFlow.value.probeJson, vault.vaultRoot)
        stateFlow.update {
            it.copy(
                hostStorage = hostStorage,
                instanceDiskUsage = instDisk,
                volumeAllocatedBytes = volAlloc,
                configs = configs,
                driverProfiles = vault.listDriverProfiles(),
                ociImages = vault.listOciImages(),
                ociVolumes = ociVolumes,
                ociContainers = ociContainers,
                ociPods = vault.listOciPods(),
                ociMirrors = vault.listOciMirrors(),
                ociRegistryCreds = container.secretVault.listRegistryCredentials(),
                defaultDistroMirrorId = vault.getVaultSettings().defaultDistroMirrorId,
                deviceArch = vault.deviceArch(),
                themeMode = AegisThemeMode.fromWire(vault.getThemeMode()),
                appLanguageMode = AppLocaleHelper.getCurrentLanguageMode(app),
                screenOffFreezeDelaySec = vault.getScreenOffFreezeDelaySec(),
                bootAutoStartEnabled = vault.isBootAutoStartGlobalEnabled(),
                bootCircuitTripped = vault.isBootCircuitBreakerTripped(),
            )
        }
    }

    fun refreshDaemonState(userInitiated: Boolean = false) {
        val startEpoch = wipeEpoch.get()
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (wipeEpoch.get() != startEpoch) return@runCatching
                val probe = JSONObject(container.daemonGateway.probeRawJson())
                val live = container.daemonGateway.listInstances().associateBy { it.id }
                val (usbGen, usbCount) = container.daemonGateway.lastObservedUsbSignal()
                val livePods = runCatching { container.daemonGateway.listPods().associateBy { it.podId } }
                    .getOrDefault(stateFlow.value.livePods)
                if (wipeEpoch.get() != startEpoch) return@runCatching
                if (handleStaleDaemonHandoff(probe, live, livePods, userInitiated)) {
                    return@runCatching
                }
                onUsbTelemetrySignal(usbGen, usbCount)
                val relayPair = netRelayProvider()
                if (relayPair != null) {
                    runCatching { container.daemonGateway.updateNetRelay(relayPair.first, relayPair.second) }
                }
                val netSnap = container.networkMonitor.state.value
                runCatching {
                    container.daemonGateway.updateHostNetworkState(
                        hasIpv6 = netSnap.hasIpv6,
                        networkGeneration = netSnap.networkGeneration,
                        systemHttpProxy = netSnap.systemHttpProxy,
                    )
                }
                val vault = container.vaultStore
                // Keep AegisVpnProxy completely dormant when all running hosts/containers use Transparent mode!
                val nonTransparentRunning = live.values.filter { it.state != "Stopped" && !it.transparentNetActive }
                val freshProxyUrl = if (nonTransparentRunning.any { !it.isOci || it.ociNetworkMode != "isolated_net_ns" }) {
                    effectiveProxyUrlProvider()
                } else {
                    null
                }
                val ociAlwaysProxyUrl = if (nonTransparentRunning.any { it.isOci && it.ociNetworkMode == "isolated_net_ns" }) {
                    ociEgressProxyUrlProvider()
                } else {
                    null
                }
                if (freshProxyUrl != null || ociAlwaysProxyUrl != null) {
                    container.vpnProxy.unixBridgeEndpoint()?.let { (sockPath, tok) ->
                        runCatching { container.daemonGateway.updateVpnProxyBridge(sockPath, tok) }
                    }
                }
                for ((runningId, st) in live) {
                    if (st.state == "Stopped") continue
                    if (!st.isOci) desktopController.ensureAudioBridgeForInstance(runningId)
                    val targetProxy = when {
                        st.transparentNetActive -> null
                        st.isOci && st.ociNetworkMode == "isolated_net_ns" -> ociAlwaysProxyUrl
                        else -> freshProxyUrl
                    }
                    runCatching { container.daemonGateway.updateProxyUrl(runningId, targetProxy) }
                }
                if (wipeEpoch.get() != startEpoch) return@runCatching
                postForegroundNotification(live, force = true)

                val hz = desktopController.refreshDeviceHz()
                val configs = vault.listConfigs()
                val ociContainers = vault.listOciContainers()
                val ociVolumes = vault.listOciVolumes()
                val (instDisk, volAlloc) = computeDualTrackStorageMaps(configs, ociContainers, ociVolumes, live)
                val hostStorage = DiskStorageStats.fromProbeOrFallback(probe, vault.vaultRoot)
                if (wipeEpoch.get() != startEpoch) return@runCatching
                stateFlow.update { cur ->
                    val updated = cur.copy(
                        daemonConnected = true,
                        probeJson = probe,
                        hostStorage = hostStorage,
                        instanceDiskUsage = instDisk,
                        volumeAllocatedBytes = volAlloc,
                        configs = configs,
                        driverProfiles = vault.listDriverProfiles(),
                        ociImages = vault.listOciImages(),
                        ociVolumes = ociVolumes,
                        ociContainers = ociContainers,
                        ociPods = vault.listOciPods(),
                        livePods = livePods,
                        netRelayActive = relayPair != null,
                        ociMirrors = vault.listOciMirrors(),
                        ociRegistryCreds = container.secretVault.listRegistryCredentials(),
                        defaultDistroMirrorId = vault.getVaultSettings().defaultDistroMirrorId,
                        deviceArch = vault.deviceArch(),
                        themeMode = AegisThemeMode.fromWire(vault.getThemeMode()),
                        appLanguageMode = AppLocaleHelper.getCurrentLanguageMode(app),
                        liveStatuses = live,
                        vpnActive = container.vpnProxy.isAndroidVpnActive(),
                        vpnProxyPort = container.vpnProxy.boundPort,
                        displayRefreshHz = hz,
                        busy = false,
                        busyProgress = null,
                        busyLabel = null,
                        canCancelBusy = false,
                    )
                    if (userInitiated) {
                        updated.withBanner(UiText.Res(R.string.host_overview_refreshed), busy = false)
                    } else {
                        updated
                    }
                }
            }.onFailure { err ->
                if (wipeEpoch.get() != startEpoch) return@onFailure
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_refresh_failed, err.message.orEmpty()), busy = false) }
            }
        }
    }

    fun refreshLiveTelemetry() {
        if (!container.daemonGateway.isConnected || stateFlow.value.busy) return
        if (!liveTelemetryInFlight.compareAndSet(false, true)) return
        val startEpoch = wipeEpoch.get()
        scope.launch(Dispatchers.IO) {
            try {
                if (wipeEpoch.get() != startEpoch) return@launch
                val probe = JSONObject(container.daemonGateway.probeRawJson())
                val live = container.daemonGateway.listInstances().associateBy { it.id }
                val (usbGen, usbCount) = container.daemonGateway.lastObservedUsbSignal()
                val livePods = runCatching { container.daemonGateway.listPods().associateBy { it.podId } }
                    .getOrDefault(stateFlow.value.livePods)
                if (wipeEpoch.get() != startEpoch) return@launch
                if (handleStaleDaemonHandoff(probe, live, livePods)) {
                    return@launch
                }
                onUsbTelemetrySignal(usbGen, usbCount)
                val cur = stateFlow.value
                val (instDisk, volAlloc) = computeDualTrackStorageMaps(
                    cur.configs,
                    cur.ociContainers,
                    cur.ociVolumes,
                    live,
                )
                val hostStorage = DiskStorageStats.fromProbeOrFallback(probe, container.vaultStore.vaultRoot)
                if (wipeEpoch.get() != startEpoch) return@launch
                postForegroundNotification(live, force = false)
                stateFlow.update {
                    it.copy(
                        probeJson = probe,
                        hostStorage = hostStorage,
                        instanceDiskUsage = instDisk,
                        volumeAllocatedBytes = volAlloc,
                        liveStatuses = live,
                    )
                }
            } catch (_: Throwable) {
                // Silent best-effort telemetry poll; explicit user actions surface errors via refreshDaemonState().
            } finally {
                liveTelemetryInFlight.set(false)
            }
        }
    }

    private fun postForegroundNotification(live: Map<Int, LiveInstanceStatus>, force: Boolean) {
        val runningCount = live.values.count { it.state == "Running" }
        val frozenCount = live.values.count { it.state == "Frozen" }
        val storageGuardPaused = live.values.any { it.storageGuardFrozen }
        val notifKey = "$storageGuardPaused:$runningCount:$frozenCount"
        if (!force && notifKey == lastNotifStateKey) return
        lastNotifStateKey = notifKey
        val notifSummary = when {
            storageGuardPaused -> app.getString(R.string.notif_summary_storage_guard)
            runningCount > 0 && frozenCount > 0 ->
                app.getString(R.string.notif_summary_running_paused, runningCount, frozenCount)
            runningCount > 0 -> app.getString(R.string.notif_summary_running, runningCount)
            frozenCount > 0 -> app.getString(R.string.notif_summary_paused, frozenCount)
            else -> app.getString(R.string.notif_summary_idle)
        }
        runCatching {
            AegisForegroundService.start(
                context = app,
                statusText = notifSummary,
                hasFrozen = frozenCount > 0,
                hasRunning = runningCount > 0,
                runningCount = runningCount,
                frozenCount = frozenCount,
                storageGuardPaused = storageGuardPaused,
            )
        }
    }

    private fun computeDualTrackStorageMaps(
        configs: List<InstanceConfig>,
        ociContainers: List<OciContainerConfig>,
        ociVolumes: List<OciVolumeConfig>,
        live: Map<Int, LiveInstanceStatus>,
    ): Pair<Map<Int, DiskUsageInfo>, Map<String, Long>> {
        val instMap = HashMap<Int, DiskUsageInfo>(configs.size + ociContainers.size)
        for (cfg in configs) {
            val st = live[cfg.id]
            if (st != null && st.state != "Stopped") {
                instMap[cfg.id] = DiskUsageInfo(
                    allocatedBytes = st.diskUsedBytes,
                    logicalBytes = st.diskLogicalBytes.takeIf { it > 0L } ?: (cfg.sizeGb.toLong() * DiskStorageStats.GIB),
                    deltaAllocatedBytes = st.deltaUsedBytes,
                )
            } else {
                val (alloc, logical) = DiskStorageStats.readOfflineImageBytes(File(cfg.imagePath))
                val deltaAlloc = if (cfg.hasCheckpoint) {
                    DiskStorageStats.readOfflineImageBytes(File(cfg.deltaImagePath)).first
                } else 0L
                instMap[cfg.id] = DiskUsageInfo(
                    allocatedBytes = alloc,
                    logicalBytes = logical.takeIf { it > 0L } ?: (cfg.sizeGb.toLong() * DiskStorageStats.GIB),
                    deltaAllocatedBytes = deltaAlloc,
                )
            }
        }
        for (ct in ociContainers) {
            val st = live[ct.id]
            if (st != null && st.state != "Stopped") {
                instMap[ct.id] = DiskUsageInfo(
                    allocatedBytes = st.diskUsedBytes,
                    logicalBytes = st.diskLogicalBytes.takeIf { it > 0L } ?: (ct.sizeGb.toLong() * DiskStorageStats.GIB),
                )
            } else {
                val (alloc, logical) = DiskStorageStats.readOfflineImageBytes(File(ct.imagePath))
                instMap[ct.id] = DiskUsageInfo(
                    allocatedBytes = alloc,
                    logicalBytes = logical.takeIf { it > 0L } ?: (ct.sizeGb.toLong() * DiskStorageStats.GIB),
                )
            }
        }
        val runningMountedVols = ociContainers
            .filter { ct -> live[ct.id]?.state?.let { it != "Stopped" } == true }
            .flatMap { ct -> ct.volumes.map { it.volumeName } }
            .toSet()
        val volMap = HashMap<String, Long>(ociVolumes.size)
        for (vol in ociVolumes) {
            if (vol.name !in runningMountedVols) {
                volMap[vol.name] = DiskStorageStats.readOfflineImageBytes(File(vol.imagePath)).first
            } else {
                stateFlow.value.volumeAllocatedBytes[vol.name]?.let { volMap[vol.name] = it }
            }
        }
        return instMap to volMap
    }
}
