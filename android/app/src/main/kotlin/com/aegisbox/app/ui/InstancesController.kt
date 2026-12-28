package com.aegisbox.app.ui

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
import com.aegisbox.app.core.AegisAppContainer
import com.aegisbox.app.core.AegisForegroundService
import com.aegisbox.app.core.DaemonGateway
import com.aegisbox.app.core.GuestScripts
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.KeystoreTokenManager
import com.aegisbox.app.core.TokenDeriver
import com.aegisbox.app.core.VaultStore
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
import java.util.Locale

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
    companion object {
        private val PCT_REGEX = Regex("""(\d{1,3})%""")
    }

    @Volatile
    private var activeDeployJob: Job? = null

    fun cancelDeploy() {
        activeDeployJob?.cancel(CancellationException("Deployment cancelled by user"))
    }

    fun deployDistro(distroId: String, name: String, sizeGb: Int = 8) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner("Connect to background service first.", busy = false) }
            return
        }
        if (activeDeployJob?.isActive == true) {
            stateFlow.update { it.withBanner("A deployment is already in progress.") }
            return
        }
        activeDeployJob = scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.copy(
                    busy = true,
                    busyProgress = 0.02f,
                    busyLabel = "Preparing $distroId deployment...",
                    canCancelBusy = true,
                    statusBanner = "Preparing $distroId deployment...",
                )
            }
            var createdId: Int? = null
            try {
                val (spec, tar) = runInterruptible(Dispatchers.IO) {
                    vault.downloadAndVerifyDistro(distroId) { progress ->
                        val pctMatch = PCT_REGEX.find(progress)?.groupValues?.get(1)?.toIntOrNull()
                        val fraction = when {
                            progress.contains("Using SHA-256 verified cached", ignoreCase = true) -> 0.78f
                            progress.contains("Verified SHA-256", ignoreCase = true) -> 0.80f
                            pctMatch != null -> 0.05f + (pctMatch.coerceIn(0, 100) / 100f) * 0.73f
                            else -> stateFlow.value.busyProgress ?: 0.04f
                        }
                        stateFlow.update {
                            it.copy(
                                busyProgress = fraction,
                                busyLabel = progress,
                                statusBanner = progress,
                            )
                        }
                    }
                }
                val instName = name.trim().ifBlank { spec.defaultInstanceName }
                val safeSizeGb = sizeGb.coerceIn(2, 64)
                stateFlow.update {
                    it.copy(
                        busyProgress = 0.84f,
                        busyLabel = "Allocating ${safeSizeGb}GB virtual disk for '$instName'...",
                        canCancelBusy = false,
                    )
                }
                val cfg = vault.allocateSparseInstance(instName, spec.displayName, safeSizeGb)
                createdId = cfg.id
                stateFlow.update {
                    it.copy(busyProgress = 0.90f, busyLabel = "Formatting ext4 disk for '${cfg.name}'...")
                }
                daemon.formatExt4(cfg.imagePath, cfg.name)
                stateFlow.update {
                    it.copy(busyProgress = 0.95f, busyLabel = "Extracting ${spec.displayName} rootfs...")
                }
                daemon.extractRootfs(cfg.imagePath, tar.absolutePath, cfg.id, "aegis")
                stateFlow.update {
                    it.withBanner("Instance '${cfg.name}' (${spec.displayName}) ready! Tap Start.", busy = false)
                }
                refreshDaemonState()
            } catch (e: Throwable) {
                if (e is Error && e !is AssertionError) throw e
                createdId?.let { runCatching { vault.deleteInstanceFiles(it) } }
                refreshConfigs()
                val msg = if (e is CancellationException || e is InterruptedIOException) {
                    "Deployment cancelled"
                } else {
                    "Deploy failed: ${e.message}"
                }
                stateFlow.update { it.withBanner(msg, busy = false) }
            } finally {
                activeDeployJob = null
            }
        }
    }

    fun importSafTarball(uri: Uri, name: String = "custom-linux", sizeGb: Int = 8) {
        if (!daemon.isConnected) {
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Importing rootfs tarball via Android SAF...") }
            var tarFile: File? = null
            var createdId: Int? = null
            try {
                val inp = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open selected SAF URI")
                tarFile = vault.copySafTarballToCache(inp, "saf_${System.currentTimeMillis()}.tar.gz")
                val cfg = vault.allocateSparseInstance(name, "SAF Custom Rootfs", sizeGb)
                createdId = cfg.id
                daemon.formatExt4(cfg.imagePath, cfg.name)
                daemon.extractRootfs(cfg.imagePath, tarFile.absolutePath, cfg.id, "aegis")
                stateFlow.update { it.copy(statusBanner = "Imported '${cfg.name}' via SAF!") }
                refreshDaemonState()
            } catch (e: Exception) {
                createdId?.let { runCatching { vault.deleteInstanceFiles(it) } }
                refreshConfigs()
                stateFlow.update { it.copy(busy = false, statusBanner = "SAF import failed: ${e.message}") }
            } finally {
                runCatching { tarFile?.delete() }
            }
        }
    }

    fun startInstance(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            val modeTxt = if (cfg.hasCheckpoint) "OverlayFS" else "ext4"
            stateFlow.update { it.copy(busy = true, statusBanner = "Starting '${cfg.name}' ($modeTxt · GPU:${cfg.gpuMode})...") }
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
                stateFlow.update { it.copy(statusBanner = "Instance '${cfg.name}' running (UID ${60000 + cfg.id})") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "Start failed: ${e.message}") }
            }
        }
    }

    fun stopInstance(id: Int) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Stopping instance #$id (atomic cgroup.kill)...") }
            detachResourcesForInstance(id)
            try {
                daemon.stopInstance(id)
                stateFlow.update { it.copy(statusBanner = "Instance #$id stopped cleanly (0 residual tasks)") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "Stop error: ${e.message}") }
            }
        }
    }

    fun deleteInstance(id: Int) {
        scope.launch(Dispatchers.IO) {
            detachResourcesForInstance(id)
            runCatching { daemon.stopInstance(id) }
            vault.deleteInstanceFiles(id)
            refreshDaemonState()
            stateFlow.update { it.withBanner("Deleted instance #$id cleanly") }
        }
    }

    fun toggleFreeze(id: Int, isFrozen: Boolean) {
        scope.launch(Dispatchers.IO) {
            try {
                if (isFrozen) daemon.thawInstance(id) else daemon.freezeInstance(id)
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.copy(statusBanner = "Freeze/Thaw error: ${e.message}") }
            }
        }
    }

    fun trimInstance(id: Int) {
        scope.launch(Dispatchers.IO) {
            try {
                val msg = daemon.trimInstance(id)
                stateFlow.update { it.withBanner("Space reclaimed (#$id): $msg") }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner("Reclaim space error: ${e.message}") }
            }
        }
    }

    fun setInstanceGpuMode(cfg: InstanceConfig, mode: String) {
        if (mode !in setOf("auto", "track2_virgl_venus", "track1_adreno_turnip", "track3_software")) return
        vault.updateInstanceGpu(cfg.id, mode, cfg.driverProfile)
        refreshConfigs()
        val label = when (mode) {
            "track1_adreno_turnip" -> "Adreno Turnip"
            "track2_virgl_venus" -> "VirGL"
            "track3_software" -> "Software"
            else -> "Auto"
        }
        stateFlow.update { it.withBanner("Graphics for '${cfg.name}' set to $label (applies on next Start)") }
    }

    fun cycleInstanceGpuMode(cfg: InstanceConfig) {
        val order = listOf("auto", "track2_virgl_venus", "track1_adreno_turnip", "track3_software")
        val next = order[(order.indexOf(cfg.gpuMode) + 1) % order.size]
        setInstanceGpuMode(cfg, next)
    }

    fun setInstanceDriverProfile(cfg: InstanceConfig, profile: String) {
        vault.updateInstanceGpu(cfg.id, cfg.gpuMode, profile)
        refreshConfigs()
        val label = profile.ifBlank { "System Default" }
        stateFlow.update { it.withBanner("GPU driver for '${cfg.name}' set to $label") }
    }

    fun cycleInstanceDriverProfile(cfg: InstanceConfig) {
        val options = listOf("") + vault.listDriverProfiles()
        val next = options[(options.indexOf(cfg.driverProfile) + 1) % options.size]
        setInstanceDriverProfile(cfg, next)
    }

    fun setInstanceSudoPolicy(cfg: InstanceConfig, policy: String) {
        if (policy !in setOf("passwordless", "require_token", "disabled")) return
        vault.updateInstanceSudoPolicy(cfg.id, policy)
        refreshConfigs()
        val label = when (policy) {
            "require_token" -> "Token Required"
            "disabled" -> "Disabled"
            else -> "Passwordless"
        }
        stateFlow.update { it.withBanner("Root elevation for '${cfg.name}' set to $label (applies on next Start)") }
    }

    fun cycleInstanceSudoPolicy(cfg: InstanceConfig) {
        val order = listOf("passwordless", "require_token", "disabled")
        val next = order[(order.indexOf(cfg.sudoPolicy) + 1) % order.size]
        setInstanceSudoPolicy(cfg, next)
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
            val desc = when (profile) {
                "performance" -> "Performance"
                "server" -> "Server"
                else -> "Balanced"
            }
            stateFlow.update { it.withBanner("Power profile for '${cfg.name}' set to $desc") }
        }
    }

    fun cycleInstancePowerProfile(cfg: InstanceConfig) {
        val order = listOf("balanced", "performance", "server")
        val next = order[(order.indexOf(cfg.powerProfile) + 1) % order.size]
        setInstancePowerProfile(cfg, next)
    }

    fun toggleInstanceAutoStart(cfg: InstanceConfig) {
        val next = !cfg.autoStart
        vault.updateInstanceAutoStart(cfg.id, next)
        refreshConfigs()
        stateFlow.update {
            it.withBanner(
                "Auto-start for '${cfg.name}' ${if (next) "enabled" else "disabled"}" +
                    if (next && !stateFlow.value.bootAutoStartEnabled) " (enable global Boot Auto-Start in Settings)" else "",
            )
        }
    }

    fun toggleInstanceOciCtl(cfg: InstanceConfig) {
        val next = !cfg.enableOciCtl
        vault.updateInstanceOciCtl(cfg.id, next)
        refreshConfigs()
        stateFlow.update {
            it.withBanner(
                "Container CLI bridge for '${cfg.name}' ${if (next) "enabled (restart to attach)" else "disabled"}",
            )
        }
    }

    fun setScreenOffFreezeDelay(sec: Int) {
        vault.setScreenOffFreezeDelaySec(sec)
        refreshConfigs()
        val label = if (sec == 0) "Off" else "${sec}s after screen-off"
        stateFlow.update { it.withBanner("Screen-off auto-freeze set to $label") }
    }

    fun cycleScreenOffFreezeDelay() {
        val order = listOf(60, 15, 300, 0)
        val cur = vault.getScreenOffFreezeDelaySec()
        val next = order[(order.indexOf(cur).coerceAtLeast(0) + 1) % order.size]
        setScreenOffFreezeDelay(next)
    }

    fun toggleBootAutoStartGlobal() {
        val next = !vault.isBootAutoStartGlobalEnabled()
        if (next && vault.isBootCircuitBreakerTripped()) vault.resetBootCircuitBreaker()
        vault.setBootAutoStartGlobalEnabled(next)
        refreshConfigs()
        stateFlow.update {
            it.withBanner(
                if (next) "Boot Auto-Start enabled (with crash-loop protection)"
                else "Boot Auto-Start disabled",
            )
        }
    }

    fun resetBootCircuitBreaker() {
        vault.resetBootCircuitBreaker()
        refreshConfigs()
        stateFlow.update { it.withBanner("Boot safety lock reset.") }
    }

    /* ==================== OverlayFS Checkpoints & SAF Exchange / Backups / Drivers ==================== */

    fun createCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Creating OverlayFS checkpoint delta.img for '${cfg.name}'...") }
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                val deltaFile = vault.allocateCheckpointDelta(cfg.id, 2)
                daemon.createCheckpoint(deltaFile.absolutePath, "ov_${cfg.id}")
                stateFlow.update { it.copy(statusBanner = "Checkpoint active! Start '${cfg.name}' to write safely into delta.img.") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "Checkpoint failed: ${e.message}") }
            }
        }
    }

    fun rollbackCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Rolling back '${cfg.name}' to clean base.img (1s)...") }
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                vault.deleteCheckpointDelta(cfg.id)
                stateFlow.update { it.copy(statusBanner = "Rolled back '${cfg.name}' cleanly! delta.img discarded.") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "Rollback failed: ${e.message}") }
            }
        }
    }

    fun commitCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Cold-merging delta.img into base.img...") }
            try {
                detachResourcesForInstance(cfg.id)
                daemon.commitCheckpoint(cfg.id, cfg.imagePath, cfg.deltaImagePath)
                vault.deleteCheckpointDelta(cfg.id)
                stateFlow.update { it.copy(statusBanner = "Checkpoint committed into base.img cleanly!") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "Commit failed: ${e.message}") }
            }
        }
    }

    fun sendSafFileToExchange(instId: Int, uri: Uri) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Copying SAF file into ~/Exchange...") }
            try {
                val cr = app.contentResolver
                val displayName = resolveSafDisplayName(uri, "shared_${System.currentTimeMillis()}.bin")
                val inp = cr.openInputStream(uri) ?: throw IllegalStateException("Cannot open SAF URI")
                val staged = vault.copySafTarballToCache(inp, "xchg_$displayName")
                try {
                    val msg = daemon.copyExchangeFile(instId, staged.absolutePath, displayName)
                    stateFlow.update { it.withBanner("Copied to ~/Exchange: $msg", busy = false) }
                } finally {
                    staged.delete()
                }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner("File transfer failed: ${e.message}", busy = false) }
            }
        }
    }

    fun exportBackupViaSaf(cfg: InstanceConfig, safUri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        if (cfg.hasCheckpoint) {
            runCatching { DocumentsContract.deleteDocument(app.contentResolver, safUri) }
            stateFlow.update {
                it.copy(statusBanner = "Commit or Rollback active OverlayFS snapshot on '${cfg.name}' before exporting .abox!")
            }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Preparing '${cfg.name}' for .abox streaming backup...") }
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
                        stateFlow.update {
                            it.copy(statusBanner = String.format(Locale.US, "Exporting '%s.abox': %.1f MB streamed...", cfg.name, mb))
                        }
                    }
                }
                val sha = manifest.rootfsSha256.take(12)
                stateFlow.update {
                    it.copy(busy = false, statusBanner = "Exported '${cfg.name}.abox' cleanly (zstd sparse, sha256=$sha...)")
                }
                refreshDaemonState()
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(cr, safUri) }
                stateFlow.update { it.copy(busy = false, statusBanner = "Backup export failed: ${e.message}") }
            }
        }
    }

    fun importBackupViaSaf(safUri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Opening .abox backup stream via SAF...") }
            val (slotId, imgFile) = vault.prepareRestoreSlot()
            try {
                val inp = app.contentResolver.openInputStream(safUri)
                    ?: throw IllegalStateException("Cannot open selected .abox SAF URI")
                val manifest = inp.use { stream ->
                    daemon.importBackupFromStream(imgFile.absolutePath, stream) { bytes ->
                        val mb = bytes / (1024.0 * 1024.0)
                        stateFlow.update {
                            it.copy(statusBanner = String.format(Locale.US, "Restoring .abox (SHA-256 streaming): %.1f MB...", mb))
                        }
                    }
                }
                val cfg = vault.commitRestoredSlot(slotId, manifest)
                val srcPage = manifest.sourcePageSize / 1024
                stateFlow.update {
                    it.copy(
                        busy = false,
                        statusBanner = "Restored '${cfg.name}' (${cfg.distro}, from ${srcPage}KB host, SHA-256 verified)!",
                    )
                }
                refreshDaemonState()
            } catch (e: Exception) {
                vault.discardRestoreSlot(slotId)
                refreshConfigs()
                stateFlow.update { it.copy(busy = false, statusBanner = "Backup restore failed: ${e.message}") }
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
        stateFlow.update {
            it.withBanner("Copied elevation token command for host #$instId (sensitive clipboard)")
        }
    }

    fun importDriverOverlayViaSaf(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Importing external GPU driver into read-only vault slot...") }
            try {
                val displayName = resolveSafDisplayName(uri, "turnip_driver_${System.currentTimeMillis()}.so")
                val inp = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open driver SAF URI")
                val profile = vault.importDriverProfile(displayName, inp)
                refreshConfigs()
                stateFlow.update { it.withBanner("Driver profile '$profile' imported", busy = false) }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner("Driver import failed: ${e.message}", busy = false) }
            }
        }
    }

    fun deleteDriverProfile(profile: String) {
        vault.deleteDriverProfile(profile)
        refreshConfigs()
        stateFlow.update { it.withBanner("Removed external GPU driver '$profile'") }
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
        stateFlow.update { it.copy(busy = true, statusBanner = "Stopping daemon & cleaning up tracelessly...") }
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
