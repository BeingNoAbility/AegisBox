package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.net.ConnectivityManager
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AegisAppContainer
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DistroMirrorApplier
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.DistroMirrorSpeedTester
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.MirrorProbeCandidate
import io.github.beingnoability.aegisbox.core.MirrorProbeResult
import io.github.beingnoability.aegisbox.core.MirrorSpeedCacheKey
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated speed-test UI state so incremental per-mirror latency updates never force
 * unrelated tabs or cards to recompose.
 */
data class DistroMirrorSpeedUiState(
    val scopeKey: String = "",
    val testing: Boolean = false,
    val results: Map<String, MirrorProbeResult> = emptyMap(),
    val rankedIds: List<String> = emptyList(),
    val fastestId: String? = null,
)

/**
 * Owns first-party distribution mirror preferences, low-data parallel speed testing with
 * network-aware 10-minute in-memory caching, and live/deferred guest package-source application.
 */
internal class DistroMirrorController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val container: AegisAppContainer,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val refreshConfigs: () -> Unit,
) {
    private val _speedState = MutableStateFlow(DistroMirrorSpeedUiState())
    val speedState: StateFlow<DistroMirrorSpeedUiState> = _speedState.asStateFlow()

    @Volatile
    private var speedTestJob: Job? = null
    private val activeRunId = AtomicLong(0L)
    private val applyJobs = ConcurrentHashMap<Int, Job>()

    private fun activeNetworkFingerprint(): String {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val handle = runCatching { cm?.activeNetwork?.networkHandle ?: 0L }.getOrDefault(0L)
        val vpn = runCatching { container.vpnProxy.isAndroidVpnActive() }.getOrDefault(false)
        return "$handle:$vpn"
    }

    private fun scopeKeyFor(distroId: String?): String =
        distroId?.takeIf { it.isNotBlank() } ?: "global"

    private fun buildRanking(results: Map<String, MirrorProbeResult>): Pair<List<String>, String?> {
        val sorted = results.values
            .filter { it.mirrorId != DistroMirrorCatalog.ID_CUSTOM }
            .sortedWith(
                compareBy<MirrorProbeResult> { !it.reachable }
                    .thenBy { it.scoreMs }
                    .thenBy { it.ttfbMs }
            )
        val rankedIds = sorted.map { it.mirrorId }
        val fastest = sorted.firstOrNull { it.reachable }?.mirrorId
        return rankedIds to fastest
    }

    /** Load previously cached speed-test results for the active network without triggering any traffic. */
    fun loadCachedSpeedResults(distroId: String?) {
        val sk = scopeKeyFor(distroId)
        val key = MirrorSpeedCacheKey(sk, vault.deviceArch(), activeNetworkFingerprint())
        val cached = container.mirrorSpeedCache.get(key)
        if (cached != null) {
            val (ranked, fastest) = buildRanking(cached)
            _speedState.value = DistroMirrorSpeedUiState(
                scopeKey = sk,
                testing = false,
                results = cached,
                rankedIds = ranked,
                fastestId = fastest,
            )
        } else if (_speedState.value.scopeKey != sk) {
            _speedState.value = DistroMirrorSpeedUiState(scopeKey = sk)
        }
    }

    fun cancelSpeedTest() {
        activeRunId.incrementAndGet()
        speedTestJob?.cancel()
        speedTestJob = null
        _speedState.update { if (it.testing) it.copy(testing = false) else it }
    }

    /**
     * Run a user-initiated parallel speed test across all eligible mirrors for [distroId]
     * (or global built-in presets when [distroId] is null) plus an optional validated [customUrl].
     * Updates row badges in-place while running and applies ranking once the batch completes.
     */
    fun runSpeedTest(distroId: String?, customUrl: String = "") {
        speedTestJob?.cancel()
        val sk = scopeKeyFor(distroId)
        val arch = vault.deviceArch()
        val netFp = activeNetworkFingerprint()
        val presets = if (distroId != null) {
            DistroMirrorCatalog.presetsForDistro(distroId, arch)
        } else {
            DistroMirrorCatalog.PRESETS
        }
        val candidates = buildList {
            for (p in presets) {
                val url = if (distroId != null) {
                    DistroMirrorCatalog.probeUrlForPreset(p, distroId, arch)
                } else {
                    DistroMirrorCatalog.probeUrlForGlobalPreset(p, arch)
                }
                if (url != null) {
                    add(MirrorProbeCandidate(mirrorId = p.id, probeUrl = url, isCustom = false))
                }
            }
            if (distroId != null && customUrl.isNotBlank()) {
                DistroMirrorCatalog.normalizeAndValidateCustomUrl(customUrl).getOrNull()?.let { valid ->
                    add(
                        MirrorProbeCandidate(
                            mirrorId = DistroMirrorCatalog.ID_CUSTOM,
                            probeUrl = DistroMirrorCatalog.probeUrlForBase(valid, distroId, arch),
                            isCustom = true,
                        )
                    )
                }
            }
        }
        if (candidates.isEmpty()) return

        val runId = activeRunId.incrementAndGet()
        _speedState.value = DistroMirrorSpeedUiState(
            scopeKey = sk,
            testing = true,
            results = emptyMap(),
            rankedIds = emptyList(),
            fastestId = null,
        )

        speedTestJob = scope.launch(Dispatchers.IO) {
            try {
                val allResults = DistroMirrorSpeedTester.probeAll(
                    candidates = candidates,
                    onSingleResult = { res ->
                        if (activeRunId.get() != runId) return@probeAll
                        _speedState.update { cur ->
                            if (cur.scopeKey != sk) cur
                            else cur.copy(results = cur.results + (res.mirrorId to res))
                        }
                    },
                )
                if (activeRunId.get() != runId) return@launch
                val cacheable = allResults.filterKeys { it != DistroMirrorCatalog.ID_CUSTOM }
                container.mirrorSpeedCache.put(MirrorSpeedCacheKey(sk, arch, netFp), cacheable)
                val (ranked, fastest) = buildRanking(allResults)
                _speedState.update { cur ->
                    if (cur.scopeKey != sk || activeRunId.get() != runId) cur
                    else cur.copy(
                        testing = false,
                        results = allResults,
                        rankedIds = ranked,
                        fastestId = fastest,
                    )
                }
            } catch (_: CancellationException) {
                if (activeRunId.get() == runId) {
                    _speedState.update { cur ->
                        if (cur.scopeKey == sk) cur.copy(testing = false) else cur
                    }
                }
            } finally {
                if (activeRunId.get() == runId) {
                    speedTestJob = null
                }
            }
        }
    }

    fun setDefaultDistroMirror(mirrorId: String) {
        val safe = DistroMirrorCatalog.normalizePresetId(mirrorId)
        vault.updateVaultSettings { it.copy(defaultDistroMirrorId = safe) }
        refreshConfigs()
        val preset = DistroMirrorCatalog.presetById(safe) ?: DistroMirrorCatalog.OFFICIAL
        val locales = app.resources.configuration.locales
        val zh = !locales.isEmpty && locales[0]?.language.equals("zh", ignoreCase = true) == true
        stateFlow.update {
            it.withBanner(UiText.Res(R.string.msg_mirror_default_saved, preset.localizedName(zh)))
        }
    }

    fun setInstanceMirror(cfg: InstanceConfig, mirrorId: String, customUrl: String = "") {
        if (cfg.id in container.activeMaintenanceIds) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_mirror_busy_installing, cfg.name)) }
            return
        }
        val cleanId = mirrorId.trim().lowercase()
        val validatedCustom = if (cleanId == DistroMirrorCatalog.ID_CUSTOM) {
            val res = DistroMirrorCatalog.normalizeAndValidateCustomUrl(customUrl)
            if (res.isFailure) {
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.mirror_custom_err_invalid))
                }
                return
            }
            res.getOrThrow()
        } else {
            ""
        }

        vault.updateInstanceMirror(
            id = cfg.id,
            packageMirrorId = cleanId,
            customMirrorUrl = validatedCustom,
            appliedMirrorKey = "",
        )
        refreshConfigs()

        val live = stateFlow.value.liveStatuses[cfg.id]
        val isRunning = live != null && live.state == "Running"
        val isFrozen = live != null && live.state.equals("frozen", ignoreCase = true)

        if (isRunning && daemon.isConnected) {
            applyJobs.remove(cfg.id)?.cancel()
            lateinit var job: Job
            job = scope.launch(Dispatchers.IO) {
                try {
                    val freshCfg = vault.listConfigs().firstOrNull { it.id == cfg.id } ?: return@launch
                    val ok = DistroMirrorApplier.syncInstanceMirrorIfNeeded(daemon, vault, freshCfg)
                    refreshConfigs()
                    val msg = if (ok) {
                        UiText.Res(R.string.msg_mirror_applied_live, cfg.name)
                    } else {
                        UiText.Res(R.string.msg_mirror_apply_failed, cfg.name)
                    }
                    stateFlow.update { it.withBanner(msg) }
                } finally {
                    applyJobs.remove(cfg.id, job)
                }
            }
            applyJobs[cfg.id] = job
        } else if (isFrozen) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_mirror_saved_on_resume, cfg.name)) }
        } else {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_mirror_saved_next_start, cfg.name)) }
        }
    }
}
