package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.OciComposeParser
import io.github.beingnoability.aegisbox.core.OciRegistryClient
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
import java.io.InterruptedIOException

/**
 * Owns Opt-In Pod lifecycle, multi-service `compose.yaml` deployment, OCI image pull/archive
 * import/delete, HTTPS mirror config, and Hardware Keystore registry credentials for [OciController].
 */
internal class OciPodRegistryController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val secrets: SecretVault,
    private val registryClientFactory: () -> OciRegistryClient,
    private val dnsPortProvider: () -> Int,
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

    private fun resolvePodDisplayName(podId: String): String =
        stateFlow.value.ociPods.firstOrNull { it.podId == podId }?.name?.takeIf { it.isNotBlank() }
            ?: vault.listOciPods().firstOrNull { it.podId == podId }?.name?.takeIf { it.isNotBlank() }
            ?: podId.removePrefix("pod_")

    fun ensurePodRunning(podId: String, podName: String? = null) {
        val live = runCatching { daemon.listPods() }.getOrDefault(emptyList())
        if (live.any { it.podId == podId }) return
        val resolvedName = podName?.takeIf { it.isNotBlank() } ?: resolvePodDisplayName(podId)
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
        val displayName = resolvePodDisplayName(podId)
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_pod_starting, displayName)) }
            try {
                val podRec = vault.listOciPods().firstOrNull { it.podId == podId }
                val allMembers = vault.listOciContainers().filter { it.podId == podId }
                if (allMembers.isEmpty()) throw IllegalStateException("Pod '$displayName' has no member containers")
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
                    it.withBanner(
                        UiText.Res(R.string.msg_oci_pod_online, displayName, startedCount, orderedMembers.size),
                        busy = false,
                    )
                }
                refreshDaemonState()
            } catch (e: Exception) {
                refreshDaemonState()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_start_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun stopPod(podId: String) {
        val displayName = resolvePodDisplayName(podId)
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_pod_stopping, displayName)) }
            try {
                val members = vault.listOciContainers().filter { it.podId == podId }
                for (m in members) {
                    closePtyIfAttached(m.id)
                    vault.setOciContainerManuallyStopped(m.id, true)
                }
                daemon.stopPod(podId)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_stopped, displayName), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_stop_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deletePod(podId: String) {
        val displayName = resolvePodDisplayName(podId)
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_oci_pod_deleting, displayName)) }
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
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_oci_pod_deleted, displayName), busy = false) }
        }
    }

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
}
