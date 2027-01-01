package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DistroMirrorApplier
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.DistroSshProfiles
import io.github.beingnoability.aegisbox.core.GeneratedSshKeyPair
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.InstanceSshConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.SshKeyTools
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

enum class SshBusyStage { IDLE, PROBING, INSTALLING, STARTING, STOPPING }

data class InstanceSshLiveState(
    val installed: Boolean? = null,
    val running: Boolean = false,
    val busy: Boolean = false,
    val stage: SshBusyStage = SshBusyStage.IDLE,
    val activePort: Int = 0,
    val activeBind: String = "127.0.0.1",
    val lastError: String? = null,
    val savedSeq: Long = 0L,
)

/**
 * Owns per-instance Dropbear SSH lifecycle, port collision validation against Linux hosts and
 * OCI containers, mutual exclusion with desktop maintenance, and isolated live UI state flow.
 */
class InstanceSshController(
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val activeMaintenanceIds: MutableSet<Int>,
    private val isInstanceMaintenanceBusy: (Int) -> Boolean = { it in activeMaintenanceIds },
    private val liveStatusesProvider: () -> Map<Int, LiveInstanceStatus> = { emptyMap() },
    private val onConfigsMutated: () -> Unit = {},
    private val onStatusBanner: (UiText) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        const val ERR_CODE_NO_KEYS = "AEGIS_SSH_NO_KEYS"

        fun collectUsedPortsExcluding(
            instanceId: Int,
            linuxInstances: List<InstanceConfig>,
            ociContainers: List<OciContainerConfig>,
        ): Set<Int> = SshKeyTools.collectUsedTcpPortsExcluding(instanceId, linuxInstances, ociContainers)
    }

    private val _sshStates = MutableStateFlow<Map<Int, InstanceSshLiveState>>(emptyMap())
    val sshStates: StateFlow<Map<Int, InstanceSshLiveState>> = _sshStates.asStateFlow()
    private val inFlightOps = ConcurrentHashMap.newKeySet<Int>()

    fun isSshBusy(instanceId: Int): Boolean = instanceId in inFlightOps

    fun usedPortsExcluding(instanceId: Int): Set<Int> =
        collectUsedPortsExcluding(instanceId, vault.listConfigs(), vault.listOciContainers())

    fun hasPortCollision(instanceId: Int, effectivePort: Int): Boolean =
        effectivePort in usedPortsExcluding(instanceId)

    fun generateKeyPair(comment: String = "aegisbox"): GeneratedSshKeyPair =
        SshKeyTools.generateEcdsaP256KeyPair(comment)

    fun onInstanceStopped(id: Int) {
        updateState(id) { it.copy(running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = null) }
    }

    fun resetAll() {
        inFlightOps.clear()
        _sshStates.value = emptyMap()
    }

    fun probeInstanceSsh(inst: InstanceConfig, isRunning: Boolean) {
        if (!isRunning || !daemon.isConnected) {
            updateState(inst.id) { if (it.busy) it else it.copy(running = false, stage = SshBusyStage.IDLE, activePort = 0) }
            return
        }
        if (!inFlightOps.add(inst.id)) return
        scope.launch(ioDispatcher) {
            try {
                updateState(inst.id) { it.copy(busy = true, stage = SshBusyStage.PROBING) }
                val res = runCatching { execSh(inst.id, laneB = false, DistroSshProfiles.buildProbeScript()) }.getOrNull()
                if (res != null && res.exitCode == 0 && res.stdout.contains("installed=")) {
                    val probe = DistroSshProfiles.parseProbeOutput(res.stdout)
                    val effPort = SshKeyTools.resolveEffectivePort(inst.id, inst.ssh.port)
                    val bind = if (inst.ssh.bindLan) "0.0.0.0" else "127.0.0.1"
                    updateState(inst.id) {
                        it.copy(
                            installed = probe.installed,
                            running = probe.running,
                            busy = false,
                            stage = SshBusyStage.IDLE,
                            activePort = if (probe.running) effPort else 0,
                            activeBind = bind,
                        )
                    }
                } else {
                    updateState(inst.id) { it.copy(busy = false, stage = SshBusyStage.IDLE) }
                }
            } finally {
                inFlightOps.remove(inst.id)
            }
        }
    }

    fun saveAndApplySsh(inst: InstanceConfig, newConfig: InstanceSshConfig, isRunning: Boolean, isFrozen: Boolean) {
        if (newConfig.port != 0 && newConfig.port !in SshKeyTools.MIN_PORT..SshKeyTools.MAX_PORT) {
            onStatusBanner(UiText.Res(R.string.ssh_port_err_range))
            return
        }
        val effectivePort = SshKeyTools.resolveEffectivePort(inst.id, newConfig.port)
        if ((newConfig.enabled || newConfig.port != 0) && hasPortCollision(inst.id, effectivePort)) {
            onStatusBanner(UiText.Res(R.string.ssh_port_err_collision, effectivePort))
            return
        }
        if (isInstanceMaintenanceBusy(inst.id) || !inFlightOps.add(inst.id)) {
            onStatusBanner(UiText.Res(R.string.ssh_busy_maintenance))
            return
        }
        val sanitized = InstanceSshConfig(
            enabled = newConfig.enabled,
            port = if (newConfig.port in SshKeyTools.MIN_PORT..SshKeyTools.MAX_PORT) newConfig.port else 0,
            bindLan = newConfig.bindLan,
            authorizedKeys = SshKeyTools.sanitizeAuthorizedKeys(newConfig.authorizedKeys),
        )
        scope.launch(ioDispatcher) {
            var claimedMaintenance = false
            try {
                val saved = vault.updateInstanceSsh(inst.id, sanitized) ?: inst.copy(ssh = sanitized)
                onConfigsMutated()
                if (!isRunning || isFrozen || !daemon.isConnected) {
                    val missingKeys = saved.ssh.enabled && saved.ssh.authorizedKeys.isEmpty()
                    updateState(inst.id) {
                        it.copy(
                            running = if (!isRunning) false else it.running,
                            busy = false,
                            stage = SshBusyStage.IDLE,
                            activePort = if (!isRunning) 0 else it.activePort,
                            lastError = if (missingKeys) ERR_CODE_NO_KEYS else null,
                            savedSeq = if (missingKeys) it.savedSeq else it.savedSeq + 1L,
                        )
                    }
                    onStatusBanner(
                        if (missingKeys) UiText.Res(R.string.ssh_err_no_keys)
                        else UiText.Res(R.string.ssh_msg_saved, saved.name),
                    )
                    return@launch
                }
                if (!saved.ssh.enabled) {
                    updateState(inst.id) { it.copy(busy = true, stage = SshBusyStage.STOPPING, lastError = null) }
                    runCatching {
                        execSh(inst.id, laneB = false, DistroSshProfiles.buildStopScript())
                        execSh(inst.id, laneB = false, DistroSshProfiles.buildSyncAuthorizedKeysScript(saved.ssh.authorizedKeys))
                    }
                    if (isRunningInTransparentNet(saved)) {
                        runCatching { daemon.updatePublishedPorts(saved.id, emptyList()) }
                    }
                    updateState(inst.id) { it.copy(running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = null, savedSeq = it.savedSeq + 1L) }
                    onStatusBanner(UiText.Res(R.string.ssh_msg_stopped, saved.name))
                    return@launch
                }
                if (saved.ssh.authorizedKeys.isEmpty()) {
                    runCatching {
                        execSh(inst.id, laneB = false, DistroSshProfiles.buildStopScript())
                        execSh(inst.id, laneB = false, DistroSshProfiles.buildSyncAuthorizedKeysScript(emptyList()))
                    }
                    if (isRunningInTransparentNet(saved)) {
                        runCatching { daemon.updatePublishedPorts(saved.id, emptyList()) }
                    }
                    updateState(inst.id) { it.copy(running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = ERR_CODE_NO_KEYS) }
                    onStatusBanner(UiText.Res(R.string.ssh_err_no_keys))
                    return@launch
                }

                updateState(inst.id) { it.copy(busy = true, stage = SshBusyStage.PROBING, lastError = null) }
                val probeRes = execSh(inst.id, laneB = false, DistroSshProfiles.buildProbeScript())
                val installed = probeRes.exitCode == 0 && DistroSshProfiles.parseProbeOutput(probeRes.stdout).installed
                if (!installed) {
                    claimedMaintenance = activeMaintenanceIds.add(inst.id)
                    if (!claimedMaintenance) {
                        updateState(inst.id) { it.copy(busy = false, stage = SshBusyStage.IDLE, lastError = null) }
                        onStatusBanner(UiText.Res(R.string.ssh_busy_maintenance))
                        return@launch
                    }
                    updateState(inst.id) { it.copy(installed = false, busy = true, stage = SshBusyStage.INSTALLING, lastError = null) }
                    runCatching { DistroMirrorApplier.syncInstanceMirrorIfNeeded(daemon, vault, saved) }
                    val resolvedDistroId = DistroMirrorCatalog.resolveDistroId(saved.distroId, saved.distro).orEmpty()
                    val installRes = execSh(inst.id, laneB = true, DistroSshProfiles.buildInstallScript(resolvedDistroId))
                    if (claimedMaintenance) { activeMaintenanceIds.remove(inst.id); claimedMaintenance = false }
                    if (installRes.exitCode == DistroSshProfiles.EXIT_UNSUPPORTED_PM || installRes.stderr.contains(DistroSshProfiles.MARKER_UNSUPPORTED_PM)) {
                        updateState(inst.id) { it.copy(installed = false, running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = DistroSshProfiles.MARKER_UNSUPPORTED_PM) }
                        onStatusBanner(UiText.Res(R.string.ssh_err_unsupported_pm))
                        return@launch
                    }
                    if (installRes.exitCode != 0) {
                        val detail = extractErrorDetail(installRes.stderr, installRes.stdout, "exit ${installRes.exitCode}")
                        updateState(inst.id) { it.copy(installed = false, running = false, busy = false, stage = SshBusyStage.IDLE, lastError = detail) }
                        onStatusBanner(UiText.Res(R.string.ssh_msg_failed, detail))
                        return@launch
                    }
                }
                startDropbearOnRunningHost(saved, effectivePort, notifyBanner = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message?.take(140).orEmpty().ifBlank { "unexpected error" }
                updateState(inst.id) { it.copy(running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = detail) }
                onStatusBanner(UiText.Res(R.string.ssh_msg_failed, detail))
            } finally {
                if (claimedMaintenance) activeMaintenanceIds.remove(inst.id)
                inFlightOps.remove(inst.id)
            }
        }
    }

    /** Auto-starts Dropbear ONLY if enabled, keys exist, and Dropbear is ALREADY installed (never installs on boot!). */
    fun autoStartSshIfReady(inst: InstanceConfig) {
        scope.launch(ioDispatcher) { autoStartSshIfReadySuspend(inst) }
    }

    suspend fun autoStartSshIfReadySuspend(inst: InstanceConfig): Boolean = withContext(ioDispatcher) {
        if (!inst.ssh.enabled || !daemon.isConnected) return@withContext false
        val validKeys = SshKeyTools.sanitizeAuthorizedKeys(inst.ssh.authorizedKeys)
        if (validKeys.isEmpty()) return@withContext false
        val effectivePort = SshKeyTools.resolveEffectivePort(inst.id, inst.ssh.port)
        if (hasPortCollision(inst.id, effectivePort) || isInstanceMaintenanceBusy(inst.id) || !inFlightOps.add(inst.id)) {
            return@withContext false
        }
        try {
            val probeRes = execSh(inst.id, laneB = false, DistroSshProfiles.buildProbeScript())
            if (probeRes.exitCode != 0) return@withContext false
            val probe = DistroSshProfiles.parseProbeOutput(probeRes.stdout)
            if (!probe.installed) {
                updateState(inst.id) { it.copy(installed = false, running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0) }
                return@withContext false
            }
            val bind = if (inst.ssh.bindLan) "0.0.0.0" else "127.0.0.1"
            if (probe.running) {
                runCatching { execSh(inst.id, laneB = false, DistroSshProfiles.buildSyncAuthorizedKeysScript(validKeys)) }
                if (isRunningInTransparentNet(inst)) {
                    try {
                        daemon.updatePublishedPorts(
                            inst.id,
                            listOf(OciPortConfig(effectivePort, effectivePort, "tcp", inst.ssh.bindLan)),
                        )
                    } catch (e: Exception) {
                        val detail = e.message?.take(140).orEmpty().ifBlank { "host port publish failed" }
                        updateState(inst.id) { it.copy(installed = true, running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = detail) }
                        return@withContext false
                    }
                }
                updateState(inst.id) { it.copy(installed = true, running = true, busy = false, stage = SshBusyStage.IDLE, activePort = effectivePort, activeBind = bind, lastError = null) }
                return@withContext true
            }
            startDropbearOnRunningHost(inst.copy(ssh = inst.ssh.copy(authorizedKeys = validKeys)), effectivePort, notifyBanner = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            updateState(inst.id) { it.copy(busy = false, stage = SshBusyStage.IDLE) }
            false
        } finally {
            inFlightOps.remove(inst.id)
        }
    }

    fun stopInstanceSsh(inst: InstanceConfig, isRunning: Boolean) {
        if (!isRunning || !daemon.isConnected) { onInstanceStopped(inst.id); return }
        if (isInstanceMaintenanceBusy(inst.id) || !inFlightOps.add(inst.id)) {
            onStatusBanner(UiText.Res(R.string.ssh_busy_maintenance))
            return
        }
        scope.launch(ioDispatcher) {
            try {
                updateState(inst.id) { it.copy(busy = true, stage = SshBusyStage.STOPPING, lastError = null) }
                val res = execSh(inst.id, laneB = false, DistroSshProfiles.buildStopScript())
                if (res.exitCode == 0) {
                    if (isRunningInTransparentNet(inst)) {
                        runCatching { daemon.updatePublishedPorts(inst.id, emptyList()) }
                    }
                    updateState(inst.id) { it.copy(running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = null) }
                    onStatusBanner(UiText.Res(R.string.ssh_msg_stopped, inst.name))
                } else {
                    val detail = extractErrorDetail(res.stderr, res.stdout, "exit ${res.exitCode}")
                    updateState(inst.id) { it.copy(busy = false, stage = SshBusyStage.IDLE, lastError = detail) }
                    onStatusBanner(UiText.Res(R.string.ssh_msg_failed, detail))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message?.take(140).orEmpty().ifBlank { "stop failed" }
                updateState(inst.id) { it.copy(busy = false, stage = SshBusyStage.IDLE, lastError = detail) }
                onStatusBanner(UiText.Res(R.string.ssh_msg_failed, detail))
            } finally {
                inFlightOps.remove(inst.id)
            }
        }
    }

    private fun isRunningInTransparentNet(cfg: InstanceConfig): Boolean {
        val live = liveStatusesProvider()[cfg.id]
        return if (live != null && !live.state.equals("Stopped", ignoreCase = true)) {
            live.transparentNetActive
        } else {
            !cfg.networkMode.equals("host_shared", ignoreCase = true)
        }
    }

    private fun startDropbearOnRunningHost(cfg: InstanceConfig, effectivePort: Int, notifyBanner: Boolean): Boolean {
        val bind = if (cfg.ssh.bindLan) "0.0.0.0" else "127.0.0.1"
        val inPrivateNetNs = isRunningInTransparentNet(cfg)
        updateState(cfg.id) { it.copy(installed = true, busy = true, stage = SshBusyStage.STARTING, lastError = null) }
        val syncRes = execSh(cfg.id, laneB = false, DistroSshProfiles.buildSyncAuthorizedKeysScript(cfg.ssh.authorizedKeys))
        if (syncRes.exitCode != 0) {
            val detail = extractErrorDetail(syncRes.stderr, syncRes.stdout, "authorized_keys sync failed")
            updateState(cfg.id) { it.copy(installed = true, running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = detail) }
            if (notifyBanner) onStatusBanner(UiText.Res(R.string.ssh_msg_failed, detail))
            return false
        }
        val startScript = DistroSshProfiles.buildStartDropbearScript(
            instanceId = cfg.id,
            port = cfg.ssh.port,
            bindLan = cfg.ssh.bindLan,
            authorizedKeys = cfg.ssh.authorizedKeys,
            inPrivateNetNs = inPrivateNetNs,
        ) ?: run {
            updateState(cfg.id) { it.copy(installed = true, running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = ERR_CODE_NO_KEYS) }
            if (notifyBanner) onStatusBanner(UiText.Res(R.string.ssh_err_no_keys))
            return false
        }
        // Publish host listener BEFORE starting Dropbear so PortMirror never races for the port,
        // and surface bind errors honestly instead of reporting a blackholed SSH endpoint.
        if (inPrivateNetNs) {
            try {
                daemon.updatePublishedPorts(
                    cfg.id,
                    listOf(OciPortConfig(effectivePort, effectivePort, "tcp", cfg.ssh.bindLan)),
                )
            } catch (e: Exception) {
                val detail = e.message?.take(140).orEmpty().ifBlank { "host port publish failed" }
                updateState(cfg.id) { it.copy(installed = true, running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = detail) }
                if (notifyBanner) onStatusBanner(UiText.Res(R.string.ssh_msg_failed, detail))
                return false
            }
        }
        val startRes = execSh(cfg.id, laneB = false, startScript)
        if (startRes.exitCode != 0 || !startRes.stdout.contains(DistroSshProfiles.MARKER_STARTED)) {
            if (inPrivateNetNs) {
                runCatching { daemon.updatePublishedPorts(cfg.id, emptyList()) }
            }
            val detail = extractErrorDetail(startRes.stderr, startRes.stdout, "dropbear exited (${startRes.exitCode})")
            updateState(cfg.id) { it.copy(installed = true, running = false, busy = false, stage = SshBusyStage.IDLE, activePort = 0, lastError = detail) }
            if (notifyBanner) onStatusBanner(UiText.Res(R.string.ssh_msg_failed, detail))
            return false
        }
        updateState(cfg.id) { it.copy(installed = true, running = true, busy = false, stage = SshBusyStage.IDLE, activePort = effectivePort, activeBind = bind, lastError = null, savedSeq = if (notifyBanner) it.savedSeq + 1L else it.savedSeq) }
        if (notifyBanner) onStatusBanner(UiText.Res(R.string.ssh_msg_started, bind, effectivePort))
        return true
    }

    private fun execSh(id: Int, laneB: Boolean, script: String) =
        daemon.execCommand(id = id, laneB = laneB, argv = listOf("/bin/sh", "-c", script))

    private fun updateState(id: Int, transform: (InstanceSshLiveState) -> InstanceSshLiveState) {
        _sshStates.update { map -> map + (id to transform(map[id] ?: InstanceSshLiveState())) }
    }

    private fun extractErrorDetail(stderr: String, stdout: String, fallback: String): String =
        stderr.lineSequence().map(String::trim).lastOrNull(String::isNotEmpty)
            ?: stdout.lineSequence().map(String::trim).lastOrNull(String::isNotEmpty)
            ?: fallback
}
