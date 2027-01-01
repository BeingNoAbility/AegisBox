package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.os.Build
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Clean injectable contract for AegisBox's private app-owned vault (`/data/user/0/<pkg>/files/vault/`).
 */
interface VaultStore {
    val vaultRoot: File
    val instancesRoot: File
    val driversRoot: File
    val cacheRoot: File
    val ociCacheRoot: File
    val ociBlobsDir: File
    val volumesRoot: File
    val runRoot: File

    fun controlSocketPath(): String
    fun instanceSocketDir(id: Int): File
    fun newPtySocketPath(seq: Int): String
    fun newExecStreamSocketPath(seq: Int): String
    fun newBackupSocketPath(seq: Int): String
    fun newExchangeExportSocketPath(seq: Int): String
    fun displaySocketPath(id: Int): String
    fun audioSocketPath(id: Int): String
    fun deltaImageFile(id: Int): File
    fun ociLogFile(id: Int): File
    fun ociBlobFile(digest: String): File
    fun volumeImageFile(name: String): File
    fun allocateOciUidBase(instId: Int): Int
    fun newSessionToken64(): String
    fun deviceArch(): String
    fun wipeAllVaultData(): VaultWipeResult

    fun getScreenOffFreezeDelaySec(): Int
    fun setScreenOffFreezeDelaySec(sec: Int)
    fun getThemeMode(): String
    fun setThemeMode(mode: String)
    fun getVaultSettings(): VaultSettings
    fun updateVaultSettings(transform: (VaultSettings) -> VaultSettings): VaultSettings
    fun isBootAutoStartGlobalEnabled(): Boolean
    fun setBootAutoStartGlobalEnabled(enabled: Boolean)
    fun recordBootAttempt(): Boolean
    fun markBootHealthy()
    fun isBootCircuitBreakerTripped(): Boolean
    fun resetBootCircuitBreaker()

    fun listConfigs(): List<InstanceConfig>
    fun updateInstanceGpu(id: Int, gpuMode: String, driverProfile: String)
    fun updateInstanceSudoPolicy(id: Int, sudoPolicy: String)
    fun updateInstancePowerProfile(id: Int, powerProfile: String)
    fun updateInstanceAutoStart(id: Int, autoStart: Boolean)
    fun updateInstanceOciCtl(id: Int, enableOciCtl: Boolean)
    fun updateInstanceSizeGb(id: Int, newSizeGb: Int)
    fun updateInstanceDesktopProfile(id: Int, desktopProfile: String)
    fun updateInstanceMirror(
        id: Int,
        packageMirrorId: String,
        customMirrorUrl: String,
        appliedMirrorKey: String = "",
    )
    fun updateInstanceAppliedMirrorKey(id: Int, appliedMirrorKey: String)
    fun updateInstanceSsh(id: Int, ssh: InstanceSshConfig): InstanceConfig? = null
    fun updateInstanceClipboardSync(id: Int, enabled: Boolean): InstanceConfig? = null
    fun updateInstanceGuestLocale(id: Int, guestLocale: String): InstanceConfig? = null
    fun updateInstanceNetworkMode(id: Int, networkMode: String): InstanceConfig? = null
    fun listDriverProfiles(): List<String>
    fun driverProfileDir(profile: String): File?
    fun importDriverProfile(fileName: String, input: InputStream): String
    fun deleteDriverProfile(profile: String)
    fun officialTurnipStatus(): OfficialTurnipStatus = OfficialTurnipStatus(installed = false)
    fun isOfficialTurnipInstalled(): Boolean = officialTurnipStatus().installed
    fun removeOfficialTurnip(): Boolean = false
    fun resolveEffectiveDriverDir(cfg: InstanceConfig): File? =
        if (cfg.driverProfile.isNotBlank()) driverProfileDir(cfg.driverProfile) else null
    fun allocateSparseInstance(
        name: String,
        distro: String,
        sizeGb: Int,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
        distroId: String = "",
        packageMirrorId: String = "",
        customMirrorUrl: String = "",
        sshEnabled: Boolean = false,
        guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    ): InstanceConfig
    fun prepareRestoreSlot(): Pair<Int, File>
    fun commitRestoredSlot(id: Int, manifest: BackupManifestDto): InstanceConfig
    fun discardRestoreSlot(id: Int)
    fun allocateCheckpointDelta(id: Int, sizeGb: Int = 2): File
    fun deleteCheckpointDelta(id: Int): Boolean
    fun deleteInstanceFiles(id: Int)

