package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.view.Display
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AegisAppContainer
import io.github.beingnoability.aegisbox.core.AegisForegroundService
import io.github.beingnoability.aegisbox.core.AegisRuntimeHolder
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.OciVolumeMountConfig
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin AndroidViewModel facade wiring [AegisAppContainer] and domain controllers
 * ([DesktopSessionController], [TerminalSessionController], [OciController], [InstancesController]).
 * Keeps exact public API compatibility for `AegisScreens.kt` while exposing isolated
 * [desktopState] and unmodified raw [terminalBytes] streams for Phases 2 & 3.
 */
class AegisViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private val cleanupExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "aegis-vm-cleanup").apply { isDaemon = true }
        }
    }

    private val container: AegisAppContainer = AegisRuntimeHolder.init(application)

    private val _state = MutableStateFlow(AegisUiState())
    val state: StateFlow<AegisUiState> = _state.asStateFlow()
    val uiState: StateFlow<AegisUiState> get() = state

    private val desktopController: DesktopSessionController = DesktopSessionController(
        app = application,
        scope = viewModelScope,
        daemon = container.daemonGateway,
        vault = container.vaultStore,
        tokenManager = container.tokenManager,
        activeMaintenanceIds = container.activeMaintenanceIds,
        hostStorageProvider = { _state.value.hostStorage },
        liveStatusesProvider = { _state.value.liveStatuses },
        onOpenWorkspaceDesktop = { _state.update { it.copy(selectedTab = 2, workspaceMode = 1) } },
        onConfigsMutated = { refreshConfigs() },
        onRefreshTelemetry = { refreshLiveTelemetry() },
        onStatusBanner = { msg -> _state.update { it.withBanner(msg) } },
    )

    private val terminalController: TerminalSessionController = TerminalSessionController(
        scope = viewModelScope,
        daemon = container.daemonGateway,
        liveStatusesProvider = { _state.value.liveStatuses },
        onOpenWorkspaceTerminal = { _state.update { it.copy(selectedTab = 2, workspaceMode = 0) } },
        onActiveSessionChanged = { activeId ->
            _state.update { st -> st.copy(activePtyInstanceId = activeId) }
        },
    )

    private val ociController: OciController = OciController(
        app = application,
        scope = viewModelScope,
        stateFlow = _state,
        daemon = container.daemonGateway,
        vault = container.vaultStore,
        secrets = container.secretVault,
        registryClientFactory = { container.createOciRegistryClient() },
        dnsPortProvider = { container.dnsServer.boundPort },
        effectiveProxyUrlProvider = { effectiveProxyUrl() },
        ociEgressProxyUrlProvider = { ensureOciEgressProxyUrl() },
        netRelayProvider = { ensureNetRelayPair() },
        closePtyIfAttached = { id -> if (terminalController.hasOpenSession(id)) terminalController.closePty(id) },
        refreshConfigs = { refreshConfigs() },
        refreshDaemonState = { refreshDaemonState() },
    )

    private val instancesController: InstancesController = InstancesController(
        app = application,
        scope = viewModelScope,
        stateFlow = _state,
        container = container,
        daemon = container.daemonGateway,
        vault = container.vaultStore,
        tokenManager = container.tokenManager,
        desktopController = desktopController,
        terminalController = terminalController,
        effectiveProxyUrlProvider = { effectiveProxyUrl() },
        refreshConfigs = { refreshConfigs() },
        refreshDaemonState = { refreshDaemonState() },
    )

    val desktopState: StateFlow<DesktopUiState> get() = desktopController.desktopState
    val terminalSessions: StateFlow<List<Int>> get() = terminalController.sessions
    val terminalChunks: SharedFlow<PtyChunk> get() = terminalController.terminalChunks
    val terminalBytes: SharedFlow<ByteArray> get() = terminalController.terminalBytes

    @Volatile
    private var daemonStatusCallback: ((Boolean, String) -> Unit)? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val liveTelemetryInFlight = AtomicBoolean(false)
    @Volatile
    private var lastNotifStateKey: String = ""

    private val runtimeEventListener: (Boolean) -> Unit = { stoppedAll ->
        if (stoppedAll) {
            cleanupExecutor.execute {
                runCatching { terminalController.closeAllPtys() }
                runCatching { desktopController.detachDesktopSurfaceSync() }
                desktopController.stopAllAudioBridges()
            }
        } else if (container.daemonGateway.isConnected) {
            refreshDaemonState()
        }
    }

    init {
        refreshConfigs()
        _state.update { it.copy(displayRefreshHz = desktopController.detectDeviceRefreshHz()) }
        registerVpnNetworkCallback()
        container.addRuntimeListener(runtimeEventListener)
        if (container.daemonGateway.isConnected) {
            _state.update {
                it.copy(
                    daemonConnected = true,
                    dnsPort = container.dnsServer.boundPort,
                    vpnProxyPort = container.vpnProxy.boundPort,
                    vpnActive = container.vpnProxy.isAndroidVpnActive(),
                    statusBanner = UiText.Res(R.string.msg_daemon_recovered),
                )
            }
            refreshDaemonState()
        }
    }

    private fun registerVpnNetworkCallback() {
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = syncVpnAutoState()
            override fun onAvailable(network: Network) = syncVpnAutoState()
            override fun onLost(network: Network) = syncVpnAutoState()
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    private fun unregisterVpnNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun syncVpnAutoState() {
        viewModelScope.launch(Dispatchers.IO) {
            val proxy = container.vpnProxy
            val vpnUp = proxy.isAndroidVpnActive()
            val prevUp = _state.value.vpnActive
            _state.update { it.copy(vpnActive = vpnUp, vpnProxyPort = proxy.boundPort) }
            if (vpnUp != prevUp && _state.value.vpnProxyMode == "auto" && container.daemonGateway.isConnected) {
                val url = effectiveProxyUrl()
                for ((id, st) in _state.value.liveStatuses.entries.toList()) {
                    if (st.isOci && st.ociNetworkMode == "isolated_net_ns") continue
                    runCatching { container.daemonGateway.updateProxyUrl(id, url) }
                }
            }
        }
    }

    private fun effectiveProxyUrl(): String? {
        val mode = _state.value.vpnProxyMode
        val proxy = container.vpnProxy
        val active = proxy.isAndroidVpnActive()
        val enabled = when (mode) {
            "on" -> true
            "auto" -> active || Build.VERSION.SDK_INT >= 35
            else -> false
        }
        if (!enabled) return null
        if (proxy.boundPort <= 0) proxy.start()
        return proxy.httpProxyUrl().takeIf { it.isNotBlank() }
    }

    private fun ensureOciEgressProxyUrl(): String? {
        val proxy = container.vpnProxy
        if (proxy.boundPort <= 0) proxy.start()
        return proxy.httpProxyUrl().takeIf { it.isNotBlank() }
    }

    private fun ensureNetRelayPair(): Pair<String, String>? =
        runCatching { container.netRelay.start() }.getOrNull()

    fun setVpnProxyMode(mode: String) {
        if (mode !in setOf("auto", "on", "off")) return
        _state.update { it.copy(vpnProxyMode = mode) }
        viewModelScope.launch(Dispatchers.IO) {
            val proxy = container.vpnProxy
            if (mode != "off" && proxy.boundPort <= 0) proxy.start()
            val url = effectiveProxyUrl()
            for ((id, st) in _state.value.liveStatuses.entries.toList()) {
                if (st.isOci && st.ociNetworkMode == "isolated_net_ns") continue
                runCatching { container.daemonGateway.updateProxyUrl(id, url) }
            }
            val label = UiMessageMapper.vpnModeLabel(mode)
            val msg = if (url != null) {
                UiText.Res(R.string.msg_proxy_set_active, label, proxy.boundPort)
            } else {
                UiText.Res(R.string.msg_proxy_set_direct, label)
            }
            _state.update {
                it.withBanner(msg).copy(
                    vpnActive = proxy.isAndroidVpnActive(),
                    vpnProxyPort = proxy.boundPort,
                )
            }
        }
    }

    fun cycleVpnProxyMode() {
        val order = listOf("auto", "on", "off")
        val next = order[(order.indexOf(_state.value.vpnProxyMode) + 1) % order.size]
        setVpnProxyMode(next)
    }

    fun selectTab(tab: Int) {
        val clamped = tab.coerceIn(0, 3)
        _state.update { it.copy(selectedTab = clamped) }
        if (clamped == 2 && _state.value.workspaceMode == 1) {
            ensureDesktopBootIfRunning()
        } else if (clamped == 0 || clamped == 1) {
            refreshLiveTelemetry()
        }
    }

    fun selectWorkspaceMode(mode: Int) {
        val clamped = mode.coerceIn(0, 1)
        _state.update { it.copy(workspaceMode = clamped) }
        if (clamped == 1) {
            ensureDesktopBootIfRunning()
        }
    }

    private fun ensureDesktopBootIfRunning() {
        val ds = desktopController.desktopState.value
        if (ds.x11Booting || ds.desktopBootPhase != DesktopBootPhase.IDLE) return
        val live = _state.value.liveStatuses
        val targetId = ds.desktopInstanceId?.takeIf { live[it]?.state == "Running" }
            ?: live.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
            ?: return
        desktopController.openDesktopTab(targetId)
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
                // Running: strictly read daemon-reported bytes (zero cross-domain SELinux stat!)
                instMap[cfg.id] = DiskUsageInfo(
                    allocatedBytes = st.diskUsedBytes,
                    logicalBytes = st.diskLogicalBytes.takeIf { it > 0L } ?: (cfg.sizeGb.toLong() * DiskStorageStats.GIB),
                    deltaAllocatedBytes = st.deltaUsedBytes,
                )
            } else {
                // Stopped/Offline: App-owned native app_data_file MCS -> direct Os.lstat st_blocks*512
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
                // Preserve last known allocated size while mounted to avoid cross-domain stat
                _state.value.volumeAllocatedBytes[vol.name]?.let { volMap[vol.name] = it }
            }
        }
        return instMap to volMap
    }

    fun refreshConfigs() {
        val vault = container.vaultStore
        val configs = vault.listConfigs()
        val ociContainers = vault.listOciContainers()
        val ociVolumes = vault.listOciVolumes()
        val live = _state.value.liveStatuses
        val (instDisk, volAlloc) = computeDualTrackStorageMaps(configs, ociContainers, ociVolumes, live)
        val hostStorage = DiskStorageStats.fromProbeOrFallback(_state.value.probeJson, vault.vaultRoot)
        _state.update {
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
                themeMode = AegisThemeMode.fromWire(vault.getThemeMode()),
                screenOffFreezeDelaySec = vault.getScreenOffFreezeDelaySec(),
                bootAutoStartEnabled = vault.isBootAutoStartGlobalEnabled(),
                bootCircuitTripped = vault.isBootCircuitBreakerTripped(),
            )
        }
    }

    fun connectDaemon() {
        val ctx = getApplication<Application>()
        _state.update { it.withBusy(UiText.Res(R.string.msg_daemon_connecting)) }
        viewModelScope.launch(Dispatchers.IO) {
            val port = container.dnsServer.start()
            val proxyPort = container.vpnProxy.start()
            val netRelayOk = runCatching { container.netRelay.start(); true }.getOrDefault(false)
            val vpnUp = container.vpnProxy.isAndroidVpnActive()
            _state.update {
                it.copy(
                    dnsPort = port,
                    vpnProxyPort = proxyPort,
                    vpnActive = vpnUp,
                    netRelayActive = netRelayOk,
                    displayRefreshHz = desktopController.refreshDeviceHz(),
                )
            }
            runCatching { AegisForegroundService.start(ctx, ctx.getString(R.string.notif_connecting, port)) }

            val statusCb: (Boolean, String) -> Unit = { connected, msg ->
                val localized = UiMessageMapper.mapDaemonStatus(connected, msg)
                _state.update { it.withBanner(localized, busy = false).copy(daemonConnected = connected) }
                if (connected) refreshDaemonState()
            }
            daemonStatusCallback = statusCb
            container.daemonGateway.startServerAndConnect(port, statusCb)
        }
    }

    fun refreshDaemonState() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val probe = JSONObject(container.daemonGateway.probeRawJson())
                val live = container.daemonGateway.listInstances().associateBy { it.id }
                val livePods = runCatching { container.daemonGateway.listPods().associateBy { it.podId } }
                    .getOrDefault(emptyMap())
                val relayPair = ensureNetRelayPair()
                if (relayPair != null) {
                    runCatching { container.daemonGateway.updateNetRelay(relayPair.first, relayPair.second) }
                }
                val vault = container.vaultStore
                val freshProxyUrl = effectiveProxyUrl()
                val ociAlwaysProxyUrl = ensureOciEgressProxyUrl()
                for ((runningId, st) in live) {
                    if (st.state == "Stopped") continue
                    if (!st.isOci) desktopController.ensureAudioBridgeForInstance(runningId)
                    val targetProxy = if (st.isOci && st.ociNetworkMode == "isolated_net_ns") ociAlwaysProxyUrl else freshProxyUrl
                    runCatching { container.daemonGateway.updateProxyUrl(runningId, targetProxy) }
                }
                val ctx = getApplication<Application>()
                val runningCount = live.values.count { it.state == "Running" }
                val frozenCount = live.values.count { it.state == "Frozen" }
                val storageGuardPaused = live.values.any { it.storageGuardFrozen }
                val notifSummary = when {
                    storageGuardPaused ->
                        ctx.getString(R.string.notif_summary_storage_guard)
                    runningCount > 0 && frozenCount > 0 ->
                        ctx.getString(R.string.notif_summary_running_paused, runningCount, frozenCount)
                    runningCount > 0 ->
                        ctx.getString(R.string.notif_summary_running, runningCount)
                    frozenCount > 0 ->
                        ctx.getString(R.string.notif_summary_paused, frozenCount)
                    else ->
                        ctx.getString(R.string.notif_summary_idle)
                }
                val notifKey = "$storageGuardPaused:$runningCount:$frozenCount"
                lastNotifStateKey = notifKey
                runCatching {
                    AegisForegroundService.start(
                        context = ctx,
                        statusText = notifSummary,
                        hasFrozen = frozenCount > 0,
                        hasRunning = runningCount > 0,
                    )
                }
                val hz = desktopController.refreshDeviceHz()
                val configs = vault.listConfigs()
                val ociContainers = vault.listOciContainers()
                val ociVolumes = vault.listOciVolumes()
                val (instDisk, volAlloc) = computeDualTrackStorageMaps(configs, ociContainers, ociVolumes, live)
                val hostStorage = DiskStorageStats.fromProbeOrFallback(probe, vault.vaultRoot)
                _state.update {
                    it.copy(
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
                        themeMode = AegisThemeMode.fromWire(vault.getThemeMode()),
                        liveStatuses = live,
                        vpnActive = container.vpnProxy.isAndroidVpnActive(),
                        vpnProxyPort = container.vpnProxy.boundPort,
                        displayRefreshHz = hz,
                        busy = false,
                        busyProgress = null,
                        busyLabel = null,
                        canCancelBusy = false,
                    )
                }
            }.onFailure { err ->
                _state.update { it.withBanner(UiText.Res(R.string.msg_refresh_failed, err.message.orEmpty()), busy = false) }
            }
        }
    }

    /**
     * Lightweight, single-flight live telemetry refresh for foreground visibility
     * (tab switches, Activity resume, and 5s ticks while a host/container is active).
     * Never mutates proxy/relay state and only updates the foreground notification on transition.
     */
    fun refreshLiveTelemetry() {
        if (!container.daemonGateway.isConnected || _state.value.busy) return
        if (!liveTelemetryInFlight.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val probe = JSONObject(container.daemonGateway.probeRawJson())
                val live = container.daemonGateway.listInstances().associateBy { it.id }
                val cur = _state.value
                val (instDisk, volAlloc) = computeDualTrackStorageMaps(
                    cur.configs,
                    cur.ociContainers,
                    cur.ociVolumes,
                    live,
                )
                val hostStorage = DiskStorageStats.fromProbeOrFallback(probe, container.vaultStore.vaultRoot)
                val runningCount = live.values.count { it.state == "Running" }
                val frozenCount = live.values.count { it.state == "Frozen" }
                val storageGuardPaused = live.values.any { it.storageGuardFrozen }
                val notifKey = "$storageGuardPaused:$runningCount:$frozenCount"
                if (notifKey != lastNotifStateKey) {
                    lastNotifStateKey = notifKey
                    val ctx = getApplication<Application>()
                    val notifSummary = when {
                        storageGuardPaused -> ctx.getString(R.string.notif_summary_storage_guard)
                        runningCount > 0 && frozenCount > 0 ->
                            ctx.getString(R.string.notif_summary_running_paused, runningCount, frozenCount)
                        runningCount > 0 -> ctx.getString(R.string.notif_summary_running, runningCount)
                        frozenCount > 0 -> ctx.getString(R.string.notif_summary_paused, frozenCount)
                        else -> ctx.getString(R.string.notif_summary_idle)
                    }
                    runCatching {
                        AegisForegroundService.start(
                            context = ctx,
                            statusText = notifSummary,
                            hasFrozen = frozenCount > 0,
                            hasRunning = runningCount > 0,
                        )
                    }
                }
                _state.update {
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

    // Instances & System delegates
    fun deployDistro(
        distroId: String,
        name: String,
        sizeGb: Int = 32,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
    ) = instancesController.deployDistro(distroId, name, sizeGb, desktopProfile)
    fun importSafTarball(
        uri: Uri,
        name: String = "custom-linux",
        sizeGb: Int = 32,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
    ) = instancesController.importSafTarball(uri, name, sizeGb, desktopProfile)
    fun startInstance(cfg: InstanceConfig) = instancesController.startInstance(cfg)
    fun stopInstance(id: Int) = instancesController.stopInstance(id)
    fun deleteInstance(id: Int) = instancesController.deleteInstance(id)
    fun toggleFreeze(id: Int, isFrozen: Boolean) = instancesController.toggleFreeze(id, isFrozen)
    fun trimInstance(id: Int) = instancesController.trimInstance(id)
    fun resizeInstanceDisk(cfg: InstanceConfig, newSizeGb: Int) = instancesController.resizeInstanceDisk(cfg, newSizeGb)
    fun setInstanceGpuMode(cfg: InstanceConfig, mode: String) = instancesController.setInstanceGpuMode(cfg, mode)
    fun setInstanceDriverProfile(cfg: InstanceConfig, profile: String) =
        instancesController.setInstanceDriverProfile(cfg, profile)
    fun setInstanceSudoPolicy(cfg: InstanceConfig, policy: String) =
        instancesController.setInstanceSudoPolicy(cfg, policy)
    fun setInstancePowerProfile(cfg: InstanceConfig, profile: String) =
        instancesController.setInstancePowerProfile(cfg, profile)
    fun toggleInstanceAutoStart(cfg: InstanceConfig) = instancesController.toggleInstanceAutoStart(cfg)
    fun toggleInstanceOciCtl(cfg: InstanceConfig) = instancesController.toggleInstanceOciCtl(cfg)
    fun setScreenOffFreezeDelay(sec: Int) = instancesController.setScreenOffFreezeDelay(sec)
    fun setThemeMode(mode: AegisThemeMode) = instancesController.setThemeMode(mode)
    fun toggleBootAutoStartGlobal() = instancesController.toggleBootAutoStartGlobal()
    fun resetBootCircuitBreaker() = instancesController.resetBootCircuitBreaker()
    fun createCheckpoint(cfg: InstanceConfig) = instancesController.createCheckpoint(cfg)
    fun rollbackCheckpoint(cfg: InstanceConfig) = instancesController.rollbackCheckpoint(cfg)
    fun commitCheckpoint(cfg: InstanceConfig) = instancesController.commitCheckpoint(cfg)
    fun sendSafFileToExchange(instId: Int, uri: Uri) = instancesController.sendSafFileToExchange(instId, uri)
    fun exportBackupViaSaf(cfg: InstanceConfig, safUri: Uri) = instancesController.exportBackupViaSaf(cfg, safUri)
    fun importBackupViaSaf(safUri: Uri) = instancesController.importBackupViaSaf(safUri)
    fun getSudoTokenExportCommand(instId: Int): String = instancesController.getSudoTokenExportCommand(instId)
    fun copySudoTokenToClipboard(context: Context, instId: Int) = instancesController.copySudoTokenToClipboard(context, instId)
    fun importDriverOverlayViaSaf(uri: Uri) = instancesController.importDriverOverlayViaSaf(uri)
    fun deleteDriverProfile(profile: String) = instancesController.deleteDriverProfile(profile)
    fun runIsolationSelfCheck(instId: Int) = instancesController.runIsolationSelfCheck(instId)
    fun prepareTracelessUninstall(onReady: (Intent) -> Unit) = instancesController.prepareTracelessUninstall(onReady)

    fun cancelBusyOperation() {
        instancesController.cancelDeploy()
        ociController.cancelOciPull()
        ociController.cancelComposeDeploy()
    }

    // Desktop & Audio delegates
    fun openDesktopTab(instId: Int) = desktopController.openDesktopTab(instId)
    fun setDesktopFullscreen(enabled: Boolean) = desktopController.setDesktopFullscreen(enabled)
    fun toggleFpsOverlay() = desktopController.toggleFpsOverlay()
    fun setDesktopResolutionPreset(presetId: String) = desktopController.setDesktopResolutionPreset(presetId)
    fun attachDesktopSurfaceAdaptive(
        instId: Int,
        surface: Surface,
        viewWidth: Int,
        viewHeight: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) = desktopController.attachDesktopSurfaceAdaptive(instId, surface, viewWidth, viewHeight, displayId)
    fun attachDesktopSurface(
        instId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        viewWidth: Int = width,
        viewHeight: Int = height,
        testPattern: Boolean = false,
        allowCpuFallback: Boolean = false,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) = desktopController.attachDesktopSurface(instId, surface, width, height, viewWidth, viewHeight, testPattern, allowCpuFallback, displayId)
    fun updateDesktopSurfaceSize(viewWidth: Int, viewHeight: Int) = desktopController.updateDesktopSurfaceSize(viewWidth, viewHeight)
    fun reconnectDesktopPresenter() = desktopController.reconnectDesktopPresenter()
    fun detachDesktopSurface(expectedSurface: Surface? = null) = desktopController.detachDesktopSurface(expectedSurface)
    fun toggleTouchpadMode() = desktopController.toggleTouchpadMode()
    fun sendPointerAbsolute(x: Int, y: Int) = desktopController.sendPointerAbsolute(x, y)
    fun sendPointerRelative(dx: Float, dy: Float) = desktopController.sendPointerRelative(dx, dy)
    fun sendPointerButton(button: Int, pressed: Boolean) = desktopController.sendPointerButton(button, pressed)
    fun sendPointerClick(button: Int) = desktopController.sendPointerClick(button)
    fun sendX11KeySym(keysym: Int, pressed: Boolean) = desktopController.sendX11KeySym(keysym, pressed)
    fun tapX11KeySym(keysym: Int) = desktopController.tapX11KeySym(keysym)
    fun tapX11Chord(modifierKeySym: Int, keySym: Int) = desktopController.tapX11Chord(modifierKeySym, keySym)
    fun sendDesktopText(text: String) = desktopController.sendDesktopText(text)
    fun launchRealX11Desktop(instId: Int) = desktopController.launchRealX11Desktop(instId)
    fun probeDesktopEnvironments(instId: Int) = desktopController.probeDesktopEnvironments(instId)
    fun setDefaultDesktopProfileOnly(cfg: InstanceConfig, profileId: String) =
        desktopController.setDefaultDesktopProfileOnly(cfg, profileId)
    fun installOrSwitchDesktopProfile(
        cfg: InstanceConfig,
        profileId: String,
        openDesktopAfter: Boolean,
        onDesktopOpened: () -> Unit = {},
    ) = desktopController.installOrSwitchDesktopProfile(
        cfg = cfg,
        profileId = profileId,
        openDesktopAfter = openDesktopAfter,
        startInstanceSync = { instancesController.startInstanceSync(it) },
        onDesktopOpened = onDesktopOpened,
    )
    fun cancelDesktopInstall(instId: Int) = desktopController.cancelDesktopInstall(instId)
    fun fallbackDesktopToOpenbox(instId: Int) = desktopController.fallbackDesktopToOpenbox(instId)
    fun launch3dGpuDemo(instId: Int) = desktopController.launch3dGpuDemo(instId)
    fun toggleExternalMonitor(activityContext: Context, displayId: Int) = desktopController.toggleExternalMonitor(activityContext, displayId)
    fun testContainerAudio(instId: Int) = desktopController.testContainerAudio(instId)

    // Terminal delegates
    fun attachTerminal(id: Int, cols: Int = 80, rows: Int = 24, forceReconnect: Boolean = false) =
        terminalController.attachTerminal(id, cols, rows, forceReconnect)
    fun replayTerminalSnapshotWithSeq(id: Int): Pair<Long, ByteArray> = terminalController.replaySnapshotWithSeq(id)
    fun replayTerminalBytesFor(id: Int): ByteArray = terminalController.replayBytesFor(id)
    fun sendTerminalBytes(text: String) = terminalController.sendTerminalBytes(text)
    fun sendRawTerminalBytes(bytes: ByteArray, instanceId: Int? = null) =
        terminalController.sendRawTerminalBytes(bytes, instanceId ?: terminalController.activePtyInstanceId)
    fun resizeTerminal(id: Int, cols: Int, rows: Int) = terminalController.resizeTerminal(id, cols, rows)
    fun resizeTerminal(cols: Int, rows: Int) = terminalController.resizeTerminal(cols, rows)
    fun clearTerminal() = terminalController.clearTerminal()
    fun closePty(id: Int) = terminalController.closePty(id)
    fun closePty() = terminalController.closePty()
    fun closeAllPtys() = terminalController.closeAllPtys()

    // OCI & Pod delegates
    fun readComposeYamlViaSaf(uri: Uri, onLoaded: (String) -> Unit) = ociController.readComposeYamlViaSaf(uri, onLoaded)
    fun cancelComposeDeploy() = ociController.cancelComposeDeploy()
    fun deployComposeStack(yamlText: String) = ociController.deployComposeStack(yamlText)
    fun startPod(podId: String) = ociController.startPod(podId)
    fun stopPod(podId: String) = ociController.stopPod(podId)
    fun deletePod(podId: String) = ociController.deletePod(podId)
    suspend fun loadOciContainerSecretsResult(containerId: Int): Result<Map<String, String>> =
        ociController.loadOciContainerSecretsResult(containerId)
    fun saveOciMirrors(mirrors: List<String>) = ociController.saveOciMirrors(mirrors)
    fun saveRegistryCred(rawHost: String, username: String, password: String) =
        ociController.saveRegistryCred(rawHost, username, password)
    fun deleteRegistryCred(hostPort: String) = ociController.deleteRegistryCred(hostPort)
    fun pullOciImage(rawRef: String) = ociController.pullOciImage(rawRef)
    fun importOciArchiveViaSaf(uri: Uri) = ociController.importOciArchiveViaSaf(uri)
    fun deleteOciImage(id: String) = ociController.deleteOciImage(id)
    fun createNamedVolume(name: String, sizeGb: Int = 8) = ociController.createNamedVolume(name, sizeGb)
    fun resizeNamedVolume(vol: OciVolumeConfig, newSizeGb: Int) = ociController.resizeNamedVolume(vol, newSizeGb)
    fun trimNamedVolume(vol: OciVolumeConfig) = ociController.trimNamedVolume(vol)
    fun deleteNamedVolume(name: String) = ociController.deleteNamedVolume(name)
    fun createAndRunOciContainer(
        image: OciImageRecord,
        name: String,
        networkMode: String,
        ports: List<OciPortConfig>,
        volumes: List<OciVolumeMountConfig>,
        plainEnv: List<String>,
        secretEnv: Map<String, String>,
        workingDir: String,
        user: String,
        entrypointOverride: List<String>?,
        cmdOverride: List<String>,
        memoryLimitMb: Int = 512,
        powerProfile: String = "server",
        restartPolicy: String = "no",
        sizeGb: Int = 2,
    ) = ociController.createAndRunOciContainer(
        image, name, networkMode, ports, volumes, plainEnv, secretEnv, workingDir, user,
        entrypointOverride, cmdOverride, memoryLimitMb, powerProfile, restartPolicy, sizeGb,
    )
    fun updateOciContainer(updated: OciContainerConfig, secretEnv: Map<String, String>, restartNow: Boolean) =
        ociController.updateOciContainer(updated, secretEnv, restartNow)
    fun recreateOciContainerRootfs(
        cfg: OciContainerConfig,
        newImage: OciImageRecord,
        keepCustomCmd: Boolean = false,
        restartAfter: Boolean = true,
    ) = ociController.recreateOciContainerRootfs(cfg, newImage, keepCustomCmd, restartAfter)
    fun startOciContainer(cfg: OciContainerConfig) = ociController.startOciContainer(cfg)
    fun restartOciContainer(cfg: OciContainerConfig) = ociController.restartOciContainer(cfg)
    fun stopOciContainer(id: Int) = ociController.stopOciContainer(id)
    fun deleteOciContainer(id: Int) = ociController.deleteOciContainer(id)
    fun trimOciContainer(id: Int) = instancesController.trimInstance(id)
    fun exportOciLogsViaSaf(id: Int, uri: Uri) = ociController.exportOciLogsViaSaf(id, uri)
    fun openOciLogs(id: Int) = ociController.openOciLogs(id)
    fun closeOciLogs() = ociController.closeOciLogs()

    override fun onCleared() {
        container.daemonGateway.clearStatusListener(daemonStatusCallback)
        daemonStatusCallback = null
        container.removeRuntimeListener(runtimeEventListener)
        unregisterVpnNetworkCallback()
        desktopController.stopWatchingExternalDisplays()
        desktopController.clearActiveSurfaceRef()
        val ptysToClose = terminalController.detachAllHandlesForCleanup()
        cleanupExecutor.execute {
            ptysToClose.forEach { runCatching { it.close() } }
            runCatching { desktopController.detachDesktopSurfaceSync() }
            desktopController.stopAllAudioBridges()
        }
        super.onCleared()
    }
}
