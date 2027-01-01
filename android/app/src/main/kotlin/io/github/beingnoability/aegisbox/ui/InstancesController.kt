package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AegisAppContainer
import io.github.beingnoability.aegisbox.core.AegisForegroundService
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DistroLocaleScripts
import io.github.beingnoability.aegisbox.core.DistroMirrorApplier
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.ExecStreamHandle
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.GuestScripts
import io.github.beingnoability.aegisbox.core.HostTimezoneHelper
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.KeystoreTokenManager
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.SharedExchangeItem
import io.github.beingnoability.aegisbox.core.SshKeyTools
import io.github.beingnoability.aegisbox.core.TokenDeriver
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns desktop Linux instance lifecycle, verified multi-distro deployment, per-instance policy
 * toggles, on-device isolation self-check, and ANR-free traceless uninstall preparation.
 * Checkpoints, bidirectional `~/Exchange` SAF I/O, `.abox` backups, and GPU driver imports
 * are delegated to [InstanceExchangeController].
 */
class InstancesController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val container: AegisAppContainer,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val tokenManager: KeystoreTokenManager,
    private val desktopController: DesktopSessionController,
    private val terminalController: TerminalSessionController,
    private val effectiveProxyUrlProvider: () -> String?,
    private val refreshConfigs: () -> Unit,
    private val refreshDaemonState: () -> Unit,
    private val onInstanceStarted: (InstanceConfig) -> Unit = {},
    private val onInstanceStopped: (Int) -> Unit = {},
    private val wipeEpoch: AtomicLong = AtomicLong(0L),
    private val onCancelActiveOperations: () -> Unit = {},
    private val onResetSubControllers: () -> Unit = {},
) {
    @Volatile
    private var activeDeployJob: Job? = null

    private val exchangeController = InstanceExchangeController(
        app = app,
        scope = scope,
        stateFlow = stateFlow,
        daemon = daemon,
        vault = vault,
        detachResourcesForInstance = ::detachResourcesForInstance,
        resolveHostName = ::resolveHostName,
        refreshConfigs = refreshConfigs,
        refreshDaemonState = refreshDaemonState,
    )

    private fun resolveHostName(id: Int): String =
        stateFlow.value.configs.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }
            ?: stateFlow.value.liveStatuses[id]?.name?.takeIf { it.isNotBlank() }
            ?: vault.listConfigs().firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }
            ?: "linux-$id"

    fun cancelDeploy() {
        activeDeployJob?.cancel(CancellationException("Deployment cancelled by user"))
    }

    fun deployDistro(
        distroId: String,
        name: String,
        sizeGb: Int = 32,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
        packageMirrorId: String = "",
        customMirrorUrl: String = "",
        sshEnabled: Boolean = false,
        guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    ) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        if (activeDeployJob?.isActive == true) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_deploy_in_progress)) }
            return
        }
        activeDeployJob = scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.withBusy(UiText.Res(R.string.msg_deploy_preparing, distroId), progress = 0.02f, canCancel = true)
            }
            var createdId: Int? = null
            try {
                val globalMirrorId = vault.getVaultSettings().defaultDistroMirrorId
                val downloadMirrorId = when (val m = packageMirrorId.trim().lowercase()) {
                    "", DistroMirrorCatalog.ID_CUSTOM -> globalMirrorId
                    else -> m
                }
                val (spec, tar) = runInterruptible(Dispatchers.IO) {
                    vault.downloadAndVerifyDistro(distroId, downloadMirrorId) { event ->
                        stateFlow.update { cur ->
                            val (label, frac) = UiMessageMapper.mapProgress(event, cur.busyProgress)
                            cur.withBusy(label = label, progress = frac, canCancel = true)
                        }
                    }
                }
                val instName = name.trim().ifBlank { spec.defaultInstanceName }
                val safeCap = stateFlow.value.hostStorage.safeMaxLinuxGb.coerceAtLeast(DiskStorageStats.LINUX_MIN_GB)
                val safeSizeGb = sizeGb.coerceIn(DiskStorageStats.LINUX_MIN_GB, safeCap)
                stateFlow.update {
                    it.withBusy(UiText.Res(R.string.msg_deploy_allocating, safeSizeGb, instName), progress = 0.84f)
                }
                val cfg = vault.allocateSparseInstance(
                    name = instName,
                    distro = spec.displayName,
                    sizeGb = safeSizeGb,
                    desktopProfile = desktopProfile,
                    distroId = spec.id,
                    packageMirrorId = packageMirrorId,
                    customMirrorUrl = customMirrorUrl,
                    sshEnabled = sshEnabled,
                    guestLocale = DistroLocaleScripts.normalizeLocale(guestLocale),
                )
                createdId = cfg.id
                stateFlow.update {
                    it.withBusy(UiText.Res(R.string.msg_deploy_formatting, cfg.name), progress = 0.90f)
                }
                daemon.formatExt4(cfg.imagePath, cfg.name)
                stateFlow.update {
                    it.withBusy(UiText.Res(R.string.msg_deploy_extracting, spec.displayName), progress = 0.95f)
                }
                daemon.extractRootfs(cfg.imagePath, tar.absolutePath, cfg.id, "aegis")
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_deploy_ready, cfg.name, spec.displayName), busy = false)
                }
                refreshDaemonState()
            } catch (e: Throwable) {
                if (e is Error && e !is AssertionError) throw e
                createdId?.let { runCatching { vault.deleteInstanceFiles(it) } }
                refreshConfigs()
                val msg = if (e is CancellationException || e is InterruptedIOException) {
                    UiText.Res(R.string.msg_deploy_cancelled)
                } else {
                    UiText.Res(R.string.msg_deploy_failed, e.message.orEmpty())
                }
                stateFlow.update { it.withBanner(msg, busy = false) }
            } finally {
                activeDeployJob = null
            }
        }
    }

    fun importSafTarball(
        uri: Uri,
        name: String = "custom-linux",
        sizeGb: Int = 32,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
        guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    ) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_saf_importing)) }
            var tarFile: File? = null
            var createdId: Int? = null
            try {
                val inp = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open selected SAF URI")
                tarFile = vault.copySafTarballToCache(inp, "saf_${System.currentTimeMillis()}.tar.gz")
                val safeCap = stateFlow.value.hostStorage.safeMaxLinuxGb.coerceAtLeast(DiskStorageStats.LINUX_MIN_GB)
                val safeSizeGb = sizeGb.coerceIn(DiskStorageStats.LINUX_MIN_GB, safeCap)
                val cfg = vault.allocateSparseInstance(
                    name = name,
                    distro = "SAF Custom Rootfs",
                    sizeGb = safeSizeGb,
                    desktopProfile = desktopProfile,
                    guestLocale = DistroLocaleScripts.normalizeLocale(guestLocale),
                )
                createdId = cfg.id
                stateFlow.update { it.withBusy(UiText.Res(R.string.msg_deploy_formatting, cfg.name)) }
                daemon.formatExt4(cfg.imagePath, cfg.name)
                stateFlow.update { it.withBusy(UiText.Res(R.string.msg_deploy_extracting, cfg.name)) }
                daemon.extractRootfs(cfg.imagePath, tarFile.absolutePath, cfg.id, "aegis")
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_saf_imported, cfg.name), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                createdId?.let { runCatching { vault.deleteInstanceFiles(it) } }
                refreshConfigs()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_saf_import_failed, e.message.orEmpty()), busy = false) }
            } finally {
                runCatching { tarFile?.delete() }
            }
        }
    }

    fun startInstance(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) { startInstanceSync(cfg) }
    }

    suspend fun startInstanceSync(cfg: InstanceConfig): Boolean = withContext(Dispatchers.IO) {
        stateFlow.update { it.withBusy(UiText.Res(R.string.msg_instance_starting, cfg.name)) }
        try {
            val audioToken = desktopController.startAudioBridgeForInstance(cfg.id)
            val drvDir = vault.driverProfileDir(cfg.driverProfile)?.absolutePath
            val master = tokenManager.getOrCreateToken()
            val sudoTok = if (cfg.sudoPolicy == "require_token") TokenDeriver.deriveSudoToken(master, cfg.id) else null
            val ociCtlTok = if (cfg.enableOciCtl) TokenDeriver.deriveOciCtlToken(master, cfg.id) else null
            val (tzId, tzPosix) = HostTimezoneHelper.currentTimezonePair()
            val isTransparent = !cfg.networkMode.equals("host_shared", ignoreCase = true)
            val normalizedCfg = cfg.copy(networkMode = if (isTransparent) "transparent" else "host_shared")
            val relayPair = if (isTransparent) {
                runCatching { container.netRelay.start() }.getOrNull().also { pair ->
                    if (pair != null) stateFlow.update { it.copy(netRelayActive = true) }
                }
            } else {
                null
            }
            val publishedPorts = if (isTransparent && normalizedCfg.ssh.enabled) {
                val effPort = SshKeyTools.resolveEffectivePort(normalizedCfg.id, normalizedCfg.ssh.port)
                listOf(
                    OciPortConfig(
                        hostPort = effPort,
                        containerPort = effPort,
                        protocol = "tcp",
                        bindLan = normalizedCfg.ssh.bindLan,
                    ),
                )
            } else {
                emptyList()
            }
            val hasTproxy = stateFlow.value.probeJson?.optBoolean("has_netns_tproxy", true) ?: true
            val proxyUrl = if (isTransparent && hasTproxy) {
                container.networkMonitor.state.value.systemHttpProxy
            } else {
                val url = effectiveProxyUrlProvider()
                container.vpnProxy.unixBridgeEndpoint()?.let { (sockPath, tok) ->
                    runCatching { daemon.updateVpnProxyBridge(sockPath, tok) }
                }
                url
            }
            daemon.startInstance(
                cfg = normalizedCfg,
                dnsPort = container.dnsServer.boundPort,
                audioToken = audioToken,
                driverOverlayDir = drvDir,
                sudoToken = sudoTok,
                proxyUrl = proxyUrl,
                ociCtlToken = ociCtlTok,
                timezone = tzId,
                tzPosix = tzPosix,
                netRelaySockPath = relayPair?.first,
                netRelayToken = relayPair?.second,
                publishedPorts = publishedPorts,
            )
            val fresh = runCatching { vault.listConfigs().firstOrNull { it.id == cfg.id } }.getOrNull() ?: cfg
            runCatching {
                DistroMirrorApplier.syncInstanceMirrorIfNeeded(daemon, vault, fresh)
            }
            runCatching { onInstanceStarted(fresh) }
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_running, cfg.name), busy = false) }
            refreshDaemonState()
            true
        } catch (e: Exception) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_start_failed, e.message.orEmpty()), busy = false) }
            false
        }
    }

    fun stopInstance(id: Int) {
        val hostName = resolveHostName(id)
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_instance_stopping, hostName)) }
            detachResourcesForInstance(id)
            try {
                daemon.stopInstance(id)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_stopped, hostName), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_stop_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteInstance(id: Int) {
        val hostName = resolveHostName(id)
        scope.launch(Dispatchers.IO) {
            detachResourcesForInstance(id)
            runCatching { daemon.stopInstance(id) }
            vault.deleteInstanceFiles(id)
            refreshDaemonState()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_deleted, hostName), busy = false) }
        }
    }

    fun toggleFreeze(id: Int, isFrozen: Boolean) {
        val hostName = resolveHostName(id)
        scope.launch(Dispatchers.IO) {
            try {
                if (isFrozen) {
                    daemon.thawInstance(id)
                    runCatching {
                        vault.listConfigs().firstOrNull { it.id == id }?.let { fresh ->
                            DistroMirrorApplier.syncInstanceMirrorIfNeeded(daemon, vault, fresh)
                        }
                    }
                } else {
                    daemon.freezeInstance(id)
                }
                refreshDaemonState()
                val resId = if (isFrozen) R.string.msg_instance_resumed else R.string.msg_instance_paused
                stateFlow.update { it.withBanner(UiText.Res(resId, hostName), busy = false) }
            } catch (e: Exception) {
                val raw = e.message.orEmpty()
                val msg = if (raw.contains("STORAGE_GUARD_LOW_SPACE") || raw.contains("low space guard")) {
                    UiText.Res(R.string.msg_storage_guard_resume_blocked)
                } else {
                    UiText.Res(R.string.msg_instance_freeze_failed, raw)
                }
                stateFlow.update { it.withBanner(msg, busy = false) }
            }
        }
    }

    fun trimInstance(id: Int) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        val hostName = resolveHostName(id)
        scope.launch(Dispatchers.IO) {
            try {
                val live = stateFlow.value.liveStatuses[id]
                val running = live != null && live.state != "Stopped"
                val res = if (running) {
                    daemon.trimInstance(id)
                } else {
                    val cfg = vault.listConfigs().firstOrNull { it.id == id }
                    val targetPath = when {
                        cfg != null && cfg.hasCheckpoint -> cfg.deltaImagePath
                        cfg != null -> cfg.imagePath
                        else -> vault.listOciContainers().firstOrNull { it.id == id }?.imagePath
                    } ?: throw IllegalStateException("Image for '$hostName' not found")
                    daemon.trimInstanceOffline(id, targetPath)
                }
                val banner = if (res.reclaimedBytes >= DiskStorageStats.MIB) {
                    UiText.Res(R.string.msg_trim_reclaimed, DiskStorageStats.formatBytes(res.reclaimedBytes))
                } else {
                    UiText.Res(R.string.msg_trim_already_compact)
                }
                stateFlow.update { it.withBanner(banner, busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_trim_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun resizeInstanceDisk(cfg: InstanceConfig, newSizeGb: Int) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.withBusy(UiText.Res(R.string.msg_resize_running, cfg.name, newSizeGb), progress = 0.35f)
            }
            try {
                val res = daemon.resizeInstanceRootfs(cfg.id, cfg.imagePath, newSizeGb)
                vault.updateInstanceSizeGb(cfg.id, newSizeGb)
                stateFlow.update { cur ->
                    cur.withBanner(
                        UiText.Res(
                            R.string.msg_resize_done,
                            cfg.name,
                            newSizeGb,
                            DiskStorageStats.formatBytes(res.allocatedBytes),
                        ),
                        busy = false,
                    ).copy(commitNeedsBaseExpandIds = cur.commitNeedsBaseExpandIds - cfg.id)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_resize_failed, e.message.orEmpty()), busy = false)
                }
            }
        }
    }

    fun setInstanceGpuMode(cfg: InstanceConfig, mode: String) {
        if (mode !in setOf("auto", "track2_virgl_venus", "track1_adreno_turnip", "track3_software")) return
        vault.updateInstanceGpu(cfg.id, mode, cfg.driverProfile)
        refreshConfigs()
        stateFlow.update {
            it.withBanner(UiText.Res(R.string.msg_gpu_mode_set, cfg.name, UiMessageMapper.gpuModeLabel(mode)))
        }
    }

    fun setInstanceDriverProfile(cfg: InstanceConfig, profile: String) {
        vault.updateInstanceGpu(cfg.id, cfg.gpuMode, profile)
        refreshConfigs()
        val label: Any = if (profile.isBlank()) UiText.Res(R.string.detail_driver_default) else profile
        stateFlow.update { it.withBanner(UiText.Res(R.string.msg_driver_set, cfg.name, label)) }
    }

    fun setInstanceSudoPolicy(cfg: InstanceConfig, policy: String) {
        if (policy !in setOf("passwordless", "require_token", "disabled")) return
        vault.updateInstanceSudoPolicy(cfg.id, policy)
        refreshConfigs()
        stateFlow.update {
            it.withBanner(UiText.Res(R.string.msg_sudo_policy_set, cfg.name, UiMessageMapper.sudoPolicyLabel(policy)))
        }
    }

    fun setInstancePowerProfile(cfg: InstanceConfig, profile: String) {
        if (profile !in setOf("balanced", "performance", "server")) return
        vault.updateInstancePowerProfile(cfg.id, profile)
        refreshConfigs()
        scope.launch(Dispatchers.IO) {
            if (stateFlow.value.liveStatuses.containsKey(cfg.id) && daemon.isConnected) {
                runCatching { daemon.setPowerProfile(cfg.id, profile) }
                refreshDaemonState()
            }
            stateFlow.update {
                it.withBanner(UiText.Res(R.string.msg_power_profile_set, cfg.name, UiMessageMapper.powerProfileLabel(profile)))
            }
        }
    }

    fun updateInstanceNetworkMode(id: Int, mode: String) {
        val safeMode = if (mode.equals("host_shared", ignoreCase = true)) "host_shared" else "transparent"
        val existing = vault.listConfigs().firstOrNull { it.id == id } ?: return
        if (existing.networkMode.equals(safeMode, ignoreCase = true)) return
        val updated = vault.updateInstanceNetworkMode(id, safeMode) ?: existing.copy(networkMode = safeMode)
        refreshConfigs()
        val live = stateFlow.value.liveStatuses[id]
        val running = live != null && !live.state.equals("Stopped", ignoreCase = true)
        val label = UiText.Res(
            if (safeMode == "host_shared") R.string.detail_network_mode_host_shared
            else R.string.detail_network_mode_transparent,
        )
        val resId = if (running) R.string.msg_network_mode_set_restart else R.string.msg_network_mode_set
        stateFlow.update { it.withBanner(UiText.Res(resId, updated.name, label)) }
    }

    fun setInstanceGuestLocale(cfg: InstanceConfig, locale: String) {
        val normalized = DistroLocaleScripts.normalizeLocale(locale)
        if (DistroLocaleScripts.normalizeLocale(cfg.guestLocale) == normalized) return
        if (cfg.id in container.activeMaintenanceIds) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_guest_locale_busy, cfg.name)) }
            return
        }
        vault.updateInstanceGuestLocale(cfg.id, normalized)
        refreshConfigs()
        scope.launch(Dispatchers.IO) {
            val live = stateFlow.value.liveStatuses[cfg.id]
            val running = live != null && live.state.equals("Running", ignoreCase = true)
            if (daemon.isConnected && running) {
                runCatching { daemon.updateInstanceLocale(cfg.id, normalized) }
            }
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_guest_locale_updated)) }
        }
    }

    fun applyInstanceLocalePackages(cfg: InstanceConfig) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        val live = stateFlow.value.liveStatuses[cfg.id]
        if (live == null || !live.state.equals("Running", ignoreCase = true)) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.guest_locale_start_first_hint)) }
            return
        }
        val resolvedDistroId = DistroMirrorCatalog.resolveDistroId(cfg.distroId, cfg.distro)
        if (resolvedDistroId == null || !DistroLocaleScripts.isFirstPartyLocaleSupported(resolvedDistroId)) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_guest_locale_unsupported_distro)) }
            return
        }
        if (!container.activeMaintenanceIds.add(cfg.id)) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_guest_locale_busy, cfg.name)) }
            return
        }
        stateFlow.update { it.copy(localeApplyingInstanceIds = it.localeApplyingInstanceIds + cfg.id) }
        scope.launch(Dispatchers.IO) {
            var handle: ExecStreamHandle? = null
            try {
                val fresh = runCatching { vault.listConfigs().firstOrNull { it.id == cfg.id } }.getOrNull() ?: cfg
                runCatching { DistroMirrorApplier.syncInstanceMirrorIfNeeded(daemon, vault, fresh) }
                val targetLocale = DistroLocaleScripts.normalizeLocale(fresh.guestLocale)
                val probedProfiles = desktopController.desktopState.value.installedDesktopProfilesByInstance[fresh.id]
                val includeDesktopLang = probedProfiles == null || probedProfiles.isNotEmpty()
                val script = DistroLocaleScripts.applyLocaleScript(
                    locale = targetLocale,
                    includeDesktopLang = includeDesktopLang,
                    desktopProfileId = fresh.desktopProfile,
                )
                var sawOk = false
                var sawUnsupported = false
                var lastLine = ""
                handle = daemon.openExecStream(
                    id = fresh.id,
                    laneB = true,
                    argv = listOf("/bin/sh", "-c", script),
                    cwd = "/",
                    exclusive = true,
                    onLine = { rawLine, _ ->
                        val cleaned = rawLine.trim()
                        if (cleaned.isEmpty()) return@openExecStream
                        when {
                            cleaned.startsWith(DistroLocaleScripts.SENTINEL_OK_PREFIX) -> sawOk = true
                            cleaned.contains(DistroLocaleScripts.SENTINEL_UNSUPPORTED) -> sawUnsupported = true
                            else -> lastLine = cleaned
                        }
                    },
                )
                val exitCode = runInterruptible(Dispatchers.IO) { handle.awaitExit(600_000L) }
                when {
                    sawUnsupported -> {
                        stateFlow.update { it.withBanner(UiText.Res(R.string.msg_guest_locale_unsupported_distro)) }
                    }
                    exitCode == 0 && sawOk -> {
                        runCatching { daemon.updateInstanceLocale(fresh.id, targetLocale) }
                        runCatching { daemon.trimInstance(fresh.id) }
                        stateFlow.update {
                            it.withBanner(UiText.Res(R.string.msg_guest_locale_packages_applied, fresh.name))
                        }
                    }
                    else -> {
                        val detail = lastLine.take(140).ifBlank { "exit $exitCode" }
                        stateFlow.update {
                            it.withBanner(UiText.Res(R.string.msg_guest_locale_packages_failed, detail))
                        }
                    }
                }
            } catch (e: CancellationException) {
                runCatching { handle?.cancel() }
                throw e
            } catch (e: Exception) {
                val raw = e.message.orEmpty()
                val msg = if (raw.contains("TASK_BUSY")) {
                    UiText.Res(R.string.msg_guest_locale_busy, cfg.name)
                } else {
                    UiText.Res(R.string.msg_guest_locale_packages_failed, raw.take(140).ifBlank { "unexpected error" })
                }
                stateFlow.update { it.withBanner(msg) }
            } finally {
                runCatching { handle?.close() }
                container.activeMaintenanceIds.remove(cfg.id)
                stateFlow.update { it.copy(localeApplyingInstanceIds = it.localeApplyingInstanceIds - cfg.id) }
            }
        }
    }

    fun toggleInstanceAutoStart(cfg: InstanceConfig) {
        val next = !cfg.autoStart
        vault.updateInstanceAutoStart(cfg.id, next)
        refreshConfigs()
        val resId = when {
            next && !stateFlow.value.bootAutoStartEnabled -> R.string.msg_autostart_enabled_hint
            next -> R.string.msg_autostart_enabled
            else -> R.string.msg_autostart_disabled
        }
        stateFlow.update { it.withBanner(UiText.Res(resId, cfg.name)) }
    }

    fun toggleInstanceOciCtl(cfg: InstanceConfig) {
        val next = !cfg.enableOciCtl
        vault.updateInstanceOciCtl(cfg.id, next)
        refreshConfigs()
        val resId = if (next) R.string.msg_ocictl_enabled else R.string.msg_ocictl_disabled
        stateFlow.update { it.withBanner(UiText.Res(resId, cfg.name)) }
    }

    fun updateInstanceClipboardSync(
        id: Int,
        enabled: Boolean,
        onApplied: (Int, Boolean) -> Unit = { _, _ -> },
    ) {
        scope.launch(Dispatchers.IO) {
            val updated = vault.updateInstanceClipboardSync(id, enabled) ?: return@launch
            onApplied(id, enabled)
            refreshConfigs()
            val resId = if (enabled) R.string.msg_clipboard_sync_enabled else R.string.msg_clipboard_sync_disabled
            stateFlow.update { it.withBanner(UiText.Res(resId, updated.name)) }
        }
    }

    fun setScreenOffFreezeDelay(sec: Int) {
        vault.setScreenOffFreezeDelaySec(sec)
        refreshConfigs()
        val msg = if (sec == 0) UiText.Res(R.string.msg_freeze_delay_off) else UiText.Res(R.string.msg_freeze_delay_set, sec)
        stateFlow.update { it.withBanner(msg) }
    }

    fun setThemeMode(mode: AegisThemeMode) {
        vault.setThemeMode(mode.wireValue)
        stateFlow.update { it.copy(themeMode = mode) }
    }

    fun toggleBootAutoStartGlobal() {
        val next = !vault.isBootAutoStartGlobalEnabled()
        if (next && vault.isBootCircuitBreakerTripped()) vault.resetBootCircuitBreaker()
        vault.setBootAutoStartGlobalEnabled(next)
        refreshConfigs()
        val resId = if (next) R.string.msg_boot_autostart_on else R.string.msg_boot_autostart_off
        stateFlow.update { it.withBanner(UiText.Res(resId)) }
    }

    fun resetBootCircuitBreaker() {
        vault.resetBootCircuitBreaker()
        refreshConfigs()
        stateFlow.update { it.withBanner(UiText.Res(R.string.msg_boot_breaker_reset)) }
    }

    // Delegated Checkpoint, Exchange, Backup & Driver operations
    fun createCheckpoint(cfg: InstanceConfig) = exchangeController.createCheckpoint(cfg)
    fun rollbackCheckpoint(cfg: InstanceConfig) = exchangeController.rollbackCheckpoint(cfg)
    fun commitCheckpoint(cfg: InstanceConfig) = exchangeController.commitCheckpoint(cfg)
    fun sendSafFileToExchange(instId: Int, uri: Uri) = exchangeController.sendSafFileToExchange(instId, uri)
    fun sendSafFilesToExchange(instId: Int, items: List<SharedExchangeItem>) =
        exchangeController.sendSafFilesToExchange(instId, items)
    fun listExchangeFiles(id: Int, onResult: ((Result<List<ExchangeFileEntry>>) -> Unit)? = null) =
        exchangeController.listExchangeFiles(id, onResult)
    fun exportExchangeFileToUri(id: Int, guestFilename: String, uri: Uri) =
        exchangeController.exportExchangeFileToUri(id, guestFilename, uri)
    fun exportBackupViaSaf(cfg: InstanceConfig, safUri: Uri) = exchangeController.exportBackupViaSaf(cfg, safUri)
    fun importBackupViaSaf(safUri: Uri) = exchangeController.importBackupViaSaf(safUri)
    fun importDriverOverlayViaSaf(uri: Uri) = exchangeController.importDriverOverlayViaSaf(uri)
    fun deleteDriverProfile(profile: String) = exchangeController.deleteDriverProfile(profile)

    fun getSudoTokenExportCommand(instId: Int): String =
        "export AEGIS_SUDO_TOKEN=${TokenDeriver.deriveSudoToken(tokenManager.getOrCreateToken(), instId)}"

    fun copySudoTokenToClipboard(context: Context, instId: Int) {
        val hostName = resolveHostName(instId)
        val exportCmd = getSudoTokenExportCommand(instId)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("AegisBox Sudo Token", exportCmd).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        stateFlow.update { it.withBanner(UiText.Res(R.string.msg_sudo_token_copied, hostName)) }
    }

    fun runIsolationSelfCheck(instId: Int) {
        val hostName = resolveHostName(instId)
        scope.launch(Dispatchers.IO) {
            val sb = StringBuilder()
            sb.appendLine("=== AegisBox On-Device Security & Subsystem Self-Check ($hostName) ===")
            for (spec in GuestScripts.isolationSelfCheckSpecs()) {
                try {
                    val r = daemon.execCommand(instId, spec.laneB, listOf("/bin/sh", "-c", spec.command))
                    val out = (r.stdout + r.stderr).trim().take(160)
                    sb.appendLine("[${spec.title}] rc=${r.exitCode} | $out")
                } catch (e: Exception) {
                    sb.appendLine("[${spec.title}] ERR: ${e.message}")
                }
            }
            stateFlow.update { it.copy(selfTestLog = sb.toString()) }
        }
    }

    private val uninstallCoordinator = TracelessUninstallCoordinator(
        packageName = app.packageName,
        scope = scope,
        stateFlow = stateFlow,
        wipeEpoch = wipeEpoch,
        daemon = daemon,
        vault = vault,
        secretVault = container.secretVault,
        onCancelActiveOperations = {
            cancelDeploy()
            container.activeMaintenanceIds.clear()
            onCancelActiveOperations()
        },
        onStopLocalRuntime = {
            runCatching { terminalController.closeAllPtys() }
            runCatching { desktopController.detachDesktopSurfaceSync() }
            withContext(Dispatchers.Main) { desktopController.stopWatchingExternalDisplays() }
            desktopController.stopAllAudioBridges()
            runCatching { container.vpnProxy.stop() }
            runCatching { container.netRelay.stop() }
            runCatching { container.dnsServer.stop() }
            AegisForegroundService.stop(app)
        },
        onWipeControlToken = { tokenManager.wipeTokenAndKey() },
        onResetSubControllers = {
            desktopController.resetAfterWipe()
            onResetSubControllers()
            refreshConfigs()
        },
    )

    fun prepareTracelessUninstall(onReady: (TracelessUninstallPayload) -> Unit) =
        uninstallCoordinator.prepareTracelessUninstall(onReady)

    private fun detachResourcesForInstance(id: Int) {
        if (terminalController.hasOpenSession(id)) terminalController.closePty(id)
        if (desktopController.desktopState.value.desktopInstanceId == id) desktopController.detachDesktopSurfaceSync()
        desktopController.stopAudioBridgeForInstance(id)
        runCatching { onInstanceStopped(id) }
    }
}