    fun listOciImages(): List<OciImageRecord>
    fun saveOrReplaceOciImage(record: OciImageRecord)
    fun deleteOciImage(id: String)
    fun listOciVolumes(): List<OciVolumeConfig>
    fun allocateNamedVolume(rawName: String, sizeGb: Int = 1): OciVolumeConfig
    fun updateNamedVolumeSizeGb(name: String, newSizeGb: Int)
    fun deleteNamedVolume(name: String)
    fun listOciContainers(): List<OciContainerConfig>
    fun allocateOciContainer(
        name: String,
        image: OciImageRecord,
        sizeGb: Int,
        networkMode: String,
        ports: List<OciPortConfig>,
        volumes: List<OciVolumeMountConfig>,
        overrideCmd: List<String> = emptyList(),
        overrideEntrypoint: List<String>? = null,
        customEnv: List<String>? = null,
        secretEnvKeys: List<String> = emptyList(),
        workingDir: String? = null,
        user: String? = null,
        memoryLimitMb: Int = 512,
        powerProfile: String = "server",
        restartPolicy: String = "no",
        podId: String? = null,
        serviceName: String? = null,
        healthcheck: OciHealthCheckConfig? = null,
    ): OciContainerConfig
    fun updateOciContainerConfig(updated: OciContainerConfig)
    fun setOciContainerManuallyStopped(id: Int, stopped: Boolean)
    fun deleteOciContainerFiles(id: Int)
    fun listOciPods(): List<OciPodRecord>
    fun saveOrReplaceOciPod(record: OciPodRecord)
    fun deleteOciPod(podId: String)
    fun removeMemberFromOciPods(memberId: Int)
    fun beginRecreateOciRootfs(id: Int, sizeGb: Int): Pair<File, File?>
    fun commitRecreateOciRootfs(bakFile: File?)
    fun rollbackRecreateOciRootfs(id: Int, bakFile: File?)
    fun listOciMirrors(): List<String>
    fun saveOciMirrors(rawMirrors: List<String>)

    fun downloadAndVerifyDistro(
        distroId: String,
        mirrorId: String = DistroMirrorCatalog.ID_OFFICIAL,
        onProgress: (ProgressEvent) -> Unit,
    ): Pair<DistroSpec, File>
    fun copySafTarballToCache(input: InputStream, nameHint: String): File
}

/**
 * Clean injectable contract for Hardware Keystore AES-256-GCM secret management.
 */
interface SecretVault {
    fun resolveContainerEnv(cfg: OciContainerConfig): List<String>
    fun getContainerSecrets(containerId: Int): Map<String, String>
    fun setContainerSecrets(containerId: Int, secrets: Map<String, String>)
    fun deleteContainerSecrets(containerId: Int)
    fun listRegistryCredentials(): List<RegistryCredSummary>
    fun getRegistryCredential(host: String, effectivePort: Int): Pair<String, String>?
    fun saveRegistryCredential(rawHost: String, username: String, password: String): String
    fun deleteRegistryCredential(hostPortKey: String)
    fun wipeKeystoreKey() {}
}

/**
 * Process-scoped AAudio bridge registry owned by [AegisAppContainer] so desktop sound survives
 * Activity/ViewModel recreation, App process restarts (`syncLiveBridgesOnReconnect`), and
 * headless `BOOT_COMPLETED` auto-start (`AegisForegroundService.runBootAutoStart`).
 */
