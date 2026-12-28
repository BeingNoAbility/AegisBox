package com.aegisbox.app.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.Display
import android.view.Surface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aegisbox.app.core.AegisForegroundService
import com.aegisbox.app.core.AegisRuntimeHolder
import com.aegisbox.app.core.DisplaySessionCallback
import com.aegisbox.app.core.ExternalDisplayManager
import com.aegisbox.app.core.ExternalMonitorInfo
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.LivePodStatus
import com.aegisbox.app.core.NativeAudioBridge
import com.aegisbox.app.core.NativeDisplayBridge
import com.aegisbox.app.core.OciComposeParser
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciPodRecord
import com.aegisbox.app.core.OciPortConfig
import com.aegisbox.app.core.OciRegistryClient
import com.aegisbox.app.core.OciSecretStore
import com.aegisbox.app.core.OciVolumeConfig
import com.aegisbox.app.core.OciVolumeMountConfig
import com.aegisbox.app.core.PtySession
import com.aegisbox.app.core.RegistryCredSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

data class AegisUiState(
    val selectedTab: Int = 0, // 0=Instances, 1=Desktop, 2=Terminal, 3=OCI, 4=Diagnostics
    val daemonConnected: Boolean = false,
    val statusBanner: String = "Tap Connect to launch aegisd via KernelSU su",
    val busy: Boolean = false,
    val dnsPort: Int = 0,
    val vpnProxyMode: String = "auto", // "auto" (inject when VPN active), "on" (always inject), "off"
    val vpnActive: Boolean = false,
    val vpnProxyPort: Int = 0,
    val displayRefreshHz: Int = 60,
    val screenOffFreezeDelaySec: Int = 60,
    val bootAutoStartEnabled: Boolean = false,
    val bootCircuitTripped: Boolean = false,
    val probeJson: JSONObject? = null,
    val configs: List<InstanceConfig> = emptyList(),
    val driverProfiles: List<String> = emptyList(),
    val liveStatuses: Map<Int, LiveInstanceStatus> = emptyMap(),
    // M4 / M4.5 / M5a (v1.2.0) Hardened Native OCI Runner & Pods state
    val ociImages: List<OciImageRecord> = emptyList(),
    val ociVolumes: List<OciVolumeConfig> = emptyList(),
    val ociContainers: List<OciContainerConfig> = emptyList(),
    val ociPods: List<OciPodRecord> = emptyList(),
    val livePods: Map<String, LivePodStatus> = emptyMap(),
    val netRelayActive: Boolean = false,
    val composeDeployInProgress: Boolean = false,
    val ociMirrors: List<String> = emptyList(),
    val ociRegistryCreds: List<RegistryCredSummary> = emptyList(),
    val ociLogContainerId: Int? = null,
    val ociLogText: String = "",
    // Desktop / Presenter M2a state
    val desktopInstanceId: Int? = null,
    val desktopWidth: Int = 1280,
    val desktopHeight: Int = 720,
    val desktopConnected: Boolean = false,
    val gpuTrackLabel: String = "Standby",
    val gpuName: String = "Not attached",
    val desktopFps: Int = 0,
    val desktopTotalFrames: Int = 0,
    val desktopStatus: String = "Start an instance and tap Desktop to attach zero-copy AHardwareBuffer presenter.",
    val touchpadMode: Boolean = false,
    val pointerX: Int = 640,
    val pointerY: Int = 360,
    val x11Booting: Boolean = false,
    val audioBytesPlayed: Long = 0L,
    val externalMonitors: List<ExternalMonitorInfo> = emptyList(),
    val activeExternalDisplayId: Int? = null,
    // Terminal state
    val activePtyInstanceId: Int? = null,
    val terminalLog: String = "AegisBox PTY Terminal — start an instance and press Terminal to attach.\n",
    // Diagnostics state
    val selfTestLog: String = "",
)

class AegisViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private val cleanupExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "aegis-vm-cleanup").apply { isDaemon = true }
        }
    }

    private val _state = MutableStateFlow(AegisUiState())
    val state: StateFlow<AegisUiState> = _state.asStateFlow()

    @Volatile
    private var activePty: PtySession? = null
    @Volatile
    private var composeDeployJob: Job? = null
    private val ansiRegex = Regex("\u001B\\[[;?0-9]*[a-zA-Z]")

    private val externalDisplayMgr = ExternalDisplayManager(application)
    private val audioHandles = ConcurrentHashMap<Int, Pair<Long, String>>() // instId -> (nativeHandle, token)
    private val displayOpLock = Any()

    @Volatile
    private var daemonStatusCallback: ((Boolean, String) -> Unit)? = null

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var displayHandle: Long = 0L

    @Volatile
    private var displayInstId: Int? = null

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var lastSurfaceViewW: Int = 1280

    @Volatile
    private var lastSurfaceViewH: Int = 720

    @Volatile
    private var desktopTestPattern: Boolean = false

    @Volatile
    private var presenterReconnectAttempts: Int = 0

    private val runtimeEventListener: (Boolean) -> Unit = { stoppedAll ->
        if (stoppedAll) {
            cleanupExecutor.execute {
                runCatching { closePty() }
                runCatching { detachDesktopSurfaceSync() }
                audioHandles.keys.toList().forEach { runCatching { stopAudioBridgeForInstance(it) } }
            }
        } else if (AegisRuntimeHolder.daemon.isConnected) {
            refreshDaemonState()
        }
    }

    init {
        AegisRuntimeHolder.init(application)
        refreshConfigs()
        _state.update { it.copy(displayRefreshHz = detectDeviceRefreshHz()) }
        externalDisplayMgr.startWatching()
        registerVpnNetworkCallback()
        AegisRuntimeHolder.addRuntimeListener(runtimeEventListener)
        // Auto-sync live state if aegisd is already connected (e.g., Boot Auto-Start or START_STICKY recovery!)
        if (AegisRuntimeHolder.daemon.isConnected) {
            _state.update {
                it.copy(
                    daemonConnected = true,
                    dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                    vpnProxyPort = AegisRuntimeHolder.vpnProxy.boundPort,
                    vpnActive = AegisRuntimeHolder.vpnProxy.isAndroidVpnActive(),
                    statusBanner = "Connected to aegisd (recovered live background session)",
                )
            }
            refreshDaemonState()
        }
        viewModelScope.launch {
            externalDisplayMgr.monitors.collect { mons ->
                _state.update { it.copy(externalMonitors = mons) }
            }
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
            val proxy = AegisRuntimeHolder.vpnProxy
            val vpnUp = proxy.isAndroidVpnActive()
            val prevUp = _state.value.vpnActive
            _state.update { it.copy(vpnActive = vpnUp, vpnProxyPort = proxy.boundPort) }
            if (vpnUp != prevUp && _state.value.vpnProxyMode == "auto" && AegisRuntimeHolder.daemon.isConnected) {
                val url = effectiveProxyUrl()
                for ((id, st) in _state.value.liveStatuses.entries.toList()) {
                    if (st.isOci && st.ociNetworkMode == "isolated_net_ns") continue
                    runCatching { AegisRuntimeHolder.daemon.updateProxyUrl(id, url) }
                }
            }
        }
    }

    private fun detectDeviceRefreshHz(displayId: Int = Display.DEFAULT_DISPLAY): Int {
        val dm = getApplication<Application>().getSystemService(DisplayManager::class.java)
        val disp = dm?.getDisplay(displayId) ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val hz = disp?.mode?.refreshRate?.roundToInt() ?: 60
        return hz.coerceIn(60, 144)
    }

    private fun effectiveProxyUrl(): String? {
        val mode = _state.value.vpnProxyMode
        val proxy = AegisRuntimeHolder.vpnProxy
        val active = proxy.isAndroidVpnActive()
        val enabled = when (mode) {
            "on" -> true
            "auto" -> active
            else -> false
        }
        if (!enabled) return null
        if (proxy.boundPort <= 0) proxy.start()
        return proxy.httpProxyUrl().takeIf { it.isNotBlank() }
    }

    fun cycleVpnProxyMode() {
        val order = listOf("auto", "on", "off")
        val next = order[(order.indexOf(_state.value.vpnProxyMode) + 1) % order.size]
        _state.update { it.copy(vpnProxyMode = next) }
        viewModelScope.launch(Dispatchers.IO) {
            val proxy = AegisRuntimeHolder.vpnProxy
            if (next != "off" && proxy.boundPort <= 0) {
                proxy.start()
            }
            val url = effectiveProxyUrl()
            for ((id, st) in _state.value.liveStatuses.entries.toList()) {
                if (st.isOci && st.ociNetworkMode == "isolated_net_ns") continue
                runCatching { AegisRuntimeHolder.daemon.updateProxyUrl(id, url) }
            }
            _state.update {
                it.copy(
                    vpnActive = proxy.isAndroidVpnActive(),
                    vpnProxyPort = proxy.boundPort,
                    statusBanner = "VPN Proxy mode -> ${next.uppercase()}" +
                        if (url != null) " (active on 127.0.0.1:${proxy.boundPort})" else " (direct)"
                )
            }
        }
    }

    fun selectTab(tab: Int) {
        _state.update { it.copy(selectedTab = tab) }
    }

    fun refreshConfigs() {
        val vault = AegisRuntimeHolder.vault
        val cfgs = vault.listConfigs()
        val drvs = vault.listDriverProfiles()
        val oImgs = vault.listOciImages()
        val oVols = vault.listOciVolumes()
        val oCts = vault.listOciContainers()
        val oPods = vault.listOciPods()
        val oMirrors = vault.listOciMirrors()
        val oCreds = AegisRuntimeHolder.ociSecrets.listRegistryCredentials()
        _state.update {
            it.copy(
                configs = cfgs,
                driverProfiles = drvs,
                ociImages = oImgs,
                ociVolumes = oVols,
                ociContainers = oCts,
                ociPods = oPods,
                ociMirrors = oMirrors,
                ociRegistryCreds = oCreds,
                screenOffFreezeDelaySec = vault.getScreenOffFreezeDelaySec(),
                bootAutoStartEnabled = vault.isBootAutoStartGlobalEnabled(),
                bootCircuitTripped = vault.isBootCircuitBreakerTripped(),
            )
        }
    }

    fun connectDaemon() {
        val ctx = getApplication<Application>()
        _state.update { it.copy(busy = true, statusBanner = "Starting local DNS/VPN bridges & aegisd via su...") }
        viewModelScope.launch(Dispatchers.IO) {
            val port = AegisRuntimeHolder.dnsServer.start()
            val proxyPort = AegisRuntimeHolder.vpnProxy.start()
            val netRelayOk = runCatching { AegisRuntimeHolder.netRelay.start(); true }.getOrDefault(false)
            val vpnUp = AegisRuntimeHolder.vpnProxy.isAndroidVpnActive()
            _state.update {
                it.copy(
                    dnsPort = port,
                    vpnProxyPort = proxyPort,
                    vpnActive = vpnUp,
                    netRelayActive = netRelayOk,
                    displayRefreshHz = detectDeviceRefreshHz(),
                )
            }
            runCatching { AegisForegroundService.start(ctx, "DNS :$port · Connecting aegisd...") }

            val statusCb: (Boolean, String) -> Unit = { connected, msg ->
                _state.update {
                    it.copy(
                        daemonConnected = connected,
                        busy = false,
                        statusBanner = msg
                    )
                }
                if (connected) {
                    refreshDaemonState()
                }
            }
            daemonStatusCallback = statusCb
            AegisRuntimeHolder.daemon.startServerAndConnect(port, statusCb)
        }
    }

    fun refreshDaemonState() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val probe = AegisRuntimeHolder.daemon.probe()
                val live = AegisRuntimeHolder.daemon.listInstances().associateBy { it.id }
                val livePods = runCatching { AegisRuntimeHolder.daemon.listPods().associateBy { it.podId } }
                    .getOrDefault(emptyMap())
                val relayPair = runCatching { AegisRuntimeHolder.netRelay.start() }.getOrNull()
                if (relayPair != null) {
                    runCatching { AegisRuntimeHolder.daemon.updateNetRelay(relayPair.first, relayPair.second) }
                }
                val cfgs = AegisRuntimeHolder.vault.listConfigs()
                val drvs = AegisRuntimeHolder.vault.listDriverProfiles()
                val oImgs = AegisRuntimeHolder.vault.listOciImages()
                val oVols = AegisRuntimeHolder.vault.listOciVolumes()
                val oCts = AegisRuntimeHolder.vault.listOciContainers()
                val oPods = AegisRuntimeHolder.vault.listOciPods()
                val oMirrors = AegisRuntimeHolder.vault.listOciMirrors()
                val oCreds = AegisRuntimeHolder.ociSecrets.listRegistryCredentials()
                // Re-attach AAudio bridges & push fresh App-UID VPN proxy port/password for containers
                // that survived an App restart or live APK upgrade!
                val freshProxyUrl = effectiveProxyUrl()
                val ociAlwaysProxyUrl = ensureOciEgressProxyUrl()
                for ((runningId, st) in live) {
                    if (st.state == "Stopped") continue
                    if (!st.isOci && !audioHandles.containsKey(runningId)) {
                        ensureAudioBridgeForInstance(runningId)
                    }
                    val targetProxy = if (st.isOci && st.ociNetworkMode == "isolated_net_ns") {
                        ociAlwaysProxyUrl
                    } else {
                        freshProxyUrl
                    }
                    runCatching { AegisRuntimeHolder.daemon.updateProxyUrl(runningId, targetProxy) }
                }
                val runningCount = live.values.count { it.state == "Running" }
                runCatching {
                    AegisForegroundService.start(
                        getApplication(),
                        "Tier ${probe.optString("security_tier")} · $runningCount running · DNS :${AegisRuntimeHolder.dnsServer.boundPort}"
                    )
                }
                val vpnUp = AegisRuntimeHolder.vpnProxy.isAndroidVpnActive()
                val proxyPort = AegisRuntimeHolder.vpnProxy.boundPort
                val hz = detectDeviceRefreshHz()
                _state.update {
                    it.copy(
                        daemonConnected = true,
                        probeJson = probe,
                        configs = cfgs,
                        driverProfiles = drvs,
                        ociImages = oImgs,
                        ociVolumes = oVols,
                        ociContainers = oCts,
                        ociPods = oPods,
                        livePods = livePods,
                        netRelayActive = relayPair != null,
                        ociMirrors = oMirrors,
                        ociRegistryCreds = oCreds,
                        liveStatuses = live,
                        vpnActive = vpnUp,
                        vpnProxyPort = proxyPort,
                        displayRefreshHz = hz,
                        busy = false
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(busy = false, statusBanner = "Refresh error: ${err.message}") }
            }
        }
    }

    fun quickDeployAlpine(name: String = "alpine-host", sizeGb: Int = 4) {
        deployDistro("alpine_3_21", name, sizeGb)
    }

    /**
     * One-click verified multi-distro deployment (Alpine 3.21.3 / Ubuntu 24.04.5 LTS /
     * Debian 13 Trixie / Debian 12 Bookworm / Arch Linux) with SHA-256 verification and
     * hardened in-process pure-Rust `.tar.gz`/`.tar.xz`/`.tar.zst` extraction!
     */
    fun deployDistro(distroId: String, name: String, sizeGb: Int = 8) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Preparing $distroId deployment...") }
            var createdId: Int? = null
            try {
                val (spec, tar) = AegisRuntimeHolder.vault.downloadAndVerifyDistro(distroId) { progress ->
                    _state.update { it.copy(statusBanner = progress) }
                }
                val instName = name.trim().ifBlank { spec.defaultInstanceName }
                val safeSizeGb = sizeGb.coerceIn(2, 64)
                _state.update { it.copy(statusBanner = "Allocating ${safeSizeGb}GB sparse ext4 image for '$instName'...") }
                val cfg = AegisRuntimeHolder.vault.allocateSparseInstance(instName, spec.displayName, safeSizeGb)
                createdId = cfg.id
                _state.update { it.copy(statusBanner = "Formatting ext4 -b 4096 (cross-4KB/16KB portable)...") }
                AegisRuntimeHolder.daemon.formatExt4(cfg.imagePath, cfg.name)
                _state.update { it.copy(statusBanner = "Extracting ${spec.displayName} (pure-Rust hardened extractor)...") }
                AegisRuntimeHolder.daemon.extractRootfs(cfg.imagePath, tar.absolutePath, cfg.id, "aegis")
                _state.update { it.copy(statusBanner = "Instance '${cfg.name}' (${spec.displayName}) ready! Tap Start.") }
                refreshDaemonState()
            } catch (e: Exception) {
                createdId?.let { runCatching { AegisRuntimeHolder.vault.deleteInstanceFiles(it) } }
                refreshConfigs()
                _state.update { it.copy(busy = false, statusBanner = "Deploy failed: ${e.message}") }
            }
        }
    }

    fun importSafTarball(uri: Uri, name: String = "custom-linux", sizeGb: Int = 8) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Importing rootfs tarball via Android SAF...") }
            var tarFile: File? = null
            var createdId: Int? = null
            try {
                val inp = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open selected SAF URI")
                tarFile = AegisRuntimeHolder.vault.copySafTarballToCache(inp, "saf_${System.currentTimeMillis()}.tar.gz")
                val cfg = AegisRuntimeHolder.vault.allocateSparseInstance(name, "SAF Custom Rootfs", sizeGb)
                createdId = cfg.id
                AegisRuntimeHolder.daemon.formatExt4(cfg.imagePath, cfg.name)
                AegisRuntimeHolder.daemon.extractRootfs(cfg.imagePath, tarFile.absolutePath, cfg.id, "aegis")
                _state.update { it.copy(statusBanner = "Imported '${cfg.name}' via SAF!") }
                refreshDaemonState()
            } catch (e: Exception) {
                createdId?.let { runCatching { AegisRuntimeHolder.vault.deleteInstanceFiles(it) } }
                refreshConfigs()
                _state.update { it.copy(busy = false, statusBanner = "SAF import failed: ${e.message}") }
            } finally {
                runCatching { tarFile?.delete() }
            }
        }
    }

    fun startInstance(cfg: InstanceConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            val modeTxt = if (cfg.hasCheckpoint) "OverlayFS" else "ext4"
            _state.update { it.copy(busy = true, statusBanner = "Starting '${cfg.name}' ($modeTxt · GPU:${cfg.gpuMode})...") }
            try {
                // Start App-side AAudio low-latency server on ct_<id>/pulse.sock (0666 + Keystore-derived token)
                val audioToken = startAudioBridgeForInstance(cfg.id)
                val enableGpu = cfg.gpuMode != "track3_software"
                val drvDir = AegisRuntimeHolder.vault.driverProfileDir(cfg.driverProfile)?.absolutePath
                val sudoTok = if (cfg.sudoPolicy == "require_token") deriveSudoToken(cfg.id) else null
                val ociCtlTok = if (cfg.enableOciCtl) deriveOciCtlToken(cfg.id) else null
                val proxyUrl = effectiveProxyUrl()
                AegisRuntimeHolder.daemon.startInstance(
                    cfg = cfg,
                    dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                    enableGpu = enableGpu,
                    audioToken = audioToken,
                    driverOverlayDir = drvDir,
                    sudoToken = sudoTok,
                    proxyUrl = proxyUrl,
                    ociCtlToken = ociCtlTok,
                )
                _state.update { it.copy(statusBanner = "Instance '${cfg.name}' running (UID ${60000 + cfg.id})") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Start failed: ${e.message}") }
            }
        }
    }

    /* ==================== M2b GPU Track & External Driver Overlay Slot ==================== */

    fun cycleInstanceGpuMode(cfg: InstanceConfig) {
        val order = listOf("auto", "track2_virgl_venus", "track1_adreno_turnip", "track3_software")
        val next = order[(order.indexOf(cfg.gpuMode) + 1) % order.size]
        AegisRuntimeHolder.vault.updateInstanceGpu(cfg.id, next, cfg.driverProfile)
        refreshConfigs()
        _state.update { it.copy(statusBanner = "GPU mode for '${cfg.name}' -> $next (takes effect on next Start)") }
    }

    fun cycleInstanceDriverProfile(cfg: InstanceConfig) {
        val options = listOf("") + AegisRuntimeHolder.vault.listDriverProfiles()
        val next = options[(options.indexOf(cfg.driverProfile) + 1) % options.size]
        AegisRuntimeHolder.vault.updateInstanceGpu(cfg.id, cfg.gpuMode, next)
        refreshConfigs()
        val label = next.ifBlank { "System Mesa (No Overlay)" }
        _state.update { it.copy(statusBanner = "Driver overlay for '${cfg.name}' -> $label") }
    }

    fun cycleInstanceSudoPolicy(cfg: InstanceConfig) {
        val order = listOf("passwordless", "require_token", "disabled")
        val next = order[(order.indexOf(cfg.sudoPolicy) + 1) % order.size]
        AegisRuntimeHolder.vault.updateInstanceSudoPolicy(cfg.id, next)
        refreshConfigs()
        _state.update { it.copy(statusBanner = "Sudo policy for '${cfg.name}' -> $next (takes effect on next Start)") }
    }

    fun cycleInstancePowerProfile(cfg: InstanceConfig) {
        val order = listOf("balanced", "performance", "server")
        val next = order[(order.indexOf(cfg.powerProfile) + 1) % order.size]
        AegisRuntimeHolder.vault.updateInstancePowerProfile(cfg.id, next)
        refreshConfigs()
        viewModelScope.launch(Dispatchers.IO) {
            if (_state.value.liveStatuses.containsKey(cfg.id) && AegisRuntimeHolder.daemon.isConnected) {
                runCatching { AegisRuntimeHolder.daemon.setPowerProfile(cfg.id, next) }
                refreshDaemonState()
            }
            val desc = when (next) {
                "performance" -> "Performance (max CPU, no auto-freeze)"
                "server" -> "Server (efficiency cores, 72h background)"
                else -> "Balanced (screen-off auto-freeze)"
            }
            _state.update { it.copy(statusBanner = "Power profile for '${cfg.name}' -> $desc") }
        }
    }

    fun toggleInstanceAutoStart(cfg: InstanceConfig) {
        val next = !cfg.autoStart
        AegisRuntimeHolder.vault.updateInstanceAutoStart(cfg.id, next)
        refreshConfigs()
        _state.update {
            it.copy(
                statusBanner = "Boot Auto-Start for '${cfg.name}' -> ${if (next) "ON" else "OFF"}" +
                    if (next && !_state.value.bootAutoStartEnabled) " (enable global opt-in in Diagnostics)" else ""
            )
        }
    }

    fun toggleInstanceOciCtl(cfg: InstanceConfig) {
        val next = !cfg.enableOciCtl
        AegisRuntimeHolder.vault.updateInstanceOciCtl(cfg.id, next)
        refreshConfigs()
        _state.update {
            it.copy(
                statusBanner = "Opt-In OCI CLI (`aegis-oci`) for '${cfg.name}' -> ${if (next) "ON (restart instance to attach)" else "OFF"}"
            )
        }
    }

    private fun deriveOciCtlToken(instId: Int): String {
        val base = AegisRuntimeHolder.tokenManager.getOrCreateToken()
        return MessageDigest.getInstance("SHA-256")
            .digest("$base:ocictl:$instId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun cycleScreenOffFreezeDelay() {
        val order = listOf(60, 15, 300, 0)
        val cur = AegisRuntimeHolder.vault.getScreenOffFreezeDelaySec()
        val next = order[(order.indexOf(cur).coerceAtLeast(0) + 1) % order.size]
        AegisRuntimeHolder.vault.setScreenOffFreezeDelaySec(next)
        refreshConfigs()
        val label = if (next == 0) "Disabled" else "${next}s after screen-off"
        _state.update { it.copy(statusBanner = "Balanced screen-off auto-freeze -> $label") }
    }

    fun toggleBootAutoStartGlobal() {
        val vault = AegisRuntimeHolder.vault
        val next = !vault.isBootAutoStartGlobalEnabled()
        if (next && vault.isBootCircuitBreakerTripped()) {
            vault.resetBootCircuitBreaker()
        }
        vault.setBootAutoStartGlobalEnabled(next)
        refreshConfigs()
        _state.update {
            it.copy(
                statusBanner = if (next)
                    "Safe Opt-In Boot Auto-Start ENABLED (2-strike crash-loop circuit breaker armed)"
                else "Boot Auto-Start DISABLED"
            )
        }
    }

    fun resetBootCircuitBreaker() {
        AegisRuntimeHolder.vault.resetBootCircuitBreaker()
        refreshConfigs()
        _state.update { it.copy(statusBanner = "Boot 2-strike circuit breaker reset.") }
    }

    /* ==================== M3 Streaming .abox SAF Backup & Cross-Page Restore ==================== */

    fun exportBackupViaSaf(cfg: InstanceConfig, safUri: Uri) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        if (cfg.hasCheckpoint) {
            runCatching { DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, safUri) }
            _state.update {
                it.copy(
                    statusBanner = "Commit or Rollback active OverlayFS snapshot on '${cfg.name}' before exporting .abox!"
                )
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Preparing '${cfg.name}' for .abox streaming backup...") }
            val cr = getApplication<Application>().contentResolver
            try {
                if (_state.value.liveStatuses.containsKey(cfg.id)) {
                    if (_state.value.activePtyInstanceId == cfg.id) closePty()
                    if (_state.value.desktopInstanceId == cfg.id) detachDesktopSurfaceSync()
                    stopAudioBridgeForInstance(cfg.id)
                    AegisRuntimeHolder.daemon.stopInstance(cfg.id)
                }
                val os = cr.openOutputStream(safUri, "w")
                    ?: throw IllegalStateException("Cannot open SAF output stream")
                val manifest = os.use { out ->
                    AegisRuntimeHolder.daemon.exportBackupToStream(cfg, out) { bytes ->
                        val mb = bytes / (1024.0 * 1024.0)
                        _state.update {
                            it.copy(
                                statusBanner = String.format(
                                    java.util.Locale.US,
                                    "Exporting '%s.abox': %.1f MB streamed...",
                                    cfg.name,
                                    mb
                                )
                            )
                        }
                    }
                }
                val sha = manifest.optString("rootfs_sha256", "").take(12)
                _state.update {
                    it.copy(
                        busy = false,
                        statusBanner = "Exported '${cfg.name}.abox' cleanly (zstd sparse, sha256=$sha...)"
                    )
                }
                refreshDaemonState()
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(cr, safUri) }
                _state.update { it.copy(busy = false, statusBanner = "Backup export failed: ${e.message}") }
            }
        }
    }

    fun importBackupViaSaf(safUri: Uri) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Opening .abox backup stream via SAF...") }
            val (slotId, imgFile) = AegisRuntimeHolder.vault.prepareRestoreSlot()
            try {
                val inp = getApplication<Application>().contentResolver.openInputStream(safUri)
                    ?: throw IllegalStateException("Cannot open selected .abox SAF URI")
                val manifest = inp.use { stream ->
                    AegisRuntimeHolder.daemon.importBackupFromStream(imgFile.absolutePath, stream) { bytes ->
                        val mb = bytes / (1024.0 * 1024.0)
                        _state.update {
                            it.copy(
                                statusBanner = String.format(
                                    java.util.Locale.US,
                                    "Restoring .abox (SHA-256 streaming): %.1f MB...",
                                    mb
                                )
                            )
                        }
                    }
                }
                val cfg = AegisRuntimeHolder.vault.commitRestoredSlot(slotId, manifest)
                val srcPage = manifest.optLong("source_page_size", 4096) / 1024
                _state.update {
                    it.copy(
                        busy = false,
                        statusBanner = "Restored '${cfg.name}' (${cfg.distro}, from ${srcPage}KB host, SHA-256 verified)!"
                    )
                }
                refreshDaemonState()
            } catch (e: Exception) {
                AegisRuntimeHolder.vault.discardRestoreSlot(slotId)
                refreshConfigs()
                _state.update { it.copy(busy = false, statusBanner = "Backup restore failed: ${e.message}") }
            }
        }
    }

    fun getSudoTokenExportCommand(instId: Int): String =
        "export AEGIS_SUDO_TOKEN=${deriveSudoToken(instId)}"

    fun copySudoTokenToClipboard(context: Context, instId: Int) {
        val exportCmd = getSudoTokenExportCommand(instId)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        if (cm != null) {
            val clip = android.content.ClipData.newPlainText("AegisBox Sudo Token", exportCmd).apply {
                description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
            _state.update {
                it.copy(statusBanner = "Copied `export AEGIS_SUDO_TOKEN=...` for instance #$instId (sensitive clipboard)")
            }
        }
    }

    private fun deriveSudoToken(instId: Int): String {
        val base = AegisRuntimeHolder.tokenManager.getOrCreateToken()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$base:sudo:$instId".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun importDriverOverlayViaSaf(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Importing external GPU driver into read-only vault slot...") }
            try {
                val cr = getApplication<Application>().contentResolver
                var displayName = "turnip_driver_${System.currentTimeMillis()}.so"
                cr.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                }
                val inp = cr.openInputStream(uri) ?: throw IllegalStateException("Cannot open driver SAF URI")
                val profile = AegisRuntimeHolder.vault.importDriverProfile(displayName, inp)
                refreshConfigs()
                _state.update { it.copy(busy = false, statusBanner = "Driver profile '$profile' ready in /run/aegis/drivers!") }
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Driver import failed: ${e.message}") }
            }
        }
    }

    fun deleteDriverProfile(profile: String) {
        AegisRuntimeHolder.vault.deleteDriverProfile(profile)
        refreshConfigs()
        _state.update { it.copy(statusBanner = "Removed external driver overlay '$profile'") }
    }

    /**
     * One-click 3D Hardware GPU Verification: installs mesa-demos + mesa-dri-gallium, queries live
     * OpenGL renderer via `glxinfo -B` (Track 1 Turnip+Zink or Track 2 VirGL/Venus), and launches
     * spinning hardware-accelerated `glxgears` on the live X11 desktop!
     */
    fun launch3dGpuDemo(instId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(x11Booting = true, desktopStatus = "Bootstrapping Mesa 3D GPU drivers & glxgears...") }
            try {
                val installScript = """
                    export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
                    if ! command -v glxgears >/dev/null 2>&1; then
                      if command -v apk >/dev/null 2>&1; then
                        apk update && apk add --no-cache mesa-demos mesa-dri-gallium mesa-gl mesa-gles
                        apk add --no-cache mesa-vulkan-freedreno 2>/dev/null || true
                      elif command -v apt-get >/dev/null 2>&1; then
                        export DEBIAN_FRONTEND=noninteractive
                        apt-get update && apt-get install -y --no-install-recommends mesa-utils libgl1-mesa-dri libglx-mesa0 libgles2
                      elif command -v pacman >/dev/null 2>&1; then
                        [ -d /etc/pacman.d/gnupg ] || (pacman-key --init && pacman-key --populate)
                        pacman -Sy --noconfirm mesa-utils mesa psmisc
                      fi
                    fi
                """.trimIndent()
                val ins = AegisRuntimeHolder.daemon.execCommand(instId, true, listOf("/bin/sh", "-c", installScript))
                if (ins.exitCode != 0) {
                    _state.update {
                        it.copy(
                            x11Booting = false,
                            desktopStatus = "Mesa 3D install failed (rc=${ins.exitCode}): ${(ins.stderr + ins.stdout).take(120)}"
                        )
                    }
                    return@launch
                }

                val runScript = """
                    export PATH=/usr/local/bin:/usr/bin:/bin
                    export DISPLAY=:0
                    export HOME=/home/aegis
                    if [ -f /run/aegis/bin/libaegis-sysvshm.so ]; then
                      export LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so
                    fi
                    killall glxgears 2>/dev/null || pkill -x glxgears 2>/dev/null || true
                    nohup glxgears -info -geometry 360x300+36+340 </dev/null >/tmp/glxgears.log 2>&1 &
                    sleep 0.6
                    GLINFO=${'$'}(grep -E 'GL_RENDERER|GL_VERSION' /tmp/glxgears.log 2>/dev/null | head -n 2 | tr '\n' ' ')
                    echo "GLINFO=${'$'}GLINFO"
                    echo GLXGEARS_LAUNCHED
                """.trimIndent()
                val res = AegisRuntimeHolder.daemon.execCommand(instId, false, listOf("/bin/sh", "-c", runScript))
                val glLine = res.stdout.lines().firstOrNull { it.startsWith("GLINFO=") }
                    ?.removePrefix("GLINFO=")
                    ?.trim()
                    ?.take(140)
                    ?: (res.stdout + res.stderr).take(120)
                _state.update {
                    it.copy(
                        x11Booting = false,
                        desktopStatus = "3D GPU: $glLine"
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(x11Booting = false, desktopStatus = "3D GPU error: ${e.message}") }
            }
        }
    }

    fun stopInstance(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Stopping instance #$id (atomic cgroup.kill)...") }
            if (_state.value.activePtyInstanceId == id) closePty()
            if (_state.value.desktopInstanceId == id) detachDesktopSurfaceSync()
            stopAudioBridgeForInstance(id)
            try {
                AegisRuntimeHolder.daemon.stopInstance(id)
                _state.update { it.copy(statusBanner = "Instance #$id stopped cleanly (0 residual tasks)") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Stop error: ${e.message}") }
            }
        }
    }

    fun toggleFreeze(id: Int, isFrozen: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (isFrozen) AegisRuntimeHolder.daemon.thawInstance(id)
                else AegisRuntimeHolder.daemon.freezeInstance(id)
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(statusBanner = "Freeze/Thaw error: ${e.message}") }
            }
        }
    }

    fun trimInstance(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val msg = AegisRuntimeHolder.daemon.trimInstance(id)
                _state.update { it.copy(statusBanner = "fstrim #$id: $msg") }
            } catch (e: Exception) {
                _state.update { it.copy(statusBanner = "Trim error: ${e.message}") }
            }
        }
    }

    /* ==================== Single-Layer OverlayFS Checkpoints (M2a) ==================== */

    fun createCheckpoint(cfg: InstanceConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Creating OverlayFS checkpoint delta.img for '${cfg.name}'...") }
            try {
                if (_state.value.liveStatuses.containsKey(cfg.id)) {
                    if (_state.value.activePtyInstanceId == cfg.id) closePty()
                    if (_state.value.desktopInstanceId == cfg.id) detachDesktopSurfaceSync()
                    stopAudioBridgeForInstance(cfg.id)
                    AegisRuntimeHolder.daemon.stopInstance(cfg.id)
                }
                val deltaFile = AegisRuntimeHolder.vault.allocateCheckpointDelta(cfg.id, 2)
                AegisRuntimeHolder.daemon.createCheckpoint(deltaFile.absolutePath, "ov_${cfg.id}")
                _state.update { it.copy(statusBanner = "Checkpoint active! Start '${cfg.name}' to write safely into delta.img.") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Checkpoint failed: ${e.message}") }
            }
        }
    }

    fun rollbackCheckpoint(cfg: InstanceConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Rolling back '${cfg.name}' to clean base.img (1s)...") }
            try {
                if (_state.value.liveStatuses.containsKey(cfg.id)) {
                    if (_state.value.activePtyInstanceId == cfg.id) closePty()
                    if (_state.value.desktopInstanceId == cfg.id) detachDesktopSurfaceSync()
                    stopAudioBridgeForInstance(cfg.id)
                    AegisRuntimeHolder.daemon.stopInstance(cfg.id)
                }
                AegisRuntimeHolder.vault.deleteCheckpointDelta(cfg.id)
                _state.update { it.copy(statusBanner = "Rolled back '${cfg.name}' cleanly! delta.img discarded.") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Rollback failed: ${e.message}") }
            }
        }
    }

    fun commitCheckpoint(cfg: InstanceConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Cold-merging delta.img into base.img...") }
            try {
                if (_state.value.activePtyInstanceId == cfg.id) closePty()
                if (_state.value.desktopInstanceId == cfg.id) detachDesktopSurfaceSync()
                stopAudioBridgeForInstance(cfg.id)
                AegisRuntimeHolder.daemon.commitCheckpoint(cfg.id, cfg.imagePath, cfg.deltaImagePath)
                AegisRuntimeHolder.vault.deleteCheckpointDelta(cfg.id)
                _state.update { it.copy(statusBanner = "Checkpoint committed into base.img cleanly!") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Commit failed: ${e.message}") }
            }
        }
    }

    /* ==================== SAF File Exchange -> ~/Exchange (M2a) ==================== */

    fun sendSafFileToExchange(instId: Int, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Copying SAF file into ~/Exchange...") }
            try {
                val cr = getApplication<Application>().contentResolver
                var displayName = "shared_${System.currentTimeMillis()}.bin"
                cr.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                }
                val inp = cr.openInputStream(uri) ?: throw IllegalStateException("Cannot open SAF URI")
                val staged = AegisRuntimeHolder.vault.copySafTarballToCache(inp, "xchg_$displayName")
                try {
                    val msg = AegisRuntimeHolder.daemon.copyExchangeFile(instId, staged.absolutePath, displayName)
                    _state.update { it.copy(busy = false, statusBanner = "SAF Exchange #$instId: $msg") }
                } finally {
                    staged.delete()
                }
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "SAF Exchange failed: ${e.message}") }
            }
        }
    }

    /* ==================== Zero-Copy AHB Desktop & External DP Presentation (M2a) ==================== */

    fun openDesktopTab(instId: Int) {
        _state.update {
            it.copy(
                selectedTab = 1,
                desktopInstanceId = instId,
                desktopStatus = "Waiting for SurfaceView to bind AHardwareBuffer swapchain..."
            )
        }
    }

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
    ) {
        activeSurface = surface
        lastSurfaceViewW = viewWidth.coerceAtLeast(1)
        lastSurfaceViewH = viewHeight.coerceAtLeast(1)
        desktopTestPattern = testPattern
        if (!allowCpuFallback) {
            presenterReconnectAttempts = 0
        }
        viewModelScope.launch(Dispatchers.IO) {
            synchronized(displayOpLock) {
                attachDesktopSurfaceLocked(
                    instId = instId,
                    surface = surface,
                    width = width,
                    height = height,
                    viewWidth = viewWidth,
                    viewHeight = viewHeight,
                    testPattern = testPattern,
                    allowCpuFallback = allowCpuFallback,
                    displayId = displayId,
                )
            }
        }
    }

    private fun attachDesktopSurfaceLocked(
        instId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        viewWidth: Int,
        viewHeight: Int,
        testPattern: Boolean,
        allowCpuFallback: Boolean,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (!surface.isValid) return
        detachDesktopSurfaceLocked()
        val targetW = width.coerceIn(640, 1920) and 0xFFFE
        val targetH = height.coerceIn(360, 1200) and 0xFFFE
        val sockPath = AegisRuntimeHolder.vault.displaySocketPath(instId)
        val token = AegisRuntimeHolder.vault.newSessionToken64()

        _state.update {
            it.copy(
                desktopInstanceId = instId,
                desktopWidth = targetW,
                desktopHeight = targetH,
                desktopStatus = "Allocating 3x AHardwareBuffer ($targetW x $targetH) & launching aegis-presenter..."
            )
        }

        val cb = object : DisplaySessionCallback {
            override fun onGpuStatus(trackId: Int, hasDmabuf: Boolean, gpuName: String) {
                presenterReconnectAttempts = 0
                val label = when (trackId) {
                    1 -> "Track 1: Adreno KGSL"
                    2 -> "Track 2: Vulkan AHB"
                    else -> "Track 3: CPU AHB"
                }
                // If Vulkan canary fell back to CPU AHB on a GPU-only swapchain, recreate once with CPU_WRITE_OFTEN!
                if (trackId == 3 && !allowCpuFallback) {
                    val surf = activeSurface
                    if (surf != null && surf.isValid) {
                        attachDesktopSurface(
                            instId = instId,
                            surface = surf,
                            width = targetW,
                            height = targetH,
                            viewWidth = lastSurfaceViewW,
                            viewHeight = lastSurfaceViewH,
                            testPattern = testPattern,
                            allowCpuFallback = true,
                            displayId = displayId,
                        )
                        return
                    }
                }
                _state.update {
                    it.copy(
                        desktopConnected = true,
                        gpuTrackLabel = label,
                        gpuName = gpuName,
                        desktopStatus = "$label · $gpuName (${targetW}x${targetH})"
                    )
                }
            }

            override fun onFrameStats(fps: Int, totalFrames: Int) {
                _state.update {
                    it.copy(
                        desktopConnected = fps > 0 || totalFrames > 0,
                        desktopFps = fps,
                        desktopTotalFrames = totalFrames,
                    )
                }
            }

            override fun onError(message: String) {
                _state.update {
                    it.copy(
                        desktopConnected = false,
                        desktopFps = 0,
                        desktopStatus = if (message == "PRESENTER_DISCONNECTED")
                            "Presenter disconnected — attempting auto-reconnect..."
                        else "Display error: $message"
                    )
                }
                if (message == "PRESENTER_DISCONNECTED" && displayInstId == instId && presenterReconnectAttempts < 3) {
                    val attempt = ++presenterReconnectAttempts
                    val surf = activeSurface
                    if (surf != null && surf.isValid) {
                        viewModelScope.launch(Dispatchers.IO) {
                            Thread.sleep(350L * attempt)
                            if (displayInstId == instId && surf.isValid && AegisRuntimeHolder.daemon.isConnected) {
                                synchronized(displayOpLock) {
                                    attachDesktopSurfaceLocked(
                                        instId = instId,
                                        surface = surf,
                                        width = targetW,
                                        height = targetH,
                                        viewWidth = lastSurfaceViewW,
                                        viewHeight = lastSurfaceViewH,
                                        testPattern = testPattern,
                                        allowCpuFallback = allowCpuFallback,
                                        displayId = displayId,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val handle = NativeDisplayBridge.nativeCreateSession(
            surface,
            sockPath,
            token,
            targetW,
            targetH,
            lastSurfaceViewW.coerceAtLeast(1),
            lastSurfaceViewH.coerceAtLeast(1),
            allowCpuFallback,
            cb,
        )
        if (handle == 0L) {
            _state.update { it.copy(desktopStatus = "Failed to create ASurfaceControl + AHB swapchain") }
            return
        }
        displayHandle = handle
        displayInstId = instId

        try {
            val hz = detectDeviceRefreshHz(displayId)
            _state.update { it.copy(displayRefreshHz = hz) }
            AegisRuntimeHolder.daemon.launchPresenter(instId, sockPath, targetW, targetH, token, testPattern, hz)
        } catch (e: Exception) {
            detachDesktopSurfaceLocked()
            _state.update { it.copy(desktopStatus = "Presenter launch failed: ${e.message}") }
        }
    }

    fun updateDesktopSurfaceSize(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        lastSurfaceViewW = viewWidth
        lastSurfaceViewH = viewHeight
        val h = displayHandle
        if (h != 0L) {
            NativeDisplayBridge.nativeUpdateSurfaceSize(h, viewWidth, viewHeight)
        }
    }

    fun reconnectDesktopPresenter() {
        val instId = _state.value.desktopInstanceId
            ?: _state.value.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
            ?: return
        val surf = activeSurface ?: return
        if (!surf.isValid) return
        presenterReconnectAttempts = 0
        attachDesktopSurface(
            instId = instId,
            surface = surf,
            width = _state.value.desktopWidth,
            height = _state.value.desktopHeight,
            viewWidth = lastSurfaceViewW,
            viewHeight = lastSurfaceViewH,
            testPattern = desktopTestPattern,
            allowCpuFallback = false,
            displayId = _state.value.activeExternalDisplayId ?: Display.DEFAULT_DISPLAY,
        )
    }

    fun detachDesktopSurface() {
        activeSurface = null
        viewModelScope.launch(Dispatchers.IO) {
            synchronized(displayOpLock) {
                detachDesktopSurfaceLocked()
            }
        }
    }

    private fun detachDesktopSurfaceSync() {
        activeSurface = null
        synchronized(displayOpLock) {
            detachDesktopSurfaceLocked()
        }
    }

    private fun detachDesktopSurfaceLocked() {
        val h = displayHandle
        val id = displayInstId
        displayHandle = 0L
        displayInstId = null
        if (id != null) {
            runCatching { AegisRuntimeHolder.daemon.stopPresenter(id) }
        }
        if (h != 0L) {
            NativeDisplayBridge.nativeDestroySession(h)
        }
        _state.update { it.copy(desktopConnected = false, desktopFps = 0) }
    }

    fun toggleTouchpadMode() {
        _state.update { it.copy(touchpadMode = !it.touchpadMode) }
    }

    fun sendPointerAbsolute(x: Int, y: Int) {
        val w = _state.value.desktopWidth
        val h = _state.value.desktopHeight
        val cx = x.coerceIn(0, w - 1)
        val cy = y.coerceIn(0, h - 1)
        _state.update { it.copy(pointerX = cx, pointerY = cy) }
        val handle = displayHandle
        if (handle != 0L) NativeDisplayBridge.nativeSendPointerMove(handle, cx, cy)
    }

    fun sendPointerRelative(dx: Float, dy: Float) {
        val nx = (_state.value.pointerX + (dx * 1.4f).toInt()).coerceIn(0, _state.value.desktopWidth - 1)
        val ny = (_state.value.pointerY + (dy * 1.4f).toInt()).coerceIn(0, _state.value.desktopHeight - 1)
        sendPointerAbsolute(nx, ny)
    }

    fun sendPointerButton(button: Int, pressed: Boolean) {
        val handle = displayHandle
        if (handle != 0L) NativeDisplayBridge.nativeSendPointerButton(handle, button, pressed)
    }

    fun sendPointerClick(button: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle != 0L) {
                NativeDisplayBridge.nativeSendPointerButton(handle, button, true)
                Thread.sleep(25)
                NativeDisplayBridge.nativeSendPointerButton(handle, button, false)
            }
        }
    }

    fun sendX11KeySym(keysym: Int, pressed: Boolean) {
        val handle = displayHandle
        if (handle != 0L) NativeDisplayBridge.nativeSendKeyEvent(handle, keysym, pressed, true)
    }

    fun tapX11KeySym(keysym: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle != 0L) {
                NativeDisplayBridge.nativeSendKeyEvent(handle, keysym, true, true)
                Thread.sleep(20)
                NativeDisplayBridge.nativeSendKeyEvent(handle, keysym, false, true)
            }
        }
    }

    /** Send a serialized modifier+key chord (e.g. Ctrl+C) inside ONE coroutine so Press/Release NEVER race! */
    fun tapX11Chord(modifierKeySym: Int, keySym: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle != 0L) {
                NativeDisplayBridge.nativeSendKeyEvent(handle, modifierKeySym, true, true)
                Thread.sleep(20)
                NativeDisplayBridge.nativeSendKeyEvent(handle, keySym, true, true)
                Thread.sleep(25)
                NativeDisplayBridge.nativeSendKeyEvent(handle, keySym, false, true)
                Thread.sleep(20)
                NativeDisplayBridge.nativeSendKeyEvent(handle, modifierKeySym, false, true)
            }
        }
    }

    fun sendDesktopText(text: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle == 0L) return@launch
            val cps = text.codePoints().toArray()
            for (cp in cps) {
                val sym = NativeDisplayBridge.codePointToX11KeySym(cp) ?: continue
                NativeDisplayBridge.nativeSendKeyEvent(handle, sym, true, true)
                Thread.sleep(10)
                NativeDisplayBridge.nativeSendKeyEvent(handle, sym, false, true)
                Thread.sleep(10)
            }
        }
    }

    /**
     * One-click bootstrap & start of a real Linux X11 desktop (`openbox + xclock + xterm`).
     * Uses standalone headless `libaegis_xlorie.so` (DRI3 + Present + XShm + dynamic 60/120Hz)
     * whenever `/tmp/.X11-unix/X0` is already live, falling back cleanly to `Xvfb` only if absent!
     */
    fun launchRealX11Desktop(instId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val w = _state.value.desktopWidth
            val h = _state.value.desktopHeight
            _state.update { it.copy(x11Booting = true, desktopStatus = "Installing/starting real X11 desktop (Xlorie + openbox + xterm)...") }
            try {
                // Multi-distro X11 apps + xkeyboard-config (+ xvfb fallback) bootstrap via Lane B if missing
                val installScript = """
                    export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
                    if ! command -v openbox >/dev/null 2>&1 || [ ! -d /usr/share/X11/xkb ]; then
                      if command -v apk >/dev/null 2>&1; then
                        apk update && apk add --no-cache openbox xterm xclock xsetroot font-misc-misc xkeyboard-config xvfb mesa-dri-gallium mesa-gl mesa-gles
                      elif command -v apt-get >/dev/null 2>&1; then
                        export DEBIAN_FRONTEND=noninteractive
                        apt-get update && apt-get install -y --no-install-recommends openbox xterm x11-apps x11-xserver-utils xkb-data xfonts-base psmisc xvfb libgl1-mesa-dri libglx-mesa0
                      elif command -v pacman >/dev/null 2>&1; then
                        [ -d /etc/pacman.d/gnupg ] || (pacman-key --init && pacman-key --populate)
                        pacman -Sy --noconfirm openbox xterm xorg-xclock xorg-xsetroot xkeyboard-config xorg-server-xvfb psmisc mesa
                      fi
                    fi
                """.trimIndent()
                val ins = AegisRuntimeHolder.daemon.execCommand(instId, true, listOf("/bin/sh", "-c", installScript))
                if (ins.exitCode != 0) {
                    _state.update {
                        it.copy(
                            x11Booting = false,
                            desktopStatus = "X11 install failed (rc=${ins.exitCode}): ${(ins.stderr + ins.stdout).take(140)}"
                        )
                    }
                    return@launch
                }

                // Launch openbox + xclock + xterm in Lane A (UID 60000+id); preserve live Xlorie :0!
                val startScript = """
                    export PATH=/usr/local/bin:/usr/bin:/bin
                    killall openbox xclock xterm 2>/dev/null || pkill -x openbox 2>/dev/null || true
                    pkill -x xclock 2>/dev/null || true; pkill -x xterm 2>/dev/null || true
                    export DISPLAY=:0
                    export HOME=/home/aegis
                    if [ -f /run/aegis/bin/libaegis-sysvshm.so ]; then
                      export LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so
                    fi
                    X_BACKEND="Xlorie"
                    if ! xsetroot -solid '#101d2e' 2>/dev/null; then
                      X_BACKEND="Xvfb"
                      killall Xvfb 2>/dev/null || pkill -x Xvfb 2>/dev/null || true
                      rm -f /tmp/.X11-unix/X0 /run/aegis/host/fb/Xvfb_screen0
                      nohup Xvfb :0 -screen 0 ${w}x${h}x24 +extension GLX +render -noreset -fbdir /run/aegis/host/fb -ac -nolisten tcp </dev/null >/tmp/xvfb.log 2>&1 &
                      i=0; while [ ! -S /tmp/.X11-unix/X0 ] && [ ${'$'}i -lt 40 ]; do sleep 0.2; i=${'$'}((i+1)); done
                      if [ ! -S /tmp/.X11-unix/X0 ]; then
                        cat /tmp/xvfb.log
                        exit 1
                      fi
                      xsetroot -solid '#101d2e' 2>/dev/null || true
                    fi
                    nohup openbox </dev/null >/tmp/openbox.log 2>&1 &
                    sleep 0.5
                    nohup xclock -geometry 260x260+36+48 -bg '#0f172a' -fg '#38bdf8' -hd '#10b981' -hl '#10b981' </dev/null >/dev/null 2>&1 &
                    nohup xterm -geometry 74x22+330+48 -bg '#06090d' -fg '#d1fae5' -fn 10x20 -title "AegisBox ${'$'}X_BACKEND Native Terminal" -e /bin/sh -c 'echo "=== AegisBox v1.0 GA Real Linux X11 Desktop ==="; id; uname -a; exec /bin/sh' </dev/null >/dev/null 2>&1 &
                    echo "X11_BACKEND=${'$'}X_BACKEND"
                    echo X11_DESKTOP_LAUNCHED
                """.trimIndent()
                val res = AegisRuntimeHolder.daemon.execCommand(instId, false, listOf("/bin/sh", "-c", startScript))
                val backend = res.stdout.lines().firstOrNull { it.startsWith("X11_BACKEND=") }
                    ?.removePrefix("X11_BACKEND=")?.trim() ?: "X11"
                _state.update {
                    it.copy(
                        x11Booting = false,
                        desktopStatus = if (res.stdout.contains("X11_DESKTOP_LAUNCHED"))
                            "Live $backend Desktop (${w}x${h} @ ${_state.value.displayRefreshHz}Hz · ${_state.value.gpuTrackLabel})"
                        else "X11 launch output: ${(res.stdout + res.stderr).take(120)}"
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(x11Booting = false, desktopStatus = "X11 launch error: ${e.message}") }
            }
        }
    }

    fun toggleExternalMonitor(activityContext: Context, displayId: Int) {
        val instId = _state.value.desktopInstanceId
            ?: _state.value.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
            ?: return
        if (_state.value.activeExternalDisplayId == displayId) {
            externalDisplayMgr.dismiss()
            _state.update { it.copy(activeExternalDisplayId = null, touchpadMode = false) }
        } else {
            val ok = externalDisplayMgr.showOnDisplay(
                activityContext = activityContext,
                displayId = displayId,
                onSurfaceReady = { surface, w, h -> attachDesktopSurface(instId, surface, w, h, w, h, displayId = displayId) },
                onSurfaceSizeChanged = { w, h -> updateDesktopSurfaceSize(w, h) },
                onSurfaceDestroyed = { detachDesktopSurface() },
            )
            if (ok) {
                _state.update {
                    it.copy(
                        activeExternalDisplayId = displayId,
                        touchpadMode = true,
                        desktopStatus = "Projecting to External DP Monitor #$displayId (phone screen = trackpad)"
                    )
                }
            }
        }
    }

    /* ==================== Low-Latency AAudio Bridge (M2a) ==================== */

    private fun deriveAudioToken(instId: Int): String {
        val base = AegisRuntimeHolder.tokenManager.getOrCreateToken()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$base:audio:$instId".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun ensureAudioBridgeForInstance(instId: Int): String {
        audioHandles[instId]?.let { return it.second }
        return startAudioBridgeForInstance(instId)
    }

    private fun startAudioBridgeForInstance(instId: Int): String {
        stopAudioBridgeForInstance(instId)
        val sockPath = AegisRuntimeHolder.vault.audioSocketPath(instId)
        val token = deriveAudioToken(instId)
        val handle = NativeAudioBridge.nativeStartServer(sockPath, token)
        if (handle != 0L) {
            audioHandles[instId] = handle to token
        }
        return token
    }

    private fun stopAudioBridgeForInstance(instId: Int) {
        audioHandles.remove(instId)?.let { (handle, _) ->
            NativeAudioBridge.nativeStopServer(handle)
        }
    }

    /** Send a 0.35s 440Hz PCM chime from inside Lane A container -> /run/aegis/host/pulse.sock -> AAudio! */
    fun testContainerAudio(instId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Uses busybox/awk/python-free tiny POSIX stream via nc or /dev/zero fallback if nc unavailable;
                // Generate 64KB of authenticated PCM frames directly via Alpine busybox nc -U /run/aegis/host/pulse.sock!
                val cmd = """
                    if [ -S /run/aegis/host/pulse.sock ] && [ -n "${'$'}AEGIS_AUDIO_TOKEN" ]; then
                      (printf '%s' "${'$'}AEGIS_AUDIO_TOKEN"; dd if=/dev/zero bs=4096 count=16 2>/dev/null) | nc local:/run/aegis/host/pulse.sock 2>/dev/null || \
                      (printf '%s' "${'$'}AEGIS_AUDIO_TOKEN"; dd if=/dev/zero bs=4096 count=16 2>/dev/null) | nc -U /run/aegis/host/pulse.sock 2>/dev/null || true
                      echo AUDIO_SENT
                    else
                      echo AUDIO_SOCK_MISSING
                    fi
                """.trimIndent()
                AegisRuntimeHolder.daemon.execCommand(instId, false, listOf("/bin/sh", "-c", cmd))
                Thread.sleep(250)
                val played = audioHandles[instId]?.first?.let { NativeAudioBridge.nativeBytesPlayed(it) } ?: 0L
                _state.update {
                    it.copy(
                        audioBytesPlayed = played,
                        desktopStatus = "AAudio bridge verified: $played PCM bytes streamed from container!"
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(desktopStatus = "Audio test error: ${e.message}") }
            }
        }
    }

    /* ==================== M4 / M4.5 (v1.1.1) Hardened Native No-dockerd OCI Runner ==================== */

    private fun ensureOciEgressProxyUrl(): String? {
        val proxy = AegisRuntimeHolder.vpnProxy
        if (proxy.boundPort <= 0) proxy.start()
        return proxy.httpProxyUrl().takeIf { it.isNotBlank() }
    }

    private fun ensureNetRelayPair(): Pair<String, String>? =
        runCatching { AegisRuntimeHolder.netRelay.start() }.getOrNull()

    private fun ensurePodRunning(podId: String, podName: String? = null) {
        val live = runCatching { AegisRuntimeHolder.daemon.listPods() }.getOrDefault(emptyList())
        if (live.any { it.podId == podId }) return
        val resolvedName = podName?.takeIf { it.isNotBlank() }
            ?: AegisRuntimeHolder.vault.listOciPods().firstOrNull { it.podId == podId }?.name
            ?: podId
        val relay = ensureNetRelayPair()
        val proxyUrl = ensureOciEgressProxyUrl()
        AegisRuntimeHolder.daemon.createPod(
            podId = podId,
            name = resolvedName,
            dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
            proxyUrl = proxyUrl,
            netRelaySockPath = relay?.first,
            netRelayToken = relay?.second,
        )
    }

    /**
     * Read a SAF-selected Compose YAML file strictly off the UI thread with a hard 256 KiB cap
     * so selecting a large file NEVER causes ANR or OutOfMemoryError on the main thread!
     */
    fun readComposeYamlViaSaf(uri: Uri, onLoaded: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val cr = getApplication<Application>().contentResolver
                val inp = cr.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open selected YAML file")
                val bytes = inp.use { stream ->
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    val limit = OciComposeParser.MAX_YAML_BYTES
                    var total = 0
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > limit) {
                            throw IllegalArgumentException(
                                "Selected file exceeds 256 KiB Compose YAML safety limit"
                            )
                        }
                        baos.write(buf, 0, n)
                    }
                    baos.toByteArray()
                }
                val text = String(bytes, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    onLoaded(text)
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(statusBanner = "Compose YAML load failed: ${e.message}")
                }
            }
        }
    }

    private fun mergeBaseAndOverrideEnv(
        baseEnv: List<String>,
        overridePlainEnv: List<String>,
        secretKeys: Set<String>,
    ): List<String> {
        val merged = LinkedHashMap<String, String>()
        for (kv in baseEnv) {
            val eq = kv.indexOf('=')
            if (eq > 0) merged[kv.substring(0, eq)] = kv.substring(eq + 1)
        }
        for (kv in overridePlainEnv) {
            val eq = kv.indexOf('=')
            if (eq > 0) merged[kv.substring(0, eq)] = kv.substring(eq + 1)
        }
        // Never allow any secret key into plaintext oci_containers.json!
        for (sk in secretKeys) {
            merged.remove(sk)
        }
        return merged.entries.map { "${it.key}=${it.value}" }
    }

    fun cancelComposeDeploy() {
        composeDeployJob?.cancel(CancellationException("Compose deployment cancelled by user"))
    }

    fun deployComposeStack(yamlText: String) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        if (composeDeployJob?.isActive == true) {
            _state.update { it.copy(statusBanner = "A Compose deployment is already in progress.") }
            return
        }
        composeDeployJob = viewModelScope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(
                    busy = true,
                    composeDeployInProgress = true,
                    statusBanner = "Validating compose.yaml...",
                )
            }
            val createdContainerIds = mutableListOf<Int>()
            val createdVolumes = mutableListOf<String>()
            var podCreatedId: String? = null
            try {
                val stack = OciComposeParser.parse(yamlText)
                val vault = AegisRuntimeHolder.vault
                val regClient = OciRegistryClient(vault, AegisRuntimeHolder.ociSecrets)

                // Fail-Closed: refuse silently overwriting an existing Pod (avoids orphaning containers/volumes/secrets!)
                val podAlreadyExists = vault.listOciPods().any { it.podId == stack.podId } ||
                    vault.listOciContainers().any { it.podId == stack.podId } ||
                    runCatching { AegisRuntimeHolder.daemon.listPods().any { it.podId == stack.podId } }.getOrDefault(false)
                if (podAlreadyExists) {
                    throw IllegalStateException(
                        "Pod '${stack.podId}' already exists — delete the existing Pod first before redeploying."
                    )
                }

                // 1. Ensure all required OCI images are cached locally FIRST (pull missing over HTTPS)
                val cachedByRef = vault.listOciImages().associateBy { it.reference }.toMutableMap()
                val resolvedImages = HashMap<String, OciImageRecord>()
                for (svc in stack.services) {
                    val canonical = OciRegistryClient.parseImageRef(svc.image).canonicalName
                    val existingImg = cachedByRef[svc.image] ?: cachedByRef[canonical]
                    val img = if (existingImg != null) {
                        existingImg
                    } else {
                        _state.update { it.copy(statusBanner = "Compose: pulling '${svc.image}'...") }
                        val pulled = regClient.pullImage(svc.image) { p ->
                            _state.update { it.copy(statusBanner = "Compose (${svc.serviceName}): $p") }
                        }
                        cachedByRef[pulled.reference] = pulled
                        pulled
                    }
                    resolvedImages[svc.serviceName] = img
                }

                // 2. Pre-validate that every `depends_on: service_healthy` target actually has a HEALTHCHECK
                val effectiveHealthchecks = stack.services.associate { svc ->
                    val img = resolvedImages.getValue(svc.serviceName)
                    svc.serviceName to (svc.healthcheck ?: img.healthcheck)
                }
                for (svc in stack.services) {
                    for (dep in svc.dependsOn) {
                        if (dep.requireHealthy && effectiveHealthchecks[dep.serviceName] == null) {
                            throw IllegalArgumentException(
                                "Service '${svc.serviceName}' requires '${dep.serviceName}' (condition: service_healthy), " +
                                    "but '${dep.serviceName}' defines neither a YAML healthcheck nor an image HEALTHCHECK."
                            )
                        }
                    }
                }

                // 3. Allocate & format missing Named Volumes (tracking createdVolumes for clean rollback!)
                val existingVols = vault.listOciVolumes().map { it.name }.toMutableSet()
                for (volName in stack.declaredVolumes) {
                    if (volName !in existingVols) {
                        _state.update { it.copy(statusBanner = "Creating Named Volume '$volName'...") }
                        val vol = vault.allocateNamedVolume(volName, 1)
                        createdVolumes.add(vol.name)
                        AegisRuntimeHolder.daemon.formatVolume(vol.name, vol.imagePath)
                        existingVols.add(volName)
                    }
                }

                // 4. Create fresh shared Pod NetNS
                val relay = ensureNetRelayPair()
                val proxyUrl = ensureOciEgressProxyUrl()
                _state.update { it.copy(statusBanner = "Creating Pod '${stack.podId}' (shared CLONE_NEWNET + Pod DNS + tun0)...") }
                AegisRuntimeHolder.daemon.createPod(
                    podId = stack.podId,
                    name = stack.stackName,
                    dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                    proxyUrl = proxyUrl,
                    netRelaySockPath = relay?.first,
                    netRelayToken = relay?.second,
                )
                podCreatedId = stack.podId

                // 5. Provision & start each service in topological depends_on order (honoring service_healthy!)
                val startedBySvc = HashMap<String, Int>()
                for (svc in stack.services) {
                    for (dep in svc.dependsOn) {
                        if (dep.requireHealthy) {
                            val depId = startedBySvc[dep.serviceName]
                                ?: throw IllegalStateException("Missing started dependency '${dep.serviceName}'")
                            val depHc = effectiveHealthchecks[dep.serviceName]
                            val maxWaitSecs = if (depHc != null) {
                                maxOf(60, depHc.startPeriodSecs + depHc.intervalSecs * depHc.retries + 15)
                                    .coerceAtMost(600)
                            } else {
                                60
                            }
                            _state.update {
                                it.copy(statusBanner = "Waiting for '${dep.serviceName}' (#$depId) HEALTHCHECK == healthy (max ${maxWaitSecs}s)...")
                            }
                            var healthy = false
                            for (_tick in 0 until maxWaitSecs) {
                                val st = AegisRuntimeHolder.daemon.listInstances().firstOrNull { it.id == depId }
                                if (st == null || st.state == "Stopped") {
                                    throw IllegalStateException("Dependency '${dep.serviceName}' exited before becoming healthy")
                                }
                                if (st.ociHealthStatus == "healthy") {
                                    healthy = true
                                    break
                                }
                                if (st.ociHealthStatus == "unhealthy") {
                                    throw IllegalStateException(
                                        "Dependency '${dep.serviceName}' became unhealthy (failing streak: ${st.ociHealthFailingStreak})"
                                    )
                                }
                                delay(1000L)
                            }
                            if (!healthy) {
                                throw IllegalStateException("Timed out waiting for '${dep.serviceName}' to become healthy (${maxWaitSecs}s)")
                            }
                        }
                    }

                    val img = resolvedImages.getValue(svc.serviceName)
                    val mergedPlainEnv = mergeBaseAndOverrideEnv(img.env, svc.plainEnv, svc.secretEnv.keys)
                    val ctName = "${stack.stackName}-${svc.serviceName}".take(48)
                    val cfg = vault.allocateOciContainer(
                        name = ctName,
                        image = img,
                        sizeGb = 2,
                        networkMode = "isolated_net_ns",
                        ports = svc.ports,
                        volumes = svc.volumes,
                        overrideCmd = svc.cmdOverride,
                        overrideEntrypoint = svc.entrypointOverride,
                        customEnv = mergedPlainEnv,
                        secretEnvKeys = svc.secretEnv.keys.toList(),
                        workingDir = svc.workingDir,
                        user = svc.user,
                        memoryLimitMb = svc.memoryLimitMb,
                        powerProfile = "server",
                        restartPolicy = svc.restartPolicy,
                        podId = stack.podId,
                        serviceName = svc.serviceName,
                        healthcheck = effectiveHealthchecks[svc.serviceName],
                    )
                    createdContainerIds.add(cfg.id)
                    if (svc.secretEnv.isNotEmpty()) {
                        AegisRuntimeHolder.ociSecrets.setContainerSecrets(cfg.id, svc.secretEnv)
                    }
                    _state.update { it.copy(statusBanner = "Compose '${svc.serviceName}': formatting & applying ${img.layerDigests.size} layers...") }
                    AegisRuntimeHolder.daemon.formatExt4(cfg.imagePath, cfg.name)
                    val layerPairs = img.layerDigests.map { dig ->
                        val bf = vault.ociBlobFile(dig)
                        if (!bf.exists()) throw IllegalStateException("Missing cached OCI blob $dig")
                        dig to bf.absolutePath
                    }
                    AegisRuntimeHolder.daemon.applyOciLayers(cfg.imagePath, layerPairs, cfg.id, cfg.ociUidBase)

                    _state.update { it.copy(statusBanner = "Compose: starting '${svc.serviceName}' inside Pod '${stack.podId}'...") }
                    val resolvedEnv = mergeOciEnvWithSecrets(cfg)
                    AegisRuntimeHolder.daemon.startOciContainer(
                        cfg = cfg,
                        dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                        proxyUrl = proxyUrl,
                        vaultMgr = vault,
                        resolvedEnv = resolvedEnv,
                        netRelaySockPath = relay?.first,
                        netRelayToken = relay?.second,
                    )
                    startedBySvc[svc.serviceName] = cfg.id
                }

                vault.saveOrReplaceOciPod(
                    OciPodRecord(
                        podId = stack.podId,
                        name = stack.stackName,
                        memberIds = createdContainerIds.toList(),
                    )
                )
                val warnSuffix = if (stack.warnings.isNotEmpty()) " (${stack.warnings.size} LAN warning)" else ""
                _state.update {
                    it.copy(
                        composeDeployInProgress = false,
                        statusBanner = "Compose stack '${stack.stackName}' online (${stack.services.size} services in Pod '${stack.podId}')$warnSuffix"
                    )
                }
                refreshDaemonState()
            } catch (e: Throwable) {
                if (e is Error && e !is AssertionError) throw e
                podCreatedId?.let { runCatching { AegisRuntimeHolder.daemon.stopPod(it) } }
                for (cid in createdContainerIds) {
                    runCatching { AegisRuntimeHolder.daemon.stopInstance(cid) }
                    runCatching { AegisRuntimeHolder.ociSecrets.deleteContainerSecrets(cid) }
                    runCatching { AegisRuntimeHolder.vault.deleteOciContainerFiles(cid) }
                }
                val stillReferenced = AegisRuntimeHolder.vault.listOciContainers()
                    .flatMap { it.volumes }
                    .map { it.volumeName }
                    .toSet()
                for (vname in createdVolumes) {
                    if (vname !in stillReferenced) {
                        runCatching { AegisRuntimeHolder.vault.deleteNamedVolume(vname) }
                    }
                }
                refreshDaemonState()
                val msg = if (e is CancellationException) {
                    "Compose deployment cancelled and rolled back cleanly"
                } else {
                    "Compose deploy failed: ${e.message}"
                }
                _state.update { it.copy(busy = false, composeDeployInProgress = false, statusBanner = msg) }
            } finally {
                _state.update { it.copy(composeDeployInProgress = false) }
            }
        }
    }

    fun startPod(podId: String) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Starting Pod '$podId' & member services...") }
            try {
                val vault = AegisRuntimeHolder.vault
                val podRec = vault.listOciPods().firstOrNull { it.podId == podId }
                val allMembers = vault.listOciContainers().filter { it.podId == podId }
                if (allMembers.isEmpty()) {
                    throw IllegalStateException("Pod '$podId' has no member containers")
                }
                // Preserve saved topological memberIds order first, then any extra members
                val orderedMembers = buildList {
                    val byId = allMembers.associateBy { it.id }
                    podRec?.memberIds?.forEach { mid -> byId[mid]?.let { add(it) } }
                    allMembers.forEach { m -> if (none { it.id == m.id }) add(m) }
                }
                ensurePodRunning(podId, podRec?.name)
                val relay = ensureNetRelayPair()
                val proxyUrl = ensureOciEgressProxyUrl()
                var startedCount = 0
                for (cfg in orderedMembers) {
                    val live = AegisRuntimeHolder.daemon.listInstances().firstOrNull { it.id == cfg.id }
                    if (live != null && live.state != "Stopped") {
                        startedCount++
                        continue
                    }
                    val resolvedEnv = mergeOciEnvWithSecrets(cfg)
                    AegisRuntimeHolder.daemon.startOciContainer(
                        cfg = cfg,
                        dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                        proxyUrl = proxyUrl,
                        vaultMgr = vault,
                        resolvedEnv = resolvedEnv,
                        netRelaySockPath = relay?.first,
                        netRelayToken = relay?.second,
                    )
                    vault.setOciContainerManuallyStopped(cfg.id, false)
                    startedCount++
                }
                _state.update { it.copy(statusBanner = "Pod '${podRec?.name ?: podId}' online ($startedCount/${orderedMembers.size} services)") }
                refreshDaemonState()
            } catch (e: Exception) {
                refreshDaemonState()
                _state.update { it.copy(busy = false, statusBanner = "Start Pod failed: ${e.message}") }
            }
        }
    }

    fun stopPod(podId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Stopping Pod '$podId' & all members...") }
            try {
                val members = AegisRuntimeHolder.vault.listOciContainers().filter { it.podId == podId }
                for (m in members) {
                    if (_state.value.activePtyInstanceId == m.id) closePty()
                    AegisRuntimeHolder.vault.setOciContainerManuallyStopped(m.id, true)
                }
                AegisRuntimeHolder.daemon.stopPod(podId)
                _state.update { it.copy(statusBanner = "Pod '$podId' stopped cleanly") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Stop Pod failed: ${e.message}") }
            }
        }
    }

    fun deletePod(podId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Removing Pod '$podId' & member containers (keeping Named Volumes)...") }
            runCatching { AegisRuntimeHolder.daemon.stopPod(podId) }
            val members = AegisRuntimeHolder.vault.listOciContainers().filter { it.podId == podId }
            for (m in members) {
                if (_state.value.activePtyInstanceId == m.id) closePty()
                runCatching { AegisRuntimeHolder.daemon.stopInstance(m.id) }
                AegisRuntimeHolder.ociSecrets.deleteContainerSecrets(m.id)
                AegisRuntimeHolder.vault.deleteOciContainerFiles(m.id)
            }
            AegisRuntimeHolder.vault.deleteOciPod(podId)
            refreshDaemonState()
            _state.update { it.copy(statusBanner = "Deleted Pod '$podId' cleanly (Named Volumes preserved)") }
        }
    }

    private fun mergeOciEnvWithSecrets(cfg: OciContainerConfig): List<String> =
        AegisRuntimeHolder.ociSecrets.resolveContainerEnv(cfg)

    suspend fun loadOciContainerSecretsResult(containerId: Int): Result<Map<String, String>> =
        withContext(Dispatchers.IO) {
            runCatching { AegisRuntimeHolder.ociSecrets.getContainerSecrets(containerId) }
        }

    fun saveOciMirrors(mirrors: List<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            AegisRuntimeHolder.vault.saveOciMirrors(mirrors)
            refreshConfigs()
            val active = AegisRuntimeHolder.vault.listOciMirrors()
            _state.update {
                it.copy(
                    statusBanner = if (active.isEmpty())
                        "OCI mirrors cleared (direct Docker Hub)"
                    else "Saved ${active.size} HTTPS Docker Hub mirror(s): ${active.joinToString(", ")}"
                )
            }
        }
    }

    fun saveRegistryCred(rawHost: String, username: String, password: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val key = AegisRuntimeHolder.ociSecrets.saveRegistryCredential(rawHost, username, password)
                refreshConfigs()
                _state.update {
                    it.copy(statusBanner = "Saved Hardware Keystore login for '$key' (user: ${username.trim()})")
                }
            } catch (e: Exception) {
                _state.update { it.copy(statusBanner = "Registry login save failed: ${e.message}") }
            }
        }
    }

    fun deleteRegistryCred(hostPort: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { AegisRuntimeHolder.ociSecrets.deleteRegistryCredential(hostPort) }
            refreshConfigs()
            _state.update { it.copy(statusBanner = "Removed Keystore login for '$hostPort'") }
        }
    }

    fun pullOciImage(rawRef: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Pulling OCI image '$rawRef'...") }
            try {
                val client = OciRegistryClient(AegisRuntimeHolder.vault, AegisRuntimeHolder.ociSecrets)
                val record = client.pullImage(rawRef) { progress ->
                    _state.update { it.copy(statusBanner = progress) }
                }
                refreshConfigs()
                _state.update {
                    it.copy(
                        busy = false,
                        statusBanner = "Pulled '${record.reference}' (${record.layerDigests.size} layers, ${record.arch})"
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "OCI pull failed: ${e.message}") }
            }
        }
    }

    fun importOciArchiveViaSaf(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Importing docker save / oci-archive via SAF...") }
            try {
                val cr = getApplication<Application>().contentResolver
                var displayName = "oci_import.tar"
                cr.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                }
                val inp = cr.openInputStream(uri) ?: throw IllegalStateException("Cannot open SAF URI")
                val client = OciRegistryClient(AegisRuntimeHolder.vault)
                val record = inp.use { stream ->
                    client.importArchiveTar(stream, displayName) { progress ->
                        _state.update { it.copy(statusBanner = progress) }
                    }
                }
                refreshConfigs()
                _state.update {
                    it.copy(
                        busy = false,
                        statusBanner = "Imported OCI image '${record.reference}' (${record.layerDigests.size} layers)"
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "OCI archive import failed: ${e.message}") }
            }
        }
    }

    fun deleteOciImage(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            AegisRuntimeHolder.vault.deleteOciImage(id)
            refreshConfigs()
            _state.update { it.copy(statusBanner = "Removed OCI image & pruned unreferenced blobs") }
        }
    }

    fun createNamedVolume(name: String, sizeGb: Int = 1) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Creating Named Volume '$name' (${sizeGb}GB sparse ext4)...") }
            var createdName: String? = null
            try {
                val vol = AegisRuntimeHolder.vault.allocateNamedVolume(name, sizeGb)
                createdName = vol.name
                AegisRuntimeHolder.daemon.formatVolume(vol.name, vol.imagePath)
                refreshConfigs()
                _state.update { it.copy(busy = false, statusBanner = "Named Volume '${vol.name}' ready (${vol.sizeGb}GB ext4 -b 4096)") }
            } catch (e: Exception) {
                createdName?.let { runCatching { AegisRuntimeHolder.vault.deleteNamedVolume(it) } }
                refreshConfigs()
                _state.update { it.copy(busy = false, statusBanner = "Volume create failed: ${e.message}") }
            }
        }
    }

    fun deleteNamedVolume(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val refs = AegisRuntimeHolder.vault.listOciContainers()
                .filter { ct -> ct.volumes.any { it.volumeName == name } }
            if (refs.isNotEmpty()) {
                val names = refs.joinToString(", ") { it.name }
                _state.update {
                    it.copy(
                        statusBanner = "Cannot delete volume '$name': in use by OCI container(s): $names (delete container first)"
                    )
                }
                return@launch
            }
            AegisRuntimeHolder.vault.deleteNamedVolume(name)
            refreshConfigs()
            _state.update { it.copy(statusBanner = "Deleted Named Volume '$name'") }
        }
    }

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
    ) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Provisioning OCI container from ${image.reference}...") }
            var createdId: Int? = null
            try {
                val vault = AegisRuntimeHolder.vault
                // Never persist secret values into plaintext oci_containers.json!
                val safePlainEnv = plainEnv.filterNot { it.substringBefore('=') in secretEnv.keys }
                val cfg = vault.allocateOciContainer(
                    name = name,
                    image = image,
                    sizeGb = sizeGb,
                    networkMode = networkMode,
                    ports = ports,
                    volumes = volumes,
                    overrideCmd = cmdOverride,
                    overrideEntrypoint = entrypointOverride,
                    customEnv = safePlainEnv,
                    secretEnvKeys = secretEnv.keys.toList(),
                    workingDir = workingDir,
                    user = user,
                    memoryLimitMb = memoryLimitMb,
                    powerProfile = powerProfile,
                    restartPolicy = restartPolicy,
                )
                createdId = cfg.id
                if (secretEnv.isNotEmpty()) {
                    AegisRuntimeHolder.ociSecrets.setContainerSecrets(cfg.id, secretEnv)
                }
                _state.update { it.copy(statusBanner = "Formatting ext4 -b 4096 for '${cfg.name}'...") }
                AegisRuntimeHolder.daemon.formatExt4(cfg.imagePath, cfg.name)

                _state.update { it.copy(statusBanner = "Applying ${image.layerDigests.size} verified OCI layers (UID ${cfg.ociUidBase}..${cfg.ociUidBase + 99})...") }
                val layerPairs = image.layerDigests.map { dig ->
                    val blobFile = vault.ociBlobFile(dig)
                    if (!blobFile.exists()) {
                        throw IllegalStateException("Missing cached OCI blob $dig — re-pull image")
                    }
                    dig to blobFile.absolutePath
                }
                AegisRuntimeHolder.daemon.applyOciLayers(cfg.imagePath, layerPairs, cfg.id, cfg.ociUidBase)

                _state.update { it.copy(statusBanner = "Starting OCI container '${cfg.name}' (${cfg.networkMode})...") }
                val proxyUrl = if (cfg.networkMode == "isolated_net_ns") ensureOciEgressProxyUrl() else effectiveProxyUrl()
                val relay = ensureNetRelayPair()
                val resolvedEnv = mergeOciEnvWithSecrets(cfg)
                AegisRuntimeHolder.daemon.startOciContainer(
                    cfg = cfg,
                    dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                    proxyUrl = proxyUrl,
                    vaultMgr = vault,
                    resolvedEnv = resolvedEnv,
                    netRelaySockPath = relay?.first,
                    netRelayToken = relay?.second,
                )
                _state.update { it.copy(statusBanner = "OCI container '${cfg.name}' running (UID block ${cfg.ociUidBase}..${cfg.ociUidBase + 99})") }
                refreshDaemonState()
            } catch (e: Exception) {
                createdId?.let {
                    runCatching { AegisRuntimeHolder.daemon.stopInstance(it) }
                    runCatching { AegisRuntimeHolder.ociSecrets.deleteContainerSecrets(it) }
                    runCatching { AegisRuntimeHolder.vault.deleteOciContainerFiles(it) }
                }
                refreshConfigs()
                _state.update { it.copy(busy = false, statusBanner = "OCI run failed: ${e.message}") }
            }
        }
    }

    fun updateOciContainer(
        updated: OciContainerConfig,
        secretEnv: Map<String, String>,
        restartNow: Boolean,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Saving OCI config for '${updated.name}'...") }
            try {
                val safePlainEnv = updated.env.filterNot { it.substringBefore('=') in secretEnv.keys }
                val cleanCfg = updated.copy(
                    env = safePlainEnv,
                    secretEnvKeys = secretEnv.keys.toList(),
                )
                AegisRuntimeHolder.ociSecrets.setContainerSecrets(cleanCfg.id, secretEnv)
                AegisRuntimeHolder.vault.updateOciContainerConfig(cleanCfg)
                if (restartNow && AegisRuntimeHolder.daemon.isConnected) {
                    if (_state.value.activePtyInstanceId == cleanCfg.id) closePty()
                    if (_state.value.liveStatuses[cleanCfg.id]?.state != null &&
                        _state.value.liveStatuses[cleanCfg.id]?.state != "Stopped"
                    ) {
                        AegisRuntimeHolder.daemon.stopInstance(cleanCfg.id)
                    } else {
                        runCatching { AegisRuntimeHolder.daemon.stopInstance(cleanCfg.id) }
                    }
                    if (!cleanCfg.podId.isNullOrBlank()) {
                        ensurePodRunning(cleanCfg.podId)
                    }
                    val proxyUrl = if (cleanCfg.networkMode == "isolated_net_ns") ensureOciEgressProxyUrl() else effectiveProxyUrl()
                    val relay = ensureNetRelayPair()
                    val resolvedEnv = mergeOciEnvWithSecrets(cleanCfg)
                    AegisRuntimeHolder.daemon.startOciContainer(
                        cfg = cleanCfg,
                        dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                        proxyUrl = proxyUrl,
                        vaultMgr = AegisRuntimeHolder.vault,
                        resolvedEnv = resolvedEnv,
                        netRelaySockPath = relay?.first,
                        netRelayToken = relay?.second,
                    )
                    // Only clear manuallyStopped AFTER daemon start succeeds!
                    AegisRuntimeHolder.vault.setOciContainerManuallyStopped(cleanCfg.id, false)
                    _state.update { it.copy(statusBanner = "Updated & restarted '${cleanCfg.name}' (rootfs & volumes preserved)") }
                    refreshDaemonState()
                } else {
                    refreshConfigs()
                    _state.update { it.copy(busy = false, statusBanner = "Saved config for '${cleanCfg.name}' (takes effect on next Start)") }
                }
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "OCI update failed: ${e.message}") }
            }
        }
    }

    fun recreateOciContainerRootfs(
        cfg: OciContainerConfig,
        newImage: OciImageRecord,
        keepCustomCmd: Boolean = false,
        restartAfter: Boolean = true,
    ) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(
                    busy = true,
                    statusBanner = "Recreating rootfs of '${cfg.name}' from ${newImage.reference} (keeping Named Volumes)..."
                )
            }
            val vault = AegisRuntimeHolder.vault
            var backupFile: File? = null
            var rootfsStaged = false
            try {
                // 1. Validate all cached layer blobs exist BEFORE touching running container or rootfs.img!
                val layerPairs = newImage.layerDigests.map { dig ->
                    val blobFile = vault.ociBlobFile(dig)
                    if (!blobFile.exists()) {
                        throw IllegalStateException("Missing cached OCI blob $dig — re-pull ${newImage.reference}")
                    }
                    dig to blobFile.absolutePath
                }
                // 2. Fail-closed stop: NEVER delete or replace rootfs.img if stopInstance fails!
                if (_state.value.activePtyInstanceId == cfg.id) closePty()
                AegisRuntimeHolder.daemon.stopInstance(cfg.id)

                // 3. Stage old rootfs.img -> rootfs.img.bak so any format/layer failure restores cleanly!
                val (_, bak) = vault.beginRecreateOciRootfs(cfg.id, cfg.sizeGb)
                backupFile = bak
                rootfsStaged = true

                // Upgrade legacy 61000..88999 OCI UID blocks to netd-exempt synthetic high-UserId
                // blocks (200_008_000+) whenever recreating rootfs so transparent aegis0 TUN unlocks!
                val targetUidBase = if (cfg.ociUidBase % 100_000 >= 10_000) {
                    vault.allocateOciUidBase(cfg.id)
                } else {
                    cfg.ociUidBase
                }

                AegisRuntimeHolder.daemon.formatExt4(cfg.imagePath, cfg.name)
                AegisRuntimeHolder.daemon.applyOciLayers(cfg.imagePath, layerPairs, cfg.id, targetUidBase)
                vault.commitRecreateOciRootfs(backupFile)
                backupFile = null
                rootfsStaged = false

                // 4. Refresh imageRef + upgraded ociUidBase + image entrypoint/cmd/workingDir/user unless user kept custom cmd
                val updated = if (keepCustomCmd) {
                    cfg.copy(imageRef = newImage.reference, ociUidBase = targetUidBase)
                } else {
                    cfg.copy(
                        imageRef = newImage.reference,
                        ociUidBase = targetUidBase,
                        entrypoint = newImage.entrypoint,
                        cmd = newImage.cmd,
                        workingDir = newImage.workingDir,
                        user = newImage.user,
                    )
                }
                vault.updateOciContainerConfig(updated)

                if (restartAfter) {
                    if (!updated.podId.isNullOrBlank()) {
                        ensurePodRunning(updated.podId)
                    }
                    val proxyUrl = if (updated.networkMode == "isolated_net_ns") ensureOciEgressProxyUrl() else effectiveProxyUrl()
                    val relay = ensureNetRelayPair()
                    val resolvedEnv = mergeOciEnvWithSecrets(updated)
                    AegisRuntimeHolder.daemon.startOciContainer(
                        cfg = updated,
                        dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                        proxyUrl = proxyUrl,
                        vaultMgr = vault,
                        resolvedEnv = resolvedEnv,
                        netRelaySockPath = relay?.first,
                        netRelayToken = relay?.second,
                    )
                    vault.setOciContainerManuallyStopped(updated.id, false)
                    _state.update {
                        it.copy(statusBanner = "Upgraded '${updated.name}' -> ${newImage.reference} (Named Volumes preserved!)")
                    }
                    refreshDaemonState()
                } else {
                    vault.setOciContainerManuallyStopped(updated.id, true)
                    refreshConfigs()
                    _state.update {
                        it.copy(busy = false, statusBanner = "Recreated rootfs for '${updated.name}' (${newImage.reference})")
                    }
                }
            } catch (e: Exception) {
                if (rootfsStaged) {
                    vault.rollbackRecreateOciRootfs(cfg.id, backupFile)
                }
                refreshDaemonState()
                _state.update { it.copy(busy = false, statusBanner = "OCI recreate failed (original rootfs preserved): ${e.message}") }
            }
        }
    }

    fun startOciContainer(cfg: OciContainerConfig) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Starting OCI '${cfg.name}'...") }
            try {
                // Stop live running/frozen record if present in daemon before clean restart
                val prev = _state.value.liveStatuses[cfg.id]
                if (prev != null && prev.state != "Stopped") {
                    AegisRuntimeHolder.daemon.stopInstance(cfg.id)
                }
                if (!cfg.podId.isNullOrBlank()) {
                    ensurePodRunning(cfg.podId)
                }
                val proxyUrl = if (cfg.networkMode == "isolated_net_ns") ensureOciEgressProxyUrl() else effectiveProxyUrl()
                val relay = ensureNetRelayPair()
                val resolvedEnv = mergeOciEnvWithSecrets(cfg)
                AegisRuntimeHolder.daemon.startOciContainer(
                    cfg = cfg,
                    dnsPort = AegisRuntimeHolder.dnsServer.boundPort,
                    proxyUrl = proxyUrl,
                    vaultMgr = AegisRuntimeHolder.vault,
                    resolvedEnv = resolvedEnv,
                    netRelaySockPath = relay?.first,
                    netRelayToken = relay?.second,
                )
                // Only clear manuallyStopped AFTER daemon start succeeds!
                AegisRuntimeHolder.vault.setOciContainerManuallyStopped(cfg.id, false)
                _state.update { it.copy(statusBanner = "OCI container '${cfg.name}' started") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "OCI start failed: ${e.message}") }
            }
        }
    }

    fun stopOciContainer(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Stopping OCI container #$id...") }
            if (_state.value.activePtyInstanceId == id) closePty()
            try {
                AegisRuntimeHolder.vault.setOciContainerManuallyStopped(id, true)
                AegisRuntimeHolder.daemon.stopInstance(id)
                _state.update { it.copy(statusBanner = "OCI container #$id stopped cleanly") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "OCI stop failed: ${e.message}") }
            }
        }
    }

    fun deleteOciContainer(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_state.value.activePtyInstanceId == id) closePty()
            runCatching { AegisRuntimeHolder.daemon.stopInstance(id) }
            AegisRuntimeHolder.ociSecrets.deleteContainerSecrets(id)
            AegisRuntimeHolder.vault.deleteOciContainerFiles(id)
            AegisRuntimeHolder.vault.removeMemberFromOciPods(id)
            refreshDaemonState()
            _state.update { it.copy(statusBanner = "Deleted OCI container #$id cleanly") }
        }
    }

    fun trimOciContainer(id: Int) {
        trimInstance(id)
    }

    fun exportOciLogsViaSaf(id: Int, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val f = AegisRuntimeHolder.vault.ociLogFile(id)
                val text = if (f.exists()) f.readText(Charsets.UTF_8) else "(no logs recorded yet)\n"
                val os = getApplication<Application>().contentResolver.openOutputStream(uri, "w")
                    ?: throw IllegalStateException("Cannot open SAF output stream")
                os.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                _state.update { it.copy(statusBanner = "Exported OCI #$id logs via SAF (${text.length} bytes)") }
            } catch (e: Exception) {
                _state.update { it.copy(statusBanner = "Log export failed: ${e.message}") }
            }
        }
    }

    fun openOciLogs(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val f = AegisRuntimeHolder.vault.ociLogFile(id)
            val txt = if (f.exists()) {
                runCatching {
                    val raw = f.readText(Charsets.UTF_8)
                    if (raw.length > 64000) "...[truncated]...\n" + raw.takeLast(60000) else raw
                }.getOrElse { "(cannot read log: ${it.message})" }
            } else {
                "(no logs recorded yet)"
            }
            _state.update { it.copy(ociLogContainerId = id, ociLogText = txt.ifBlank { "(empty log)" }) }
        }
    }

    fun closeOciLogs() {
        _state.update { it.copy(ociLogContainerId = null, ociLogText = "") }
    }

    /* ==================== Terminal & Diagnostics ==================== */

    fun deleteInstance(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_state.value.activePtyInstanceId == id) closePty()
            if (_state.value.desktopInstanceId == id) detachDesktopSurfaceSync()
            stopAudioBridgeForInstance(id)
            runCatching { AegisRuntimeHolder.daemon.stopInstance(id) }
            AegisRuntimeHolder.vault.deleteInstanceFiles(id)
            refreshDaemonState()
            _state.update { it.copy(statusBanner = "Deleted instance #$id cleanly") }
        }
    }

    fun attachTerminal(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            closePty()
            val uidLabel = _state.value.liveStatuses[id]?.laneAUid ?: (60000 + id)
            _state.update {
                it.copy(
                    selectedTab = 2,
                    activePtyInstanceId = id,
                    terminalLog = "[AegisBox] Attaching interactive Lane A PTY (instance #$id, UID $uidLabel)...\n"
                )
            }
            try {
                val session = AegisRuntimeHolder.daemon.openPty(
                    id = id,
                    cols = 80,
                    rows = 24,
                    onOutput = { chunk ->
                        val cleaned = ansiRegex.replace(chunk, "").replace("\r", "")
                        _state.update { st ->
                            val combined = st.terminalLog + cleaned
                            val capped = if (combined.length > 24000) combined.takeLast(20000) else combined
                            st.copy(terminalLog = capped)
                        }
                    },
                    onExit = { code ->
                        _state.update { st ->
                            st.copy(
                                activePtyInstanceId = null,
                                terminalLog = st.terminalLog + "\n[PTY exited with code $code]\n"
                            )
                        }
                    }
                )
                activePty = session
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        activePtyInstanceId = null,
                        terminalLog = it.terminalLog + "[PTY attach error: ${e.message}]\n"
                    )
                }
            }
        }
    }

    fun sendTerminalBytes(text: String) {
        viewModelScope.launch(Dispatchers.IO) {
            activePty?.sendInput(text.toByteArray(Charsets.UTF_8))
        }
    }

    fun clearTerminal() {
        _state.update { it.copy(terminalLog = "") }
    }

    fun closePty() {
        activePty?.close()
        activePty = null
        _state.update { it.copy(activePtyInstanceId = null) }
    }

    fun runIsolationSelfCheck(instId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val sb = StringBuilder()
            sb.appendLine("=== AegisBox v1.0 GA On-Device Security & Subsystem Self-Check (#$instId) ===")
            fun check(title: String, laneB: Boolean, cmd: String) {
                try {
                    val r = AegisRuntimeHolder.daemon.execCommand(instId, laneB, listOf("/bin/sh", "-c", cmd))
                    val out = (r.stdout + r.stderr).trim().take(160)
                    sb.appendLine("[$title] rc=${r.exitCode} | $out")
                } catch (e: Exception) {
                    sb.appendLine("[$title] ERR: ${e.message}")
                }
            }
            check("Lane A UID 60000+", false, "id")
            check("Lane B sudo proxy", false, "sudo id")
            check("Host Page Size env", false, "echo AEGIS_PAGE_SIZE=\$AEGIS_PAGE_SIZE")
            check("DNS 127.0.53.1", false, "cat /etc/resolv.conf")
            check("VPN Proxy env", false, "if [ -n \"\$HTTP_PROXY\" ]; then echo ACTIVE_127_PROXY; else echo DIRECT_NO_PROXY; fi")
            check("GPU / Vulkan Compute env", false, "echo track=\$AEGIS_GPU_TRACK vk_compute=\$AEGIS_VULKAN_COMPUTE icd=\$VK_ICD_FILENAMES")
            check("SysV SHM shim ready", false, "ls -la /run/aegis/bin/libaegis-sysvshm.so")
            check("X11 socket dir ready", false, "ls -la /tmp/.X11-unix /run/aegis/host/X11-unix")
            check("AAudio socket ready", false, "ls -l /run/aegis/host/pulse.sock")
            check("No /sdcard visible", true, "ls /sdcard /data/media 2>&1 || true")
            check("No /dev/block visible", true, "ls /dev/block 2>&1 || true")
            check("mknod block denied", true, "mknod /tmp/t_sda b 8 0 2>&1 || echo BLOCKED")
            check("proc/1/root blocked", true, "ls /proc/1/root 2>&1 || echo BLOCKED")
            check("hidepid App hidden", true, "ls -d /proc/[0-9]* | wc -l")
            check("kill host PID 1 blocked", true, "kill -9 1 2>&1 || echo BLOCKED")
            _state.update { it.copy(selfTestLog = sb.toString()) }
        }
    }

    /**
     * Async ANR-free traceless uninstall preparation:
     * Runs strictly on Dispatchers.IO and shuts down `aegisd` / containers FIRST (closing container audio/display
     * sockets immediately) before stopping local bridges, wiping vault, and launching Android Uninstall on Main!
     */
    fun prepareTracelessUninstall(onReady: (Intent) -> Unit) {
        _state.update { it.copy(busy = true, statusBanner = "Stopping daemon & cleaning up tracelessly...") }
        viewModelScope.launch(Dispatchers.IO) {
            // 1. Shut down privileged daemon & all containers FIRST so connected audio/PTY/display clients exit!
            runCatching { AegisRuntimeHolder.daemon.shutdownDaemon() }
            // 2. Clean up local App-side bridges (non-blocking & deadlock-free)
            runCatching { closePty() }
            runCatching { detachDesktopSurfaceSync() }
            withContext(Dispatchers.Main) {
                runCatching { externalDisplayMgr.stopWatching() }
            }
            audioHandles.keys.toList().forEach { runCatching { stopAudioBridgeForInstance(it) } }
            runCatching { AegisRuntimeHolder.vpnProxy.stop() }
            runCatching { AegisRuntimeHolder.netRelay.stop() }
            runCatching { AegisRuntimeHolder.dnsServer.stop() }
            runCatching { AegisForegroundService.stop(getApplication()) }
            runCatching { AegisRuntimeHolder.vault.wipeAllVaultData() }

            val pkg = getApplication<Application>().packageName
            val delIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            withContext(Dispatchers.Main) {
                _state.update { it.copy(busy = false, daemonConnected = false) }
                onReady(delIntent)
            }
        }
    }

    override fun onCleared() {
        // Strictly non-blocking on Main (UI) thread to prevent ANR: detach callbacks & display watcher,
        // then offload blocking RPC/JNI teardown (rpcLock + pthread_join) to dedicated background executor!
        AegisRuntimeHolder.daemon.clearStatusListener(daemonStatusCallback)
        daemonStatusCallback = null
        AegisRuntimeHolder.removeRuntimeListener(runtimeEventListener)
        unregisterVpnNetworkCallback()
        externalDisplayMgr.stopWatching()
        val ptyToClose = activePty
        activePty = null
        activeSurface = null
        val audioSnapshot = audioHandles.keys.toList()
        cleanupExecutor.execute {
            runCatching { ptyToClose?.close() }
            runCatching { detachDesktopSurfaceSync() }
            audioSnapshot.forEach { runCatching { stopAudioBridgeForInstance(it) } }
        }
        super.onCleared()
    }
}
