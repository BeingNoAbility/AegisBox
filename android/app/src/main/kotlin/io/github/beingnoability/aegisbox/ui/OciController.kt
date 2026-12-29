package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.OciComposeParser
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.OciRegistryClient
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.OciVolumeMountConfig
import io.github.beingnoability.aegisbox.core.SecretVault
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException

/**
 * Owns all OCI runner actions: image pull/SAF import/delete, Named Volume create/delete,
 * container CRUD/recreate/start/stop/delete/logs, Opt-In Pod lifecycle, Compose stack
 * deployment via [ComposeDeployCoordinator], registry mirrors, and Keystore logins.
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
    @Volatile
    private var composeDeployJob: Job? = null

    @Volatile
    private var pullImageJob: Job? = null

    private val composeCoordinator = ComposeDeployCoordinator(
        daemon = daemon,
        vault = vault,
        secrets = secrets,
        imagePuller = { ref, progress ->
            runInterruptible(Dispatchers.IO) { registryClientFactory().pullImage(ref, progress) }
        },
        dnsPortProvider = dnsPortProvider,
        proxyUrlProvider = ociEgressProxyUrlProvider,
        netRelayProvider = netRelayProvider,
    )

    private fun ensurePodRunning(podId: String, podName: String? = null) {
        val live = runCatching { daemon.listPods() }.getOrDefault(emptyList())
        if (live.any { it.podId == podId }) return
        val resolvedName = podName?.takeIf { it.isNotBlank() }
            ?: vault.listOciPods().firstOrNull { it.podId == podId }?.name
            ?: podId
        val relay = netRelayProvider()
        daemon.createPod(
            podId = podId,
            name = resolvedName,
            dnsPort = dnsPortProvider(),
            proxyUrl = ociEgressProxyUrlProvider(),
            netRelaySockPath = relay?.first,
            netRelayToken = relay?.second,
        )
    }

    fun readComposeYamlViaSaf(uri: Uri, onLoaded: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                val inp = app.contentResolver.openInputStream(uri)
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
                            throw IllegalArgumentException("Selected file exceeds 256 KiB Compose YAML safety limit")
                        }
                        baos.write(buf, 0, n)
                    }
                    baos.toByteArray()
                }
                withContext(Dispatchers.Main) { onLoaded(String(bytes, Charsets.UTF_8)) }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_yaml_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun cancelOciPull() {
        pullImageJob?.cancel(CancellationException("Image pull cancelled by user"))
    }

    fun cancelComposeDeploy() {
        composeDeployJob?.cancel(CancellationException("Compose deployment cancelled by user"))
    }

    fun deployComposeStack(yamlText: String) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        if (composeDeployJob?.isActive == true) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_compose_in_progress)) }
            return
        }
        composeDeployJob = scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.withBusy(UiText.Res(R.string.prog_compose_validating), progress = 0.04f, canCancel = true)
                    .copy(composeDeployInProgress = true)
            }
            try {
                val outcome = composeCoordinator.deploy(yamlText) { event ->
                    stateFlow.update { cur ->
                        val (label, frac) = UiMessageMapper.mapProgress(event, cur.busyProgress)
                        cur.withBusy(label = label, progress = frac, canCancel = true)
                    }
                }
                stateFlow.update {
                    it.withBanner(
                        UiText.Res(R.string.msg_oci_compose_online, outcome.stackName, outcome.serviceCount),
                        busy = false,
                    ).copy(composeDeployInProgress = false)
                }
                refreshDaemonState()
            } catch (e: Throwable) {
                if (e is Error && e !is AssertionError) throw e
                refreshDaemonState()
                val msg = if (e is CancellationException || e is InterruptedIOException) {
                    UiText.Res(R.string.msg_oci_compose_cancelled)
                } else {
                    UiText.Res(R.string.msg_oci_compose_failed, e.message.orEmpty())
                }
                stateFlow.update { it.withBanner(msg, busy = false).copy(composeDeployInProgress = false) }
            } finally {
                stateFlow.update { it.copy(composeDeployInProgress = false) }
            }
        }
    }

    fun startPod(podId: String) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_pod_starting, podId)) }
            try {
                val podRec = vault.listOciPods().firstOrNull { it.podId == podId }
                val allMembers = vault.listOciContainers().filter { it.podId == podId }
                if (allMembers.isEmpty()) throw IllegalStateException("Pod '$podId' has no member containers")
                val orderedMembers = buildList {
                    val byId = allMembers.associateBy { it.id }
                    podRec?.memberIds?.forEach { mid -> byId[mid]?.let { add(it) } }
                    allMembers.forEach { m -> if (none { it.id == m.id }) add(m) }
                }
                ensurePodRunning(podId, podRec?.name)
                val relay = netRelayProvider()
                val proxyUrl = ociEgressProxyUrlProvider()
                var startedCount = 0
                for (cfg in orderedMembers) {
                    val live = daemon.listInstances().firstOrNull { it.id == cfg.id }
                    if (live != null && live.state != "Stopped") {
                        startedCount++
                        continue
                    }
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
                    startedCount++
                }
                val name = podRec?.name ?: podId
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_oci_pod_online, name, startedCount, orderedMembers.size), busy = false)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                refreshDaemonState()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_start_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun stopPod(podId: String) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_pod_stopping, podId)) }
            try {
                val members = vault.listOciContainers().filter { it.podId == podId }
                for (m in members) {
                    closePtyIfAttached(m.id)
                    vault.setOciContainerManuallyStopped(m.id, true)
                }
                daemon.stopPod(podId)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_stopped, podId), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_stop_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deletePod(podId: String) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_pod_deleting, podId)) }
            runCatching { daemon.stopPod(podId) }
            val members = vault.listOciContainers().filter { it.podId == podId }
            for (m in members) {
                closePtyIfAttached(m.id)
                runCatching { daemon.stopInstance(m.id) }
                secrets.deleteContainerSecrets(m.id)
                vault.deleteOciContainerFiles(m.id)
            }
            vault.deleteOciPod(podId)
            refreshDaemonState()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_deleted, podId), busy = false) }
        }
    }

    suspend fun loadOciContainerSecretsResult(containerId: Int): Result<Map<String, String>> =
        withContext(Dispatchers.IO) { runCatching { secrets.getContainerSecrets(containerId) } }

    fun saveOciMirrors(mirrors: List<String>) {
        scope.launch(Dispatchers.IO) {
            vault.saveOciMirrors(mirrors)
            refreshConfigs()
            val active = vault.listOciMirrors()
            val msg = if (active.isEmpty()) {
                UiText.Res(R.string.msg_oci_mirrors_cleared)
            } else {
                UiText.Res(R.string.msg_oci_mirrors_saved, active.size)
            }
            stateFlow.update { it.withBanner(msg, busy = false) }
        }
    }

    fun saveRegistryCred(rawHost: String, username: String, password: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val key = secrets.saveRegistryCredential(rawHost, username, password)
                refreshConfigs()
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_oci_cred_saved, key, username.trim()), busy = false)
                }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_cred_save_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteRegistryCred(hostPort: String) {
        scope.launch(Dispatchers.IO) {
            runCatching { secrets.deleteRegistryCredential(hostPort) }
            refreshConfigs()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_cred_removed, hostPort), busy = false) }
        }
    }

    fun pullOciImage(rawRef: String) {
        if (pullImageJob?.isActive == true) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pull_in_progress)) }
            return
        }
        pullImageJob = scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.withBusy(UiText.Res(R.string.msg_oci_pull_starting, rawRef), progress = 0.02f, canCancel = true)
            }
            try {
                val record = runInterruptible(Dispatchers.IO) {
                    registryClientFactory().pullImage(rawRef) { event ->
                        stateFlow.update { cur ->
                            val (label, frac) = UiMessageMapper.mapProgress(event, cur.busyProgress)
                            cur.withBusy(label = label, progress = frac, canCancel = true)
                        }
                    }
                }
                refreshConfigs()
                stateFlow.update {
                    it.withBanner(
                        UiText.Res(R.string.msg_oci_pull_done, record.reference, record.layerDigests.size, record.arch),
                        busy = false,
                    )
                }
            } catch (e: Throwable) {
                if (e is Error && e !is AssertionError) throw e
                val msg = if (e is CancellationException || e is InterruptedIOException) {
                    UiText.Res(R.string.msg_oci_pull_cancelled)
                } else {
                    UiText.Res(R.string.msg_oci_pull_failed, e.message.orEmpty())
                }
                stateFlow.update { it.withBanner(msg, busy = false) }
            } finally {
                pullImageJob = null
            }
        }
    }

    fun importOciArchiveViaSaf(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_archive_importing)) }
            try {
                val cr = app.contentResolver
                var displayName = "oci_import.tar"
                cr.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                }
                val inp = cr.openInputStream(uri) ?: throw IllegalStateException("Cannot open SAF URI")
                val record = inp.use { stream ->
                    registryClientFactory().importArchiveTar(stream, displayName) { event ->
                        stateFlow.update { cur ->
                            val (label, frac) = UiMessageMapper.mapProgress(event, cur.busyProgress)
                            cur.withBusy(label = label, progress = frac)
                        }
                    }
                }
                refreshConfigs()
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_oci_archive_imported, record.reference, record.layerDigests.size), busy = false)
                }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_archive_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteOciImage(id: String) {
        scope.launch(Dispatchers.IO) {
            vault.deleteOciImage(id)
            refreshConfigs()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_image_deleted), busy = false) }
        }
    }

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
                    if (!cleanCfg.podId.isNullOrBlank()) ensurePodRunning(cleanCfg.podId)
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
                    if (!updated.podId.isNullOrBlank()) ensurePodRunning(updated.podId)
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
                if (!cfg.podId.isNullOrBlank()) ensurePodRunning(cfg.podId)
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
                if (!cfg.podId.isNullOrBlank()) ensurePodRunning(cfg.podId)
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
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_ct_stopping, id)) }
            closePtyIfAttached(id)
            try {
                vault.setOciContainerManuallyStopped(id, true)
                daemon.stopInstance(id)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_stopped, id), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_stop_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteOciContainer(id: Int) {
        scope.launch(Dispatchers.IO) {
            closePtyIfAttached(id)
            runCatching { daemon.stopInstance(id) }
            secrets.deleteContainerSecrets(id)
            vault.deleteOciContainerFiles(id)
            vault.removeMemberFromOciPods(id)
            refreshDaemonState()
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_ct_deleted, id)) }
        }
    }

    fun exportOciLogsViaSaf(id: Int, uri: Uri) {
        scope.launch(Dispatchers.IO) {
            try {
                val f = vault.ociLogFile(id)
                val text = if (f.exists()) f.readText(Charsets.UTF_8) else app.getString(R.string.oci_logs_empty) + "\n"
                val os = app.contentResolver.openOutputStream(uri, "w")
                    ?: throw IllegalStateException("Cannot open SAF output stream")
                os.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_logs_exported, id, text.length)) }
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