class AudioBridgeRegistry(
    private val vault: VaultStore,
    private val tokenManager: KeystoreTokenManager,
) {
    private val audioHandles = ConcurrentHashMap<Int, Pair<Long, String>>() // instId -> (nativeHandle, token)

    @Synchronized
    fun ensureForInstance(instId: Int): String {
        audioHandles[instId]?.let { return it.second }
        return startForInstance(instId)
    }

    @Synchronized
    fun startForInstance(instId: Int): String {
        stopForInstance(instId)
        val sockPath = vault.audioSocketPath(instId)
        val token = TokenDeriver.deriveAudioToken(tokenManager.getOrCreateToken(), instId)
        val handle = NativeAudioBridge.nativeStartServer(sockPath, token)
        if (handle != 0L) {
            audioHandles[instId] = handle to token
        }
        return token
    }

    @Synchronized
    fun stopForInstance(instId: Int) {
        audioHandles.remove(instId)?.let { (handle, _) ->
            NativeAudioBridge.nativeStopServer(handle)
        }
    }

    @Synchronized
    fun stopAll() {
        audioHandles.keys.toList().forEach { runCatching { stopForInstance(it) } }
    }

    @Synchronized
    fun bytesPlayed(instId: Int): Long =
        audioHandles[instId]?.first?.let { NativeAudioBridge.nativeBytesPlayed(it) } ?: 0L
}

/**
 * Lightweight manual Dependency Injection container (zero Hilt/Dagger overhead).
 * Wires concrete runtime subsystems once per process and exposes testable interfaces.
 */
class AegisAppContainer(appContext: Context) {
    private val context: Context = appContext.applicationContext
    private val runtimeListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    /** Instance IDs currently running a long maintenance task (e.g. desktop install) exempt from screen-off freeze. */
    val activeMaintenanceIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    val vault: VaultManager = VaultManager(context)
    val turnipDownloader: TurnipRuntimeDownloader = TurnipRuntimeDownloader(
        driversRoot = vault.driversRoot,
        expectedArch = { vault.deviceArch() },
    )
    val tokenManager: KeystoreTokenManager = KeystoreTokenManager(context)
    val audioBridges: AudioBridgeRegistry = AudioBridgeRegistry(vault, tokenManager)
    val mirrorSpeedCache: MirrorSpeedCache = MirrorSpeedCache()
    val ociSecrets: OciSecretStore = OciSecretStore(vault)
    val dnsServer: AegisDnsServer = AegisDnsServer(context)
    val networkMonitor: AegisNetworkMonitor = AegisNetworkMonitor(context)
    val vpnProxy: AegisVpnProxy = AegisVpnProxy(context, tokenManager, vault)
    val netRelay: AegisNetRelay = AegisNetRelay(
        context = context,
        vault = vault,
        tokenManager = tokenManager,
        networkGenerationProvider = { networkMonitor.state.value.networkGeneration },
    )
    val daemon: DaemonClient = DaemonClient(
        context = context,
        vault = vault,
        tokenManager = tokenManager,
        liveDnsPortProvider = { dnsServer.boundPort },
        onReconnected = { client, _ -> syncLiveBridgesOnReconnect(client) },
    )

    init {
        networkMonitor.setOnChangeListener { snap ->
            if (daemon.isConnected) {
                runCatching {
                    daemon.updateHostNetworkState(
                        hasIpv6 = snap.hasIpv6,
                        networkGeneration = snap.networkGeneration,
                        systemHttpProxy = snap.systemHttpProxy,
                    )
                }
            }
        }
        networkMonitor.start()
    }

    val vaultStore: VaultStore get() = vault
    val secretVault: SecretVault get() = ociSecrets
    val daemonGateway: DaemonGateway get() = daemon

    fun createOciRegistryClient(): OciRegistryClient = OciRegistryClient(vaultStore, secretVault)

