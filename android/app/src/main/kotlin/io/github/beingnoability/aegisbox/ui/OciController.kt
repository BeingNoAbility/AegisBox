package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.net.Uri
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.OciRegistryClient
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.OciVolumeMountConfig
import io.github.beingnoability.aegisbox.core.SecretVault
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Owns OCI container CRUD/recreate/start/stop/delete/logs and Named Volume lifecycle.
 * Opt-In Pods, Compose stacks, images, mirrors, and registry logins are delegated to
 * [OciPodRegistryController].
 */
class OciController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val secrets: SecretVault,
    private val registryClientFactory: () -> OciRegistryClient,
    private val dnsPortProvider: () -> Int,
    private val effectiveProxyUrlProvider: () -> String?,
    private val ociEgressProxyUrlProvider: () -> String?,
    private val netRelayProvider: () -> Pair<String, String>?,
    private val closePtyIfAttached: (Int) -> Unit,
    private val refreshConfigs: () -> Unit,
    private val refreshDaemonState: () -> Unit,
) {
    private val podRegistry = OciPodRegistryController(
        app = app,
        scope = scope,
        stateFlow = stateFlow,
        daemon = daemon,
        vault = vault,
        secrets = secrets,
        registryClientFactory = registryClientFactory,
        dnsPortProvider = dnsPortProvider,
        ociEgressProxyUrlProvider = ociEgressProxyUrlProvider,
        netRelayProvider = netRelayProvider,
        closePtyIfAttached = closePtyIfAttached,
        refreshConfigs = refreshConfigs,
        refreshDaemonState = refreshDaemonState,
    )

    private fun resolveContainerName(id: Int): String =
        stateFlow.value.ociContainers.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }
            ?: stateFlow.value.liveStatuses[id]?.name?.takeIf { it.isNotBlank() }
            ?: vault.listOciContainers().firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }
            ?: "container-$id"

    // Delegated Pod, Compose, Image & Registry operations
    fun readComposeYamlViaSaf(uri: Uri, onLoaded: (String) -> Unit) = podRegistry.readComposeYamlViaSaf(uri, onLoaded)
    fun cancelOciPull() = podRegistry.cancelOciPull()
    fun cancelComposeDeploy() = podRegistry.cancelComposeDeploy()
    fun deployComposeStack(yamlText: String) = podRegistry.deployComposeStack(yamlText)
    fun startPod(podId: String) = podRegistry.startPod(podId)
    fun stopPod(podId: String) = podRegistry.stopPod(podId)
    fun deletePod(podId: String) = podRegistry.deletePod(podId)
    fun saveOciMirrors(mirrors: List<String>) = podRegistry.saveOciMirrors(mirrors)
    fun saveRegistryCred(rawHost: String, username: String, password: String) =
        podRegistry.saveRegistryCred(rawHost, username, password)
    fun deleteRegistryCred(hostPort: String) = podRegistry.deleteRegistryCred(hostPort)
    fun pullOciImage(rawRef: String) = podRegistry.pullOciImage(rawRef)
    fun importOciArchiveViaSaf(uri: Uri) = podRegistry.importOciArchiveViaSaf(uri)
    fun deleteOciImage(id: String) = podRegistry.deleteOciImage(id)

    suspend fun loadOciContainerSecretsResult(containerId: Int): Result<Map<String, String>> =
        withContext(Dispatchers.IO) { runCatching { secrets.getContainerSecrets(containerId) } }

    fun createNamedVolume(name: String, sizeGb: Int = 8) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            val safeCap = stateFlow.value.hostStorage.safeMaxVolumeGb.coerceAtLeast(DiskStorageStats.OCI_VOLUME_MIN_GB)
            val safeGb = sizeGb.coerceIn(DiskStorageStats.OCI_VOLUME_MIN_GB, safeCap)
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_vol_creating, name, safeGb)) }
            var createdName: String? = null
            try {
                val vol = vault.allocateNamedVolume(name, safeGb)
                createdName = vol.name
                daemon.formatVolume(vol.name, vol.imagePath)
                refreshDaemonState()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_vol_created, vol.name, vol.sizeGb), busy = false) }
            } catch (e: Exception) {
                createdName?.let { runCatching { vault.deleteNamedVolume(it) } }
                refreshConfigs()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_vol_create_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun resizeNamedVolume(vol: OciVolumeConfig, newSizeGb: Int) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.withBusy(UiText.Res(R.string.msg_resize_running, vol.name, newSizeGb), progress = 0.35f)
            }
            try {
                val res = daemon.resizeOciVolume(vol.name, vol.imagePath, newSizeGb)
                vault.updateNamedVolumeSizeGb(vol.name, newSizeGb)
                stateFlow.update {
                    it.withBanner(
                        UiText.Res(
                            R.string.msg_resize_done,
                            vol.name,
                            newSizeGb,
                            DiskStorageStats.formatBytes(res.allocatedBytes),
                        ),
                        busy = false,
                    )
                }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_resize_failed, e.message.orEmpty()), busy = false)
                }
            }
        }
    }

    fun trimNamedVolume(vol: OciVolumeConfig) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                val res = daemon.trimOciVolume(vol.name, vol.imagePath)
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

    fun deleteNamedVolume(name: String) {
        scope.launch(Dispatchers.IO) {
            val refs = vault.listOciContainers().filter { ct -> ct.volumes.any { it.volumeName == name } }
            if (refs.isNotEmpty()) {
                val names = refs.joinToString(", ") { it.name }
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_vol_in_use, name, names), busy = false) }
                return@launch
            }
            vault.deleteNamedVolume(name)
            refreshConfigs()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_vol_deleted, name), busy = false) }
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
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_provisioning, image.reference)) }
            var createdId: Int? = null
            try {
                val safeSizeGb = sizeGb.coerceIn(
                    DiskStorageStats.OCI_ROOTFS_MIN_GB,
                    stateFlow.value.hostStorage.safeMaxOciRootfsGb.coerceAtLeast(DiskStorageStats.OCI_ROOTFS_MIN_GB),
                )
                val safePlainEnv = plainEnv.filterNot { it.substringBefore('=') in secretEnv.keys }
                val cfg = vault.allocateOciContainer(
                    name = name,
                    image = image,
                    sizeGb = safeSizeGb,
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
                if (secretEnv.isNotEmpty()) secrets.setContainerSecrets(cfg.id, secretEnv)
                stateFlow.update { it.withBusy(UiText.Res(R.string.msg_deploy_formatting, cfg.name)) }
                daemon.formatExt4(cfg.imagePath, cfg.name, reservedBlocksPct = 0)

                stateFlow.update {
                    it.withBusy(UiText.Res(R.string.msg_oci_ct_applying_layers, image.layerDigests.size, cfg.name))
                }
                val layerPairs = image.layerDigests.map { dig ->
                    val bf = vault.ociBlobFile(dig)
                    if (!bf.exists()) throw IllegalStateException("Missing cached OCI blob $dig — re-pull image")
                    dig to bf.absolutePath
                }
                daemon.applyOciLayers(cfg.imagePath, layerPairs, cfg.id, cfg.ociUidBase)

                stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_starting, cfg.name)) }
                val proxyUrl = if (cfg.networkMode == "isolated_net_ns") ociEgressProxyUrlProvider() else effectiveProxyUrlProvider()
                val relay = netRelayProvider()
                daemon.startOciContainer(
                    cfg = cfg,
                    dnsPort = dnsPortProvider(),
                    proxyUrl = proxyUrl,
                    vaultMgr = vault,
                    resolvedEnv = secrets.resolveContainerEnv(cfg),
                    netRelaySockPath = relay?.first,
                    netRelayToken = relay?.second,
                )
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_running, cfg.name), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                createdId?.let {
                    runCatching { daemon.stopInstance(it) }
                    runCatching { secrets.deleteContainerSecrets(it) }
                    runCatching { vault.deleteOciContainerFiles(it) }
                }
                refreshConfigs()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_run_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun updateOciContainer(updated: OciContainerConfig, secretEnv: Map<String, String>, restartNow: Boolean) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_saving, updated.name)) }
            try {
                val safePlainEnv = updated.env.filterNot { it.substringBefore('=') in secretEnv.keys }
                val cleanCfg = updated.copy(env = safePlainEnv, secretEnvKeys = secretEnv.keys.toList())
                secrets.setContainerSecrets(cleanCfg.id, secretEnv)
                vault.updateOciContainerConfig(cleanCfg)
                if (restartNow && daemon.isConnected) {
                    closePtyIfAttached(cleanCfg.id)
                    if (stateFlow.value.liveStatuses[cleanCfg.id]?.state != null &&
                        stateFlow.value.liveStatuses[cleanCfg.id]?.state != "Stopped"
                    ) {
                        daemon.stopInstance(cleanCfg.id)
                    } else {
                        runCatching { daemon.stopInstance(cleanCfg.id) }
                    }
                    if (!cleanCfg.podId.isNullOrBlank()) podRegistry.ensurePodRunning(cleanCfg.podId)
                    val proxyUrl = if (cleanCfg.networkMode == "isolated_net_ns") ociEgressProxyUrlProvider() else effectiveProxyUrlProvider()
                    val relay = netRelayProvider()
                    daemon.startOciContainer(
                        cfg = cleanCfg,
                        dnsPort = dnsPortProvider(),
                        proxyUrl = proxyUrl,
                        vaultMgr = vault,
                        resolvedEnv = secrets.resolveContainerEnv(cleanCfg),
                        netRelaySockPath = relay?.first,
                        netRelayToken = relay?.second,
                    )
                    vault.setOciContainerManuallyStopped(cleanCfg.id, false)
                    stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_updated_restarted, cleanCfg.name), busy = false) }
                    refreshDaemonState()
                } else {
                    refreshConfigs()
                    stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_saved, cleanCfg.name), busy = false) }
                }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_update_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun recreateOciContainerRootfs(
        cfg: OciContainerConfig,
        newImage: OciImageRecord,
        keepCustomCmd: Boolean = false,
        restartAfter: Boolean = true,
    ) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_recreating, cfg.name, newImage.reference)) }
            var backupFile: File? = null
            var rootfsStaged = false
            try {
                val layerPairs = newImage.layerDigests.map { dig ->
                    val bf = vault.ociBlobFile(dig)
                    if (!bf.exists()) throw IllegalStateException("Missing cached OCI blob $dig — re-pull ${newImage.reference}")
                    dig to bf.absolutePath
                }
                closePtyIfAttached(cfg.id)
                daemon.stopInstance(cfg.id)

                val (_, bak) = vault.beginRecreateOciRootfs(cfg.id, cfg.sizeGb)
                backupFile = bak
                rootfsStaged = true

                daemon.formatExt4(cfg.imagePath, cfg.name, reservedBlocksPct = 0)
                daemon.applyOciLayers(cfg.imagePath, layerPairs, cfg.id, cfg.ociUidBase)
                vault.commitRecreateOciRootfs(backupFile)
                backupFile = null
                rootfsStaged = false

                val updated = if (keepCustomCmd) {
                    cfg.copy(imageRef = newImage.reference)
                } else {
                    cfg.copy(
                        imageRef = newImage.reference,
                        entrypoint = newImage.entrypoint,
                        cmd = newImage.cmd,
                        workingDir = newImage.workingDir,
                        user = newImage.user,
                    )
                }
                vault.updateOciContainerConfig(updated)

                if (restartAfter) {
                    if (!updated.podId.isNullOrBlank()) podRegistry.ensurePodRunning(updated.podId)
                    val proxyUrl = if (updated.networkMode == "isolated_net_ns") ociEgressProxyUrlProvider() else effectiveProxyUrlProvider()
                    val relay = netRelayProvider()
                    daemon.startOciContainer(
                        cfg = updated,
                        dnsPort = dnsPortProvider(),
                        proxyUrl = proxyUrl,
                        vaultMgr = vault,
                        resolvedEnv = secrets.resolveContainerEnv(updated),
                        netRelaySockPath = relay?.first,
                        netRelayToken = relay?.second,
                    )
                    vault.setOciContainerManuallyStopped(updated.id, false)
                    stateFlow.update {
                        it.withBanner(UiText.Res(R.string.msg_oci_ct_upgraded, updated.name, newImage.reference), busy = false)
                    }
                    refreshDaemonState()
                } else {
                    vault.setOciContainerManuallyStopped(updated.id, true)
                    refreshConfigs()
                    stateFlow.update {
                        it.withBanner(UiText.Res(R.string.msg_oci_ct_recreated, updated.name, newImage.reference), busy = false)
                    }
                }
            } catch (e: Exception) {
                if (rootfsStaged) vault.rollbackRecreateOciRootfs(cfg.id, backupFile)
                refreshDaemonState()
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_oci_ct_recreate_failed, e.message.orEmpty()), busy = false)
                }
            }
        }
    }

    fun startOciContainer(cfg: OciContainerConfig) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_starting, cfg.name)) }
            try {
                val prev = stateFlow.value.liveStatuses[cfg.id]
                if (prev != null && prev.state != "Stopped") daemon.stopInstance(cfg.id)
                if (!cfg.podId.isNullOrBlank()) podRegistry.ensurePodRunning(cfg.podId)
                val proxyUrl = if (cfg.networkMode == "isolated_net_ns") ociEgressProxyUrlProvider() else effectiveProxyUrlProvider()
                val relay = netRelayProvider()
                daemon.startOciContainer(
                    cfg = cfg,
                    dnsPort = dnsPortProvider(),
                    proxyUrl = proxyUrl,
                    vaultMgr = vault,
                    resolvedEnv = secrets.resolveContainerEnv(cfg),
                    netRelaySockPath = relay?.first,
                    netRelayToken = relay?.second,
                )
                vault.setOciContainerManuallyStopped(cfg.id, false)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_running, cfg.name), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_start_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun restartOciContainer(cfg: OciContainerConfig) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_restarting, cfg.name)) }
            closePtyIfAttached(cfg.id)
            try {
                runCatching { daemon.stopInstance(cfg.id) }
                if (!cfg.podId.isNullOrBlank()) podRegistry.ensurePodRunning(cfg.podId)
                val proxyUrl = if (cfg.networkMode == "isolated_net_ns") ociEgressProxyUrlProvider() else effectiveProxyUrlProvider()
                val relay = netRelayProvider()
                daemon.startOciContainer(
                    cfg = cfg,
                    dnsPort = dnsPortProvider(),
                    proxyUrl = proxyUrl,
                    vaultMgr = vault,
                    resolvedEnv = secrets.resolveContainerEnv(cfg),
                    netRelaySockPath = relay?.first,
                    netRelayToken = relay?.second,
                )
                vault.setOciContainerManuallyStopped(cfg.id, false)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_restarted, cfg.name), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_restart_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun stopOciContainer(id: Int) {
        val ctName = resolveContainerName(id)
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_stopping, ctName)) }
            closePtyIfAttached(id)
            try {
                vault.setOciContainerManuallyStopped(id, true)
                daemon.stopInstance(id)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_stopped, ctName), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_stop_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteOciContainer(id: Int) {
        val ctName = resolveContainerName(id)
        scope.launch(Dispatchers.IO) {
            closePtyIfAttached(id)
            runCatching { daemon.stopInstance(id) }
            secrets.deleteContainerSecrets(id)
            vault.deleteOciContainerFiles(id)
            vault.removeMemberFromOciPods(id)
            refreshDaemonState()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_deleted, ctName)) }
        }
    }

    fun exportOciLogsViaSaf(id: Int, uri: Uri) {
        val ctName = resolveContainerName(id)
        scope.launch(Dispatchers.IO) {
            try {
                val f = vault.ociLogFile(id)
                val text = if (f.exists()) f.readText(Charsets.UTF_8) else app.getString(R.string.oci_logs_empty) + "\n"
                val os = app.contentResolver.openOutputStream(uri, "w")
                    ?: throw IllegalStateException("Cannot open SAF output stream")
                os.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_logs_exported, ctName, text.length)) }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_logs_export_failed, e.message.orEmpty())) }
            }
        }
    }

    fun openOciLogs(id: Int) {
        scope.launch(Dispatchers.IO) {
            val f = vault.ociLogFile(id)
            val txt = if (f.exists()) {
                runCatching {
                    val raw = f.readText(Charsets.UTF_8)
                    if (raw.length > 64000) "...[truncated]...\n" + raw.takeLast(60000) else raw
                }.getOrElse { app.getString(R.string.oci_logs_read_err, it.message.orEmpty()) }
            } else {
                ""
            }
            stateFlow.update { it.copy(ociLogContainerId = id, ociLogText = txt) }
        }
    }

    fun closeOciLogs() {
        stateFlow.update { it.copy(ociLogContainerId = null, ociLogText = "") }
    }
}
