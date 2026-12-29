package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AegisAppContainer
import io.github.beingnoability.aegisbox.core.AegisForegroundService
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.GuestScripts
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.KeystoreTokenManager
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

/**
 * Owns desktop Linux instance lifecycle, verified multi-distro deployment, SAF tarball/exchange/
 * driver/.abox backup flows, OverlayFS checkpoints, per-instance policy toggles, on-device
 * isolation self-check, and ANR-free traceless uninstall preparation.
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
) {
    @Volatile
    private var activeDeployJob: Job? = null

    fun cancelDeploy() {
        activeDeployJob?.cancel(CancellationException("Deployment cancelled by user"))
    }

    fun deployDistro(
        distroId: String,
        name: String,
        sizeGb: Int = 32,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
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
                val (spec, tar) = runInterruptible(Dispatchers.IO) {
                    vault.downloadAndVerifyDistro(distroId) { event ->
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
                val cfg = vault.allocateSparseInstance(instName, spec.displayName, safeSizeGb, desktopProfile)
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
                val cfg = vault.allocateSparseInstance(name, "SAF Custom Rootfs", safeSizeGb, desktopProfile)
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
            daemon.startInstance(
                cfg = cfg,
                dnsPort = container.dnsServer.boundPort,
                audioToken = audioToken,
                driverOverlayDir = drvDir,
                sudoToken = sudoTok,
                proxyUrl = effectiveProxyUrlProvider(),
                ociCtlToken = ociCtlTok,
            )
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_running, cfg.name), busy = false) }
            refreshDaemonState()
            true
        } catch (e: Exception) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_start_failed, e.message.orEmpty()), busy = false) }
            false
        }
    }

    fun stopInstance(id: Int) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_instance_stopping, id)) }
            detachResourcesForInstance(id)
            try {
                daemon.stopInstance(id)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_stopped, id), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_stop_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteInstance(id: Int) {
        scope.launch(Dispatchers.IO) {
            detachResourcesForInstance(id)
            runCatching { daemon.stopInstance(id) }
            vault.deleteInstanceFiles(id)
            refreshDaemonState()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_instance_deleted, id), busy = false) }
        }
    }

    fun toggleFreeze(id: Int, isFrozen: Boolean) {
        scope.launch(Dispatchers.IO) {
            try {
                if (isFrozen) daemon.thawInstance(id) else daemon.freezeInstance(id)
                refreshDaemonState()
                val resId = if (isFrozen) R.string.msg_instance_resumed else R.string.msg_instance_paused
                stateFlow.update { it.withBanner(UiText.Res(resId, id), busy = false) }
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
                    } ?: throw IllegalStateException("Instance #$id image not found")
                    daemon.trimInstanceOffline(id, targetPath)
                }
                val banner = if (res.reclaimedBytes >= DiskStorageStats.MIB) {
                    UiText.Res(R.string.msg_trim_reclaimed, DiskStorageStats.formatBytes(res.reclaimedBytes))
                } else {
                    UiText.Res(R.string.msg_trim_already_compact)
                }
                stateFlow.update { it.withBanner(banner) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_trim_failed, e.message.orEmpty())) }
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

    /* ==================== OverlayFS Checkpoints & SAF Exchange / Backups / Drivers ==================== */

    fun createCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_checkpoint_creating, cfg.name)) }
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                val deltaGb = DiskStorageStats.recommendedDeltaSizeGb(
                    cfg.sizeGb,
                    stateFlow.value.hostStorage.safeMaxLinuxGb,
                )
                val deltaFile = vault.allocateCheckpointDelta(cfg.id, deltaGb)
                daemon.createCheckpoint(deltaFile.absolutePath, "ov_${cfg.id}")
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_checkpoint_created, cfg.name), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_checkpoint_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun rollbackCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_checkpoint_rolling_back, cfg.name)) }
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                vault.deleteCheckpointDelta(cfg.id)
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_checkpoint_rolled_back, cfg.name), busy = false)
                        .copy(commitNeedsBaseExpandIds = it.commitNeedsBaseExpandIds - cfg.id)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_checkpoint_rollback_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun commitCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_checkpoint_committing)) }
            try {
                detachResourcesForInstance(cfg.id)
                daemon.commitCheckpoint(cfg.id, cfg.imagePath, cfg.deltaImagePath)
                vault.deleteCheckpointDelta(cfg.id)
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_checkpoint_committed), busy = false)
                        .copy(commitNeedsBaseExpandIds = it.commitNeedsBaseExpandIds - cfg.id)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                val raw = e.message.orEmpty()
                val needsBaseExpand = raw.contains("insufficient free space", ignoreCase = true)
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_checkpoint_commit_failed, raw), busy = false)
                        .copy(
                            commitNeedsBaseExpandIds = if (needsBaseExpand) {
                                it.commitNeedsBaseExpandIds + cfg.id
                            } else {
                                it.commitNeedsBaseExpandIds
                            }
                        )
                }
            }
        }
    }

    fun sendSafFileToExchange(instId: Int, uri: Uri) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_exchange_copying)) }
            try {
                val cr = app.contentResolver
                val displayName = resolveSafDisplayName(uri, "shared_${System.currentTimeMillis()}.bin")
                val inp = cr.openInputStream(uri) ?: throw IllegalStateException("Cannot open SAF URI")
                val staged = vault.copySafTarballToCache(inp, "xchg_$displayName")
                try {
                    val msg = daemon.copyExchangeFile(instId, staged.absolutePath, displayName)
                    stateFlow.update { it.withBanner(UiText.Res(R.string.msg_exchange_copied, msg), busy = false) }
                } finally {
                    staged.delete()
                }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_exchange_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun exportBackupViaSaf(cfg: InstanceConfig, safUri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        if (cfg.hasCheckpoint) {
            runCatching { DocumentsContract.deleteDocument(app.contentResolver, safUri) }
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_need_commit, cfg.name), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_preparing, cfg.name)) }
            val cr = app.contentResolver
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                val os = cr.openOutputStream(safUri, "w") ?: throw IllegalStateException("Cannot open SAF output stream")
                val manifest = os.use { out ->
                    daemon.exportBackupToStream(cfg, out) { bytes ->
                        val mb = bytes / (1024.0 * 1024.0)
                        stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_exporting, cfg.name, mb)) }
                    }
                }
                val sha = manifest.rootfsSha256.take(12)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_exported, cfg.name, sha), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(cr, safUri) }
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_export_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun importBackupViaSaf(safUri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_opening)) }
            val (slotId, imgFile) = vault.prepareRestoreSlot()
            try {
                val inp = app.contentResolver.openInputStream(safUri)
                    ?: throw IllegalStateException("Cannot open selected .abox SAF URI")
                val manifest = inp.use { stream ->
                    daemon.importBackupFromStream(imgFile.absolutePath, stream) { bytes ->
                        val mb = bytes / (1024.0 * 1024.0)
                        stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_restoring, mb)) }
                    }
                }
                val cfg = vault.commitRestoredSlot(slotId, manifest)
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_backup_restored, cfg.name, cfg.distro), busy = false)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                vault.discardRestoreSlot(slotId)
                refreshConfigs()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_restore_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun getSudoTokenExportCommand(instId: Int): String =
        "export AEGIS_SUDO_TOKEN=${TokenDeriver.deriveSudoToken(tokenManager.getOrCreateToken(), instId)}"

    fun copySudoTokenToClipboard(context: Context, instId: Int) {
        val exportCmd = getSudoTokenExportCommand(instId)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("AegisBox Sudo Token", exportCmd).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        stateFlow.update { it.withBanner(UiText.Res(R.string.msg_sudo_token_copied, instId)) }
    }

    fun importDriverOverlayViaSaf(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_driver_importing)) }
            try {
                val displayName = resolveSafDisplayName(uri, "turnip_driver_${System.currentTimeMillis()}.so")
                val inp = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open driver SAF URI")
                val profile = vault.importDriverProfile(displayName, inp)
                refreshConfigs()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_driver_imported, profile), busy = false) }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_driver_import_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteDriverProfile(profile: String) {
        vault.deleteDriverProfile(profile)
        refreshConfigs()
        stateFlow.update { it.withBanner(UiText.Res(R.string.msg_driver_removed, profile)) }
    }

    fun runIsolationSelfCheck(instId: Int) {
        scope.launch(Dispatchers.IO) {
            val sb = StringBuilder()
            sb.appendLine("=== AegisBox On-Device Security & Subsystem Self-Check (#$instId) ===")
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

    fun prepareTracelessUninstall(onReady: (Intent) -> Unit) {
        stateFlow.update { it.withBusy(UiText.Res(R.string.msg_uninstall_cleaning)) }
        scope.launch(Dispatchers.IO) {
            runCatching { daemon.shutdownDaemon() }
            runCatching { terminalController.closeAllPtys() }
            runCatching { desktopController.detachDesktopSurfaceSync() }
            withContext(Dispatchers.Main) { desktopController.stopWatchingExternalDisplays() }
            desktopController.stopAllAudioBridges()
            runCatching { container.vpnProxy.stop() }
            runCatching { container.netRelay.stop() }
            runCatching { container.dnsServer.stop() }
            AegisForegroundService.stop(app)
            vault.wipeAllVaultData()

            val delIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            withContext(Dispatchers.Main) {
                stateFlow.update { it.copy(busy = false, daemonConnected = false) }
                onReady(delIntent)
            }
        }
    }

    private fun detachResourcesForInstance(id: Int) {
        if (terminalController.hasOpenSession(id)) terminalController.closePty(id)
        if (desktopController.desktopState.value.desktopInstanceId == id) desktopController.detachDesktopSurfaceSync()
        desktopController.stopAudioBridgeForInstance(id)
    }

    private fun resolveSafDisplayName(uri: Uri, fallback: String): String {
        var displayName = fallback
        app.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) {
                val n = c.getString(idx)
                if (!n.isNullOrBlank()) displayName = n
            }
        }
        return displayName
    }
}