    private fun syncLiveBridgesOnReconnect(client: DaemonClient) {
        runCatching {
            val (relaySock, relayTok) = netRelay.start()
            client.updateNetRelay(relaySock, relayTok)
        }
        runCatching {
            val snap = networkMonitor.state.value
            client.updateHostNetworkState(
                hasIpv6 = snap.hasIpv6,
                networkGeneration = snap.networkGeneration,
                systemHttpProxy = snap.systemHttpProxy,
            )
        }
        runCatching {
            val vpnUp = vpnProxy.isAndroidVpnActive()
            val liveInstances = client.listInstances()
            // Keep AegisVpnProxy completely dormant when all running hosts/containers use Transparent mode!
            val needsFallbackProxy = liveInstances.any { inst ->
                inst.state != "Stopped" && !inst.transparentNetActive && (
                    (!inst.isOci && (vpnUp || Build.VERSION.SDK_INT >= 35)) ||
                        (inst.isOci && inst.ociNetworkMode == "isolated_net_ns") ||
                        (inst.isOci && vpnUp)
                    )
            }
            if (needsFallbackProxy && (vpnProxy.boundPort <= 0 || vpnProxy.unixBridgeEndpoint() == null)) {
                vpnProxy.start()
            }
            if (needsFallbackProxy) {
                vpnProxy.unixBridgeEndpoint()?.let { (sockPath, tok) ->
                    runCatching { client.updateVpnProxyBridge(sockPath, tok) }
                }
            }
            val proxyUrl = if (needsFallbackProxy) vpnProxy.httpProxyUrl().takeIf { it.isNotBlank() } else null
            for (inst in liveInstances) {
                if (!inst.isOci && inst.state != "Stopped") {
                    runCatching { audioBridges.ensureForInstance(inst.id) }
                }
                val urlForInst = when {
                    inst.transparentNetActive -> null
                    inst.isOci && inst.ociNetworkMode == "isolated_net_ns" -> proxyUrl
                    !inst.isOci && (vpnUp || Build.VERSION.SDK_INT >= 35) -> proxyUrl
                    inst.isOci && vpnUp -> proxyUrl
                    else -> null
                }
                runCatching { client.updateProxyUrl(inst.id, urlForInst) }
            }
        }
    }

    fun addRuntimeListener(listener: (stoppedAll: Boolean) -> Unit) {
        runtimeListeners.add(listener)
    }

    fun removeRuntimeListener(listener: (stoppedAll: Boolean) -> Unit) {
        runtimeListeners.remove(listener)
    }

    fun notifyRuntimeEvent(stoppedAll: Boolean) {
        for (l in runtimeListeners) {
            runCatching { l(stoppedAll) }
        }
    }

    fun onDeviceShutdown() {
        runCatching { networkMonitor.stop() }
        runCatching { audioBridges.stopAll() }
        runCatching { daemon.updateVpnProxyBridge(null, null) }
        runCatching { daemon.shutdownDaemon() }
        runCatching { dnsServer.stop() }
        runCatching { vpnProxy.stop() }
        runCatching { netRelay.stop() }
    }
}

/**
 * Process-wide runtime holder delegating cleanly to [AegisAppContainer] so
 * `AegisForegroundService`, `BootCompletedReceiver`, and `MainActivity` stay decoupled.
 */
object AegisRuntimeHolder {
    @Volatile
    private var instance: AegisAppContainer? = null

    @Synchronized
    fun init(context: Context): AegisAppContainer {
        instance?.let { return it }
        return AegisAppContainer(context.applicationContext).also { instance = it }
    }

    val container: AegisAppContainer
        get() = checkNotNull(instance) { "AegisRuntimeHolder.init(context) must be called first" }

    val vault: VaultManager get() = container.vault
    val tokenManager: KeystoreTokenManager get() = container.tokenManager
    val ociSecrets: OciSecretStore get() = container.ociSecrets
    val dnsServer: AegisDnsServer get() = container.dnsServer
    val networkMonitor: AegisNetworkMonitor get() = container.networkMonitor
    val vpnProxy: AegisVpnProxy get() = container.vpnProxy
    val netRelay: AegisNetRelay get() = container.netRelay
    val daemon: DaemonClient get() = container.daemon
    val activeMaintenanceIds: MutableSet<Int> get() = container.activeMaintenanceIds

    fun addRuntimeListener(listener: (stoppedAll: Boolean) -> Unit) = container.addRuntimeListener(listener)
    fun removeRuntimeListener(listener: (stoppedAll: Boolean) -> Unit) = container.removeRuntimeListener(listener)
    fun notifyRuntimeEvent(stoppedAll: Boolean) = container.notifyRuntimeEvent(stoppedAll)
    fun onDeviceShutdown() {
        instance?.onDeviceShutdown()
    }
}
