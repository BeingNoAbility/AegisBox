package com.aegisbox.app.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import com.aegisbox.app.core.DaemonGateway
import com.aegisbox.app.core.OciComposeParser
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciPortConfig
import com.aegisbox.app.core.OciRegistryClient
import com.aegisbox.app.core.OciVolumeMountConfig
import com.aegisbox.app.core.SecretVault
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
    companion object {
        private val LAYER_REGEX = Regex("""layer\s+(\d+)/(\d+)""")
        private val PCT_REGEX = Regex("""(\d{1,3})%""")

        internal fun parseOciPullProgress(msg: String, current: Float?): Float? {
            val layerMatch = LAYER_REGEX.find(msg)
            val pct = PCT_REGEX.find(msg)?.groupValues?.get(1)?.toIntOrNull()
            return when {
                msg.startsWith("Pulled ", ignoreCase = true) -> 1.0f
                layerMatch != null -> {
                    val idx = layerMatch.groupValues[1].toIntOrNull() ?: return current
                    val total = (layerMatch.groupValues[2].toIntOrNull() ?: 1).coerceAtLeast(1)
                    val layerFrac = when {
                        msg.startsWith("Cache hit", ignoreCase = true) -> 1.0f
                        pct != null -> pct.coerceIn(0, 100) / 100f
                        else -> 0.05f
                    }
                    (0.15f + 0.82f * ((idx - 1 + layerFrac) / total)).coerceIn(0.15f, 0.99f)
                }
                msg.contains("config", ignoreCase = true) -> 0.12f
                msg.startsWith("Selected linux/", ignoreCase = true) -> 0.08f
                msg.startsWith("Resolving ", ignoreCase = true) -> 0.04f
                else -> current
            }
        }
    }

    @Volatile
    private var composeDeployJob: Job? = null

    @Volatile
    private var pullImageJob: Job? = null

    private val composeCoordinator = ComposeDeployCoordinator(
        daemon = daemon,
        vault = vault,
        secrets = secrets,
        imagePuller = { ref, progress -> registryClientFactory().pullImage(ref, progress) },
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
                stateFlow.update { it.copy(statusBanner = "Compose YAML load failed: ${e.message}") }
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
            stateFlow.update { it.withBanner("Connect to background service first.", busy = false) }
            return
        }
        if (composeDeployJob?.isActive == true) {
            stateFlow.update { it.withBanner("A Compose deployment is already in progress.") }
            return
        }
        composeDeployJob = scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.copy(
                    busy = true,
                    busyProgress = null,
                    busyLabel = "Validating compose.yaml...",
                    canCancelBusy = true,
                    composeDeployInProgress = true,
                    statusBanner = "Validating compose.yaml...",
                )
            }
            try {
                val outcome = composeCoordinator.deploy(yamlText) { msg ->
                    stateFlow.update { it.copy(busyLabel = msg, statusBanner = msg) }
                }
                val warnSuffix = if (outcome.warningCount > 0) " (${outcome.warningCount} LAN warning)" else ""
                stateFlow.update {
                    it.withBanner(
                        "Compose stack '${outcome.stackName}' online (${outcome.serviceCount} services in Pod '${outcome.podId}')$warnSuffix",
                        busy = false,
                    ).copy(composeDeployInProgress = false)
                }
                refreshDaemonState()
            } catch (e: Throwable) {
                if (e is Error && e !is AssertionError) throw e
                refreshDaemonState()
                val msg = if (e is CancellationException) {
                    "Compose deployment cancelled and rolled back cleanly"
                } else {
                    "Compose deploy failed: ${e.message}"
                }
                stateFlow.update {
                    it.withBanner(msg, busy = false).copy(composeDeployInProgress = false)
                }
            } finally {
                stateFlow.update { it.copy(composeDeployInProgress = false) }
            }
        }
    }

    fun startPod(podId: String) {
        if (!daemon.isConnected) {
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Starting Pod '$podId' & member services...") }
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
                stateFlow.update {
                    it.copy(statusBanner = "Pod '${podRec?.name ?: podId}' online ($startedCount/${orderedMembers.size} services)")
                }
                refreshDaemonState()
            } catch (e: Exception) {
                refreshDaemonState()
                stateFlow.update { it.copy(busy = false, statusBanner = "Start Pod failed: ${e.message}") }
            }
        }
    }

    fun stopPod(podId: String) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Stopping Pod '$podId' & all members...") }
            try {
                val members = vault.listOciContainers().filter { it.podId == podId }
                for (m in members) {
                    closePtyIfAttached(m.id)
                    vault.setOciContainerManuallyStopped(m.id, true)
                }
                daemon.stopPod(podId)
                stateFlow.update { it.copy(statusBanner = "Pod '$podId' stopped cleanly") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "Stop Pod failed: ${e.message}") }
            }
        }
    }

    fun deletePod(podId: String) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.copy(busy = true, statusBanner = "Removing Pod '$podId' & member containers (keeping Named Volumes)...")
            }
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
            stateFlow.update { it.copy(statusBanner = "Deleted Pod '$podId' cleanly (Named Volumes preserved)") }
        }
    }

    suspend fun loadOciContainerSecretsResult(containerId: Int): Result<Map<String, String>> =
        withContext(Dispatchers.IO) { runCatching { secrets.getContainerSecrets(containerId) } }

    fun saveOciMirrors(mirrors: List<String>) {
        scope.launch(Dispatchers.IO) {
            vault.saveOciMirrors(mirrors)
            refreshConfigs()
            val active = vault.listOciMirrors()
            stateFlow.update {
                it.copy(
                    statusBanner = if (active.isEmpty()) {
                        "OCI mirrors cleared (direct Docker Hub)"
                    } else {
                        "Saved ${active.size} HTTPS Docker Hub mirror(s): ${active.joinToString(", ")}"
                    },
                )
            }
        }
    }

    fun saveRegistryCred(rawHost: String, username: String, password: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val key = secrets.saveRegistryCredential(rawHost, username, password)
                refreshConfigs()
                stateFlow.update {
                    it.copy(statusBanner = "Saved Hardware Keystore login for '$key' (user: ${username.trim()})")
                }
            } catch (e: Exception) {
                stateFlow.update { it.copy(statusBanner = "Registry login save failed: ${e.message}") }
            }
        }
    }

    fun deleteRegistryCred(hostPort: String) {
        scope.launch(Dispatchers.IO) {
            runCatching { secrets.deleteRegistryCredential(hostPort) }
            refreshConfigs()
            stateFlow.update { it.copy(statusBanner = "Removed Keystore login for '$hostPort'") }
        }
    }

    fun pullOciImage(rawRef: String) {
        if (pullImageJob?.isActive == true) {
            stateFlow.update { it.withBanner("An image pull is already in progress.") }
            return
        }
        pullImageJob = scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.copy(
                    busy = true,
                    busyProgress = 0.02f,
                    busyLabel = "Pulling '$rawRef'...",
                    canCancelBusy = true,
                    statusBanner = "Pulling OCI image '$rawRef'...",
                )
            }
            try {
                val record = runInterruptible(Dispatchers.IO) {
                    registryClientFactory().pullImage(rawRef) { progress ->
                        stateFlow.update { cur ->
                            cur.copy(
                                busyProgress = parseOciPullProgress(progress, cur.busyProgress),
                                busyLabel = progress,
                                statusBanner = progress,
                            )
                        }
                    }
                }
                refreshConfigs()
                stateFlow.update {
                    it.withBanner(
                        "Pulled '${record.reference}' (${record.layerDigests.size} layers, ${record.arch})",
                        busy = false,
                    )
                }
            } catch (e: Throwable) {
                if (e is Error && e !is AssertionError) throw e
                val msg = if (e is CancellationException || e is InterruptedIOException) {
                    "Image pull cancelled"
                } else {
                    "OCI pull failed: ${e.message}"
                }
                stateFlow.update { it.withBanner(msg, busy = false) }
            } finally {
                pullImageJob = null
            }
        }
    }

    fun importOciArchiveViaSaf(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Importing docker save / oci-archive via SAF...") }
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
                    registryClientFactory().importArchiveTar(stream, displayName) { progress ->
                        stateFlow.update { it.copy(statusBanner = progress) }
                    }
                }
                refreshConfigs()
                stateFlow.update {
                    it.copy(
                        busy = false,
                        statusBanner = "Imported OCI image '${record.reference}' (${record.layerDigests.size} layers)",
                    )
                }
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "OCI archive import failed: ${e.message}") }
            }
        }
    }

    fun deleteOciImage(id: String) {
        scope.launch(Dispatchers.IO) {
            vault.deleteOciImage(id)
            refreshConfigs()
            stateFlow.update { it.withBanner("Removed image & pruned unused layers") }
        }
    }

    fun createNamedVolume(name: String, sizeGb: Int = 1) {
        if (!daemon.isConnected) {
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Creating Named Volume '$name' (${sizeGb}GB sparse ext4)...") }
            var createdName: String? = null
            try {
                val vol = vault.allocateNamedVolume(name, sizeGb)
                createdName = vol.name
                daemon.formatVolume(vol.name, vol.imagePath)
                refreshConfigs()
                stateFlow.update { it.withBanner("Volume '${vol.name}' ready (${vol.sizeGb}GB)", busy = false) }
            } catch (e: Exception) {
                createdName?.let { runCatching { vault.deleteNamedVolume(it) } }
                refreshConfigs()
                stateFlow.update { it.withBanner("Volume create failed: ${e.message}", busy = false) }
            }
        }
    }

    fun deleteNamedVolume(name: String) {
        scope.launch(Dispatchers.IO) {
            val refs = vault.listOciContainers().filter { ct -> ct.volumes.any { it.volumeName == name } }
            if (refs.isNotEmpty()) {
                val names = refs.joinToString(", ") { it.name }
                stateFlow.update {
                    it.withBanner("Volume '$name' is in use by: $names")
                }
                return@launch
            }
            vault.deleteNamedVolume(name)
            refreshConfigs()
            stateFlow.update { it.withBanner("Deleted volume '$name'") }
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
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Provisioning OCI container from ${image.reference}...") }
            var createdId: Int? = null
            try {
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
                if (secretEnv.isNotEmpty()) secrets.setContainerSecrets(cfg.id, secretEnv)
                stateFlow.update { it.copy(statusBanner = "Formatting ext4 -b 4096 for '${cfg.name}'...") }
                daemon.formatExt4(cfg.imagePath, cfg.name)

                stateFlow.update {
                    it.copy(statusBanner = "Applying ${image.layerDigests.size} verified OCI layers (UID ${cfg.ociUidBase}..${cfg.ociUidBase + 99})...")
                }
                val layerPairs = image.layerDigests.map { dig ->
                    val bf = vault.ociBlobFile(dig)
                    if (!bf.exists()) throw IllegalStateException("Missing cached OCI blob $dig — re-pull image")
                    dig to bf.absolutePath
                }
                daemon.applyOciLayers(cfg.imagePath, layerPairs, cfg.id, cfg.ociUidBase)

                stateFlow.update { it.copy(statusBanner = "Starting OCI container '${cfg.name}' (${cfg.networkMode})...") }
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
                stateFlow.update {
                    it.copy(statusBanner = "OCI container '${cfg.name}' running (UID block ${cfg.ociUidBase}..${cfg.ociUidBase + 99})")
                }
                refreshDaemonState()
            } catch (e: Exception) {
                createdId?.let {
                    runCatching { daemon.stopInstance(it) }
                    runCatching { secrets.deleteContainerSecrets(it) }
                    runCatching { vault.deleteOciContainerFiles(it) }
                }
                refreshConfigs()
                stateFlow.update { it.copy(busy = false, statusBanner = "OCI run failed: ${e.message}") }
            }
        }
    }

    fun updateOciContainer(updated: OciContainerConfig, secretEnv: Map<String, String>, restartNow: Boolean) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Saving OCI config for '${updated.name}'...") }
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
                    stateFlow.update { it.copy(statusBanner = "Updated & restarted '${cleanCfg.name}' (rootfs & volumes preserved)") }
                    refreshDaemonState()
                } else {
                    refreshConfigs()
                    stateFlow.update {
                        it.copy(busy = false, statusBanner = "Saved config for '${cleanCfg.name}' (takes effect on next Start)")
                    }
                }
            } catch (e: Exception) {
                stateFlow.update { it.copy(busy = false, statusBanner = "OCI update failed: ${e.message}") }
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
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.copy(busy = true, statusBanner = "Recreating rootfs of '${cfg.name}' from ${newImage.reference} (keeping Named Volumes)...")
            }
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

                daemon.formatExt4(cfg.imagePath, cfg.name)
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
                    stateFlow.update { it.copy(statusBanner = "Upgraded '${updated.name}' -> ${newImage.reference} (Named Volumes preserved!)") }
                    refreshDaemonState()
                } else {
                    vault.setOciContainerManuallyStopped(updated.id, true)
                    refreshConfigs()
                    stateFlow.update { it.copy(busy = false, statusBanner = "Recreated rootfs for '${updated.name}' (${newImage.reference})") }
                }
            } catch (e: Exception) {
                if (rootfsStaged) vault.rollbackRecreateOciRootfs(cfg.id, backupFile)
                refreshDaemonState()
                stateFlow.update { it.copy(busy = false, statusBanner = "OCI recreate failed (original rootfs preserved): ${e.message}") }
            }
        }
    }

    fun startOciContainer(cfg: OciContainerConfig) {
        if (!daemon.isConnected) {
            stateFlow.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Starting OCI '${cfg.name}'...") }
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
            stateFlow.update { it.withBanner("OCI container '${cfg.name}' started") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner("OCI start failed: ${e.message}", busy = false) }
            }
        }
    }

    fun restartOciContainer(cfg: OciContainerConfig) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner("Connect to background service first.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Restarting '${cfg.name}'...") }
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
                stateFlow.update { it.withBanner("Restarted '${cfg.name}'") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner("Restart failed: ${e.message}", busy = false) }
            }
        }
    }

    fun stopOciContainer(id: Int) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.copy(busy = true, statusBanner = "Stopping container #$id...") }
            closePtyIfAttached(id)
            try {
                vault.setOciContainerManuallyStopped(id, true)
                daemon.stopInstance(id)
                stateFlow.update { it.withBanner("Container #$id stopped") }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner("Container stop failed: ${e.message}", busy = false) }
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
            stateFlow.update { it.withBanner("Deleted container #$id") }
        }
    }

    fun exportOciLogsViaSaf(id: Int, uri: Uri) {
        scope.launch(Dispatchers.IO) {
            try {
                val f = vault.ociLogFile(id)
                val text = if (f.exists()) f.readText(Charsets.UTF_8) else "(no logs recorded yet)\n"
                val os = app.contentResolver.openOutputStream(uri, "w")
                    ?: throw IllegalStateException("Cannot open SAF output stream")
                os.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                stateFlow.update { it.withBanner("Exported logs for #$id (${text.length} bytes)") }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner("Log export failed: ${e.message}") }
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
                }.getOrElse { "(cannot read log: ${it.message})" }
            } else {
                "(no logs recorded yet)"
            }
            stateFlow.update { it.copy(ociLogContainerId = id, ociLogText = txt.ifBlank { "(empty log)" }) }
        }
    }

    fun closeOciLogs() {
        stateFlow.update { it.copy(ociLogContainerId = null, ociLogText = "") }
    }
}
