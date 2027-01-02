package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.view.Display
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AegisAppContainer
import io.github.beingnoability.aegisbox.core.AegisForegroundService
import io.github.beingnoability.aegisbox.core.AegisRuntimeHolder
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.core.AppLocaleHelper
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DistroLocaleScripts
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.GeneratedSshKeyPair
import io.github.beingnoability.aegisbox.core.IncomingShareParseResult
import io.github.beingnoability.aegisbox.core.IncomingShareParser
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.InstanceSshConfig
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.OciVolumeMountConfig
import io.github.beingnoability.aegisbox.core.PendingShareBatch
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopViewportState
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyLayoutConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thin AndroidViewModel facade wiring [AegisAppContainer] and domain controllers
 * ([DesktopSessionController], [TerminalSessionController], [OciController], [InstancesController],
 * [AegisTelemetryController]). Preserves full API compatibility for Compose UI screens.
 */
class AegisViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private val cleanupExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "aegis-vm-cleanup").apply { isDaemon = true }
        }
    }

    private val container: AegisAppContainer = AegisRuntimeHolder.init(application)
    private val wipeEpoch = AtomicLong(0L)

    private val _state = MutableStateFlow(
        AegisUiState(appLanguageMode = AppLocaleHelper.getCurrentLanguageMode(application))
    )
    val state: StateFlow<AegisUiState> = _state.asStateFlow()
    val uiState: StateFlow<AegisUiState> get() = state

    private fun hostPageSizeBytes(): Long =
        _state.value.probeJson?.optLong("page_size", 0L)?.takeIf { it > 0L }
            ?: runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)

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
        pageSizeProvider = ::hostPageSizeBytes,
        audioBridges = container.audioBridges,
        onExternalInputReleased = { externalInputController.onExternalInputReleased(it) },
    )

    private val externalInputController: ExternalInputController = ExternalInputController(
        scope = viewModelScope, daemon = container.daemonGateway, context = application,
        appStateFlow = _state, desktopStateFlow = desktopController.desktopState,
        onGrabbedMouseChanged = { desktopController.setExternalDisplayHideSystemCursor(it) },
    )

    private val usbController: UsbPassthroughController = UsbPassthroughController(
        scope = viewModelScope, daemon = container.daemonGateway, context = application, appStateFlow = _state,
        instanceNameProvider = { id -> _state.value.configs.firstOrNull { it.id == id }?.name ?: _state.value.liveStatuses[id]?.name ?: "Host #$id" },
        hasRunningDesktopHost = { _state.value.liveStatuses.values.any { !it.isOci && it.state == "Running" } },
    )

    private val terminalController: TerminalSessionController = TerminalSessionController(
        scope = viewModelScope, daemon = container.daemonGateway, liveStatusesProvider = { _state.value.liveStatuses },
        onOpenWorkspaceTerminal = { _state.update { it.copy(selectedTab = 2, workspaceMode = 0) } },
        onActiveSessionChanged = { activeId -> _state.update { st -> st.copy(activePtyInstanceId = activeId) } },
        pageSizeProvider = ::hostPageSizeBytes,
        stringResolver = { resId -> getApplication<Application>().getString(resId) },
        formatStringResolver = { resId, args -> getApplication<Application>().getString(resId, *args) },
    )

    private val workstationPrefs: WorkstationPrefsController = WorkstationPrefsController(
        vault = container.vaultStore, stateFlow = _state, desktopController = desktopController,
    )

    private val telemetryController: AegisTelemetryController = AegisTelemetryController(
        app = application, scope = viewModelScope, stateFlow = _state, container = container,
        desktopController = desktopController, effectiveProxyUrlProvider = { effectiveProxyUrl() },
        ociEgressProxyUrlProvider = { ensureOciEgressProxyUrl() }, netRelayProvider = { ensureNetRelayPair() },
        onUpgradeStaleDaemon = { upgradeStaleDaemon() },
        onUsbTelemetrySignal = { gen, cnt -> usbController.onTelemetrySignal(gen, cnt) },
        wipeEpoch = wipeEpoch,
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

    private val sshController: InstanceSshController = InstanceSshController(
        scope = viewModelScope,
        daemon = container.daemonGateway,
        vault = container.vaultStore,
        activeMaintenanceIds = container.activeMaintenanceIds,
        isInstanceMaintenanceBusy = { id ->
            id in container.activeMaintenanceIds ||
                desktopController.desktopState.value.desktopInstallInstanceId == id
        },
        liveStatusesProvider = { _state.value.liveStatuses },
        onConfigsMutated = { refreshConfigs() },
        onStatusBanner = { msg -> _state.update { it.withBanner(msg) } },
    )

    private val updateController: AppUpdateController = AppUpdateController(scope = viewModelScope)
    private val turnipController: TurnipRuntimeController = TurnipRuntimeController(container.vaultStore, container.turnipDownloader, viewModelScope)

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
        onInstanceStarted = { sshController.autoStartSshIfReady(it) },
        onInstanceStopped = { sshController.onInstanceStopped(it) },
        wipeEpoch = wipeEpoch,
        onCancelActiveOperations = {
            ociController.cancelOciPull()
            ociController.cancelComposeDeploy()
            turnipController.cancelDownload()
            incomingShareJob?.cancel()
            incomingShareJob = null
        },
        onResetSubControllers = {
            sshController.resetAll()
            telemetryController.resetNotificationCache()
            turnipController.refreshStatus()
        },
    )

    private val distroMirrorController: DistroMirrorController = DistroMirrorController(
        app = application, scope = viewModelScope, stateFlow = _state, container = container,
        daemon = container.daemonGateway, vault = container.vaultStore, refreshConfigs = { refreshConfigs() },
    )

    val desktopState: StateFlow<DesktopUiState> get() = desktopController.desktopState
    val externalInputState: StateFlow<ExternalInputUiState> get() = externalInputController.state
    val usbState: StateFlow<UsbPassthroughUiState> get() = usbController.state
    val remoteClipboardEvents: SharedFlow<String> get() = desktopController.remoteClipboardEvents
    val mirrorSpeedState: StateFlow<DistroMirrorSpeedUiState> get() = distroMirrorController.speedState
    val sshStates: StateFlow<Map<Int, InstanceSshLiveState>> get() = sshController.sshStates
    val updateState: StateFlow<AppUpdateUiState> get() = updateController.state
    val turnipState: StateFlow<TurnipRuntimeUiState> get() = turnipController.state
    val terminalSessions: StateFlow<List<Int>> get() = terminalController.sessions
    val terminalChunks: SharedFlow<PtyChunk> get() = terminalController.terminalChunks
    val terminalBytes: SharedFlow<ByteArray> get() = terminalController.terminalBytes

    @Volatile
    private var daemonStatusCallback: ((Boolean, String) -> Unit)? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val daemonUpgradeInFlight = AtomicBoolean(false)
    private var incomingShareJob: Job? = null

    private val runtimeEventListener: (Boolean) -> Unit = { stoppedAll ->
        if (stoppedAll) {
            _state.value.configs.forEach { sshController.onInstanceStopped(it.id) }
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
        _state.update {
            it.copy(
                displayRefreshHz = desktopController.detectDeviceRefreshHz(),
                hostHasIpv6 = container.networkMonitor.state.value.hasIpv6,
            )
        }
        viewModelScope.launch {
            container.networkMonitor.state.collect { snap ->
                _state.update { cur ->
                    if (cur.hostHasIpv6 == snap.hasIpv6) cur else cur.copy(hostHasIpv6 = snap.hasIpv6)
                }
            }
        }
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
                val targets = _state.value.liveStatuses.entries.filter { (_, st) ->
                    st.state != "Stopped" && !st.transparentNetActive && !(st.isOci && st.ociNetworkMode == "isolated_net_ns")
                }
                if (targets.isNotEmpty()) {
                    val url = effectiveProxyUrl()
                    proxy.unixBridgeEndpoint()?.let { (s, t) -> runCatching { container.daemonGateway.updateVpnProxyBridge(s, t) } }
                    _state.update { it.copy(vpnProxyPort = proxy.boundPort) }
                    for ((id, _) in targets) {
                        runCatching { container.daemonGateway.updateProxyUrl(id, url) }
                    }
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
        if (proxy.boundPort <= 0 || proxy.unixBridgeEndpoint() == null) proxy.start()
        return proxy.httpProxyUrl().takeIf { it.isNotBlank() }
    }

    private fun ensureOciEgressProxyUrl(): String? {
        val proxy = container.vpnProxy
        if (proxy.boundPort <= 0 || proxy.unixBridgeEndpoint() == null) proxy.start()
        return proxy.httpProxyUrl().takeIf { it.isNotBlank() }
    }

    private fun ensureNetRelayPair(): Pair<String, String>? =
        runCatching { container.netRelay.start() }.getOrNull()

    fun consumeStatusBanner(eventId: Long) {
        _state.update { cur -> cur.consumeStatusBanner(eventId) }
    }

    fun setAppLanguage(mode: AppLanguageMode) {
        val app = getApplication<Application>()
        AppLocaleHelper.setApplicationLanguage(app, mode)
        _state.update { it.copy(appLanguageMode = mode) }
        telemetryController.resetNotificationCache()
        AegisForegroundService.refreshLocale(app)
    }

    fun syncAppLanguageFromSystem() {
        val app = getApplication<Application>()
        val current = AppLocaleHelper.getCurrentLanguageMode(app)
        if (_state.value.appLanguageMode != current) {
            _state.update { it.copy(appLanguageMode = current) }
            telemetryController.resetNotificationCache()
            AegisForegroundService.refreshLocale(app)
        }
    }

    fun setVpnProxyMode(mode: String) {
        if (mode !in setOf("auto", "on", "off")) return
        _state.update { it.copy(vpnProxyMode = mode) }
        viewModelScope.launch(Dispatchers.IO) {
            val proxy = container.vpnProxy
            if (mode != "off" && (proxy.boundPort <= 0 || proxy.unixBridgeEndpoint() == null)) proxy.start()
            proxy.unixBridgeEndpoint()?.let { (sockPath, tok) ->
                runCatching { container.daemonGateway.updateVpnProxyBridge(sockPath, tok) }
            }
            val url = effectiveProxyUrl()
            for ((id, st) in _state.value.liveStatuses.entries.toList()) {
                if (st.transparentNetActive || (st.isOci && st.ociNetworkMode == "isolated_net_ns")) continue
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

    fun refreshConfigs() {
        telemetryController.refreshConfigs()
        workstationPrefs.syncFromVault()
    }
    fun refreshDaemonState() = telemetryController.refreshDaemonState(userInitiated = false)
    fun refreshHostOverview() = telemetryController.refreshDaemonState(userInitiated = true)
    fun refreshLiveTelemetry() = telemetryController.refreshLiveTelemetry()

    fun connectDaemon() {
        val ctx = getApplication<Application>()
        _state.update { it.withBusy(UiText.Res(R.string.msg_daemon_connecting)) }
        viewModelScope.launch(Dispatchers.IO) {
            val port = container.dnsServer.start()
            val netRelayOk = runCatching { container.netRelay.start(); true }.getOrDefault(false)
            val proxyPort = if (!netRelayOk) container.vpnProxy.start() else container.vpnProxy.boundPort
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

            val connectEpoch = wipeEpoch.get()
            val statusCb: (Boolean, String) -> Unit = { connected, msg ->
                if (wipeEpoch.get() == connectEpoch) {
                    val localized = UiMessageMapper.mapDaemonStatus(connected, msg)
                    _state.update { it.withBanner(localized, busy = false).copy(daemonConnected = connected) }
                    if (connected) refreshDaemonState()
                }
            }
            daemonStatusCallback = statusCb
            container.daemonGateway.startServerAndConnect(port, statusCb)
        }
    }

    private fun upgradeStaleDaemon() {
        if (!daemonUpgradeInFlight.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                _state.update { it.withBusy(UiText.Res(R.string.msg_daemon_upgrading)).copy(daemonConnected = false) }
                runCatching { container.daemonGateway.shutdownDaemon() }
                delay(450L)
                connectDaemon()
            } finally {
                daemonUpgradeInFlight.set(false)
            }
        }
    }

    // Instances & System delegates
    fun deployDistro(
        distroId: String, name: String, sizeGb: Int = 32, desktopProfile: String = DesktopProfiles.DEFAULT_ID,
        packageMirrorId: String = "", customMirrorUrl: String = "", sshEnabled: Boolean = false,
        guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    ) = instancesController.deployDistro(distroId, name, sizeGb, desktopProfile, packageMirrorId, customMirrorUrl, sshEnabled, guestLocale)
    fun checkForUpdates() = updateController.checkForUpdates()
    private fun isInstanceActiveRunning(id: Int): Boolean {
        val st = _state.value.liveStatuses[id]?.state
        return st != null && !st.equals("Stopped", ignoreCase = true) && !st.equals("frozen", ignoreCase = true)
    }
    fun probeInstanceSsh(cfg: InstanceConfig) = sshController.probeInstanceSsh(cfg, isInstanceActiveRunning(cfg.id))
    fun saveAndApplyInstanceSsh(cfg: InstanceConfig, ssh: InstanceSshConfig) {
        val live = _state.value.liveStatuses[cfg.id]
        val frozen = live?.state.equals("frozen", ignoreCase = true)
        val running = live != null && !live.state.equals("Stopped", ignoreCase = true)
        sshController.saveAndApplySsh(cfg, ssh, running, frozen)
    }
    fun stopInstanceSsh(cfg: InstanceConfig) = sshController.stopInstanceSsh(cfg, isInstanceActiveRunning(cfg.id))
    fun usedSshPortsExcluding(instanceId: Int): Set<Int> = sshController.usedPortsExcluding(instanceId)
    fun generateSshKeyPair(): GeneratedSshKeyPair = sshController.generateKeyPair()
    fun loadCachedMirrorSpeeds(distroId: String?) = distroMirrorController.loadCachedSpeedResults(distroId)
    fun runMirrorSpeedTest(distroId: String?, customUrl: String = "") =
        distroMirrorController.runSpeedTest(distroId, customUrl)
    fun cancelMirrorSpeedTest() = distroMirrorController.cancelSpeedTest()
    fun setDefaultDistroMirror(mirrorId: String) = distroMirrorController.setDefaultDistroMirror(mirrorId)
    fun setInstanceMirror(cfg: InstanceConfig, mirrorId: String, customUrl: String = "") =
        distroMirrorController.setInstanceMirror(cfg, mirrorId, customUrl)
    fun importSafTarball(
        uri: Uri,
        name: String = "custom-linux",
        sizeGb: Int = 32,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
        guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    ) = instancesController.importSafTarball(uri, name, sizeGb, desktopProfile, guestLocale)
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
    fun updateInstanceNetworkMode(id: Int, mode: String) =
        instancesController.updateInstanceNetworkMode(id, mode)
    fun setInstanceGuestLocale(cfg: InstanceConfig, locale: String) =
        instancesController.setInstanceGuestLocale(cfg, locale)
    fun applyInstanceLocalePackages(cfg: InstanceConfig) =
        instancesController.applyInstanceLocalePackages(cfg)
    fun toggleInstanceAutoStart(cfg: InstanceConfig) = instancesController.toggleInstanceAutoStart(cfg)
    fun toggleInstanceOciCtl(cfg: InstanceConfig) = instancesController.toggleInstanceOciCtl(cfg)
    fun updateInstanceClipboardSync(id: Int, enabled: Boolean) =
        instancesController.updateInstanceClipboardSync(id, enabled) { instId, en ->
            if (desktopState.value.desktopInstanceId == instId) {
                desktopController.setClipboardSyncPreference(en)
            }
        }
    fun onDesktopClipboardFocusChanged(focused: Boolean) =
        desktopController.onDesktopClipboardFocusChanged(focused)
    fun onAndroidClipboardInspect(
        timestampMs: Long,
        isSensitive: Boolean,
        isText: Boolean,
        isAegisOrigin: Boolean,
        readText: () -> String?,
    ) = desktopController.onAndroidClipboardInspect(timestampMs, isSensitive, isText, isAegisOrigin, readText)
    fun onAndroidClipboardWritten(timestampMs: Long) =
        desktopController.onAndroidClipboardWritten(timestampMs)
    fun handleIncomingShareIntent(intent: Intent) {
        val app = getApplication<Application>()
        incomingShareJob?.cancel()
        incomingShareJob = viewModelScope.launch(Dispatchers.IO) {
            when (val res = IncomingShareParser.parse(intent, app)) {
                IncomingShareParseResult.NotAShareIntent -> Unit
                IncomingShareParseResult.TextOnlyUnsupported ->
                    _state.update { it.withBanner(UiText.Res(R.string.share_err_text_only)) }
                IncomingShareParseResult.AllBlockedOrEmpty ->
                    _state.update { it.withBanner(UiText.Res(R.string.share_err_blocked_uri)) }
                is IncomingShareParseResult.Ready ->
                    _state.update { it.copy(pendingShareBatch = res.batch) }
            }
        }
    }
    fun dismissPendingShare() = _state.update { it.copy(pendingShareBatch = null) }
    fun deliverPendingShareToInstance(instId: Int) {
        if (_state.value.busy) return
        var batch: PendingShareBatch? = null
        _state.update { cur ->
            if (cur.busy || cur.pendingShareBatch == null) {
                batch = null
                cur
            } else {
                batch = cur.pendingShareBatch
                cur.copy(pendingShareBatch = null)
            }
        }
        val ready = batch ?: return
        instancesController.sendSafFilesToExchange(instId, ready.items)
    }
    fun setScreenOffFreezeDelay(sec: Int) = instancesController.setScreenOffFreezeDelay(sec)
    fun setThemeMode(mode: AegisThemeMode) = instancesController.setThemeMode(mode)
    fun toggleBootAutoStartGlobal() = instancesController.toggleBootAutoStartGlobal()
    fun resetBootCircuitBreaker() = instancesController.resetBootCircuitBreaker()
    fun createCheckpoint(cfg: InstanceConfig) = instancesController.createCheckpoint(cfg)
    fun rollbackCheckpoint(cfg: InstanceConfig) = instancesController.rollbackCheckpoint(cfg)
    fun commitCheckpoint(cfg: InstanceConfig) = instancesController.commitCheckpoint(cfg)
    fun sendSafFileToExchange(instId: Int, uri: Uri) = instancesController.sendSafFileToExchange(instId, uri)
    fun listExchangeFiles(id: Int, onResult: ((Result<List<ExchangeFileEntry>>) -> Unit)? = null) =
        instancesController.listExchangeFiles(id, onResult)
    fun exportExchangeFileToUri(id: Int, guestFilename: String, uri: Uri) =
        instancesController.exportExchangeFileToUri(id, guestFilename, uri)
    fun exportBackupViaSaf(cfg: InstanceConfig, safUri: Uri) = instancesController.exportBackupViaSaf(cfg, safUri)
    fun importBackupViaSaf(safUri: Uri) = instancesController.importBackupViaSaf(safUri)
    fun getSudoTokenExportCommand(instId: Int): String = instancesController.getSudoTokenExportCommand(instId)
    fun copySudoTokenToClipboard(context: Context, instId: Int) = instancesController.copySudoTokenToClipboard(context, instId)
    fun importDriverOverlayViaSaf(uri: Uri) = instancesController.importDriverOverlayViaSaf(uri)
    fun deleteDriverProfile(profile: String) = instancesController.deleteDriverProfile(profile)
    fun refreshTurnipStatus() = turnipController.refreshStatus()
    fun checkTurnipUpdate() = turnipController.checkForUpdate()
    fun downloadOfficialTurnip() = turnipController.downloadAndInstall()
    fun cancelTurnipDownload() = turnipController.cancelDownload()
    fun removeOfficialTurnip() = turnipController.removeOfficialTurnip()
    fun runIsolationSelfCheck(instId: Int) = instancesController.runIsolationSelfCheck(instId)
    fun prepareTracelessUninstall(onReady: (TracelessUninstallPayload) -> Unit) =
        instancesController.prepareTracelessUninstall(onReady)

    fun cancelBusyOperation() {
        instancesController.cancelDeploy()
        ociController.cancelOciPull()
        ociController.cancelComposeDeploy()
    }

    // Desktop, Workstation Prefs & Audio delegates
    fun setDesktopAspectMode(modeId: String) = workstationPrefs.setDesktopAspectMode(modeId)
    fun setDesktopDisplayScale(scaleId: String) = workstationPrefs.setDesktopDisplayScale(scaleId)
    fun setDesktopInputMode(modeId: String) = workstationPrefs.setDesktopInputMode(modeId)
    fun toggleDesktopInputMode(): DesktopInputMode = workstationPrefs.toggleDesktopInputMode()
    fun setDesktopTouchSensitivity(sensitivity: Float) = workstationPrefs.setDesktopTouchSensitivity(sensitivity)
    fun setDesktopNaturalScroll(enabled: Boolean) = workstationPrefs.setDesktopNaturalScroll(enabled)
    fun setDesktopZeroLatencyTap(enabled: Boolean) = workstationPrefs.setDesktopZeroLatencyTap(enabled)
    fun setDesktopThreeFingerTap(actionId: String) = workstationPrefs.setDesktopThreeFingerTap(actionId)
    fun setDesktopTouchPinchMode(modeId: String) = workstationPrefs.setDesktopTouchPinchMode(modeId)
    fun setDesktopAutoCaptureExternalInput(enabled: Boolean) = workstationPrefs.setDesktopAutoCaptureExternalInput(enabled)
    fun refreshExternalInputDevices() = externalInputController.refreshDevices()
    fun toggleExternalInputCapture() = externalInputController.toggleCapture()
    fun setExternalInputCaptureRequested(requested: Boolean) = externalInputController.setCaptureRequested(requested)
    fun updateExternalInputAppLifecycle(desktopTabActive: Boolean, activityResumed: Boolean, modalOpen: Boolean) {
        externalInputController.updateAppLifecycle(desktopTabActive, activityResumed, modalOpen)
        usbController.setActivityResumed(activityResumed)
    }
    fun refreshUsbDevices() = usbController.refreshDevices()
    fun attachUsbDevice(instanceId: Int, sysfsId: String) = usbController.attach(instanceId, sysfsId)
    fun detachUsbDevice(instanceId: Int, sysfsId: String, forceKillHolders: Boolean = false) =
        usbController.detach(instanceId, sysfsId, forceKillHolders)
    fun setUsbSheetVisible(visible: Boolean) = usbController.setSheetVisible(visible)
    fun dismissUsbForceDetachPrompt() = usbController.dismissForceDetachPrompt()
    fun consumeUsbBanner(eventId: Long) = usbController.consumeBanner(eventId)
    fun updateExternalInputDesktopLease(hasWindowFocus: Boolean, hudMenuExpanded: Boolean, desktopModalOpen: Boolean) =
        externalInputController.updateDesktopLease(hasWindowFocus, hudMenuExpanded, desktopModalOpen)
    fun setDesktopCutoutSafeArea(enabled: Boolean) = workstationPrefs.setDesktopCutoutSafeArea(enabled)
    fun setDesktopAutoFullscreen(enabled: Boolean) = workstationPrefs.setDesktopAutoFullscreen(enabled)
    fun setDesktopCanvasOrientation(orientationId: String) = workstationPrefs.setDesktopCanvasOrientation(orientationId)
    fun toggleDesktopCanvasOrientation(currentlyPortrait: Boolean = false): DesktopCanvasOrientation = workstationPrefs.toggleDesktopCanvasOrientation(currentlyPortrait)
    fun setDesktopFullscreenOrientation(modeId: String) = workstationPrefs.setDesktopFullscreenOrientation(modeId)
    fun setDesktopKeepScreenOn(enabled: Boolean) = workstationPrefs.setDesktopKeepScreenOn(enabled)
    fun setDesktopHudStyle(styleId: String) = workstationPrefs.setDesktopHudStyle(styleId)
    fun setDesktopHudAnchor(edge: String, yFraction: Float) = workstationPrefs.setDesktopHudAnchor(edge, yFraction)
    fun resetDesktopHudAnchor() = workstationPrefs.resetDesktopHudAnchor()
    fun toggleDesktopHudQuickAction(actionId: String): Boolean = workstationPrefs.toggleDesktopHudQuickAction(actionId)
    fun resetDesktopHudQuickActions() = workstationPrefs.resetDesktopHudQuickActions()
    fun setTerminalFontSizeSp(sizeSp: Int) = workstationPrefs.setTerminalFontSizeSp(sizeSp)
    fun updateReferenceDisplayBounds(longPx: Int, shortPx: Int) = desktopController.updateReferenceDisplayBounds(longPx, shortPx)
    fun saveExtraKeysLayout(target: String, layout: ExtraKeyLayoutConfig) = workstationPrefs.saveExtraKeysLayout(target, layout)
    fun saveExtraKeysRawJson(target: String, rawJson: String): Result<ExtraKeyLayoutConfig> = workstationPrefs.saveExtraKeysRawJson(target, rawJson)
    fun setShareExtraKeysLayout(shared: Boolean) = workstationPrefs.setShareExtraKeysLayout(shared)
    fun resetExtraKeysLayout(target: String) = workstationPrefs.resetExtraKeysLayout(target)
    fun openDesktopTab(instId: Int) = desktopController.openDesktopTab(instId)
    fun setDesktopFullscreen(enabled: Boolean) = desktopController.setDesktopFullscreen(enabled)
    fun setSessionOrientationOverride(mode: DesktopOrientationMode?) = desktopController.setSessionOrientationOverride(mode)
    fun resetPointerSubpixelRemainder() = desktopController.resetPointerSubpixelRemainder()
    fun toggleFpsOverlay() = desktopController.toggleFpsOverlay()
    fun setDesktopResolutionPreset(presetId: String) = workstationPrefs.setDesktopAspectMode(presetId)
    fun updateDesktopViewport(viewport: DesktopViewportState) = desktopController.updateDesktopViewport(viewport)
    fun attachDesktopSurfaceAdaptive(instId: Int, surface: Surface, viewWidth: Int, viewHeight: Int, displayId: Int = Display.DEFAULT_DISPLAY) =
        desktopController.attachDesktopSurfaceAdaptive(instId, surface, viewWidth, viewHeight, displayId)
    fun attachDesktopSurface(
        instId: Int, surface: Surface, width: Int, height: Int, viewWidth: Int = width, viewHeight: Int = height,
        testPattern: Boolean = false, allowCpuFallback: Boolean = false, displayId: Int = Display.DEFAULT_DISPLAY,
    ) = desktopController.attachDesktopSurface(instId, surface, width, height, viewWidth, viewHeight, testPattern, allowCpuFallback, displayId)
    fun updateDesktopSurfaceSize(viewWidth: Int, viewHeight: Int, imeVisible: Boolean = false) =
        desktopController.updateDesktopSurfaceSize(viewWidth, viewHeight, imeVisible)
    fun reconnectDesktopPresenter() = desktopController.reconnectDesktopPresenter()
    fun detachDesktopSurface(expectedSurface: Surface? = null) = desktopController.detachDesktopSurface(expectedSurface)
    fun toggleTouchpadMode() { workstationPrefs.toggleDesktopInputMode() }
    fun sendPointerAbsolute(x: Int, y: Int) = desktopController.sendPointerAbsolute(x, y)
    fun sendPointerRelative(dx: Float, dy: Float) = desktopController.sendPointerRelative(dx, dy)
    fun sendPointerMoveExact(dx: Float, dy: Float) = desktopController.sendPointerMoveExact(dx, dy)
    fun sendPointerButton(button: Int, pressed: Boolean) = desktopController.sendPointerButton(button, pressed)
    fun sendPointerClick(button: Int) = desktopController.sendPointerClick(button)
    fun sendAtomicChord(modifierKeySyms: List<Int>, mainKeySym: Int) = desktopController.sendAtomicChord(modifierKeySyms, mainKeySym)
    fun sendAtomicPointerClick(modifierKeySyms: List<Int>, button: Int) = desktopController.sendAtomicPointerClick(modifierKeySyms, button)
    fun sendAtomicScroll(modifierKeySyms: List<Int>, button: Int) = desktopController.sendAtomicScroll(modifierKeySyms, button)
    fun sendSmoothScroll(dx1000: Int, dy1000: Int) = desktopController.sendSmoothScroll(dx1000, dy1000)
    fun sendTouchEvent(touchId: Int, phase: Int, xFp16: Int, yFp16: Int) = desktopController.sendTouchEvent(touchId, phase, xFp16, yFp16)
    fun sendTouchCancelAll() = desktopController.sendTouchCancelAll()
    fun sendStylusEvent(flags: Int, pressure: Int, tiltX: Int, tiltY: Int, rotation: Int, xFp16: Int, yFp16: Int) = desktopController.sendStylusEvent(flags, pressure, tiltX, tiltY, rotation, xFp16, yFp16)
    fun sendX11KeySym(keysym: Int, pressed: Boolean) = desktopController.sendX11KeySym(keysym, pressed)
    fun tapX11KeySym(keysym: Int) = desktopController.tapX11KeySym(keysym)
    fun tapX11Chord(modifierKeySym: Int, keySym: Int) = desktopController.tapX11Chord(modifierKeySym, keySym)
    fun sendDesktopText(text: String) = desktopController.sendDesktopText(text)
    fun syncDesktopClipboard(text: String): Boolean = desktopController.syncDesktopClipboard(text)
    fun pasteClipboardToDesktop(text: String) = desktopController.pasteClipboardToDesktop(text)
    fun launchRealX11Desktop(instId: Int) = desktopController.launchRealX11Desktop(instId)
    fun probeDesktopEnvironments(instId: Int) = desktopController.probeDesktopEnvironments(instId)
    fun setDefaultDesktopProfileOnly(cfg: InstanceConfig, profileId: String) = desktopController.setDefaultDesktopProfileOnly(cfg, profileId)
    fun installOrSwitchDesktopProfile(cfg: InstanceConfig, profileId: String, openDesktopAfter: Boolean, onDesktopOpened: () -> Unit = {}) =
        desktopController.installOrSwitchDesktopProfile(cfg, profileId, openDesktopAfter, { instancesController.startInstanceSync(it) }, onDesktopOpened)
    fun cancelDesktopInstall(instId: Int) = desktopController.cancelDesktopInstall(instId)
    fun fallbackDesktopToOpenbox(instId: Int) = desktopController.fallbackDesktopToOpenbox(instId)
    fun openRawX11Display(instId: Int) = desktopController.openRawX11Display(instId)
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
    fun resetTerminalTty(id: Int? = null) {
        if (terminalController.resetTerminalTty(id ?: terminalController.activePtyInstanceId)) {
            _state.update { it.withBanner(UiText.Res(R.string.terminal_tty_reset_done)) }
        }
    }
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
        image: OciImageRecord, name: String, networkMode: String, ports: List<OciPortConfig>,
        volumes: List<OciVolumeMountConfig>, plainEnv: List<String>, secretEnv: Map<String, String>,
        workingDir: String, user: String, entrypointOverride: List<String>?, cmdOverride: List<String>,
        memoryLimitMb: Int = 512, powerProfile: String = "server", restartPolicy: String = "no", sizeGb: Int = 2,
    ) = ociController.createAndRunOciContainer(
        image, name, networkMode, ports, volumes, plainEnv, secretEnv, workingDir, user,
        entrypointOverride, cmdOverride, memoryLimitMb, powerProfile, restartPolicy, sizeGb,
    )
    fun updateOciContainer(updated: OciContainerConfig, secretEnv: Map<String, String>, restartNow: Boolean) =
        ociController.updateOciContainer(updated, secretEnv, restartNow)
    fun recreateOciContainerRootfs(
        cfg: OciContainerConfig, newImage: OciImageRecord, keepCustomCmd: Boolean = false, restartAfter: Boolean = true,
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
        distroMirrorController.cancelSpeedTest()
        turnipController.cancelDownload()
        externalInputController.close()
        usbController.close()
        desktopController.stopWatchingExternalDisplays()
        desktopController.clearActiveSurfaceRef()
        val ptysToClose = terminalController.detachAllHandlesForCleanup()
        cleanupExecutor.execute {
            runCatching { externalInputController.urgentReleaseBlocking() }
            ptysToClose.forEach { runCatching { it.close() } }
            runCatching { desktopController.detachDesktopSurfaceSync() }
            desktopController.clearUiSessionState()
        }
        super.onCleared()
    }
}
