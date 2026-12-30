package io.github.beingnoability.aegisbox.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.coroutineContext
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

data class MirrorProbeCandidate(
    val mirrorId: String,
    val probeUrl: String,
    val isCustom: Boolean = false,
)

data class MirrorProbeResult(
    val mirrorId: String,
    val probeUrl: String,
    val reachable: Boolean,
    val ttfbMs: Long = Long.MAX_VALUE,
    val throughputMBps: Double? = null,
    val bytesRead: Int = 0,
    val scoreMs: Double = Double.POSITIVE_INFINITY,
    val httpStatus: Int? = null,
    val errorDetail: String? = null,
)

data class MirrorSpeedCacheKey(
    val scopeKey: String,
    val arch: String,
    val networkFingerprint: String,
)

/**
 * Process-scoped in-memory speed-test cache (10-minute TTL, invalidated automatically on
 * Wi-Fi/cellular/VPN network handle changes; never written to disk).
 */
class MirrorSpeedCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val DEFAULT_TTL_MS = 10L * 60L * 1000L // 10 minutes
    }

    private data class Entry(
        val timestampMs: Long,
        val results: Map<String, MirrorProbeResult>,
    )

    private val entries = ConcurrentHashMap<MirrorSpeedCacheKey, Entry>()

    fun get(key: MirrorSpeedCacheKey): Map<String, MirrorProbeResult>? {
        val entry = entries[key] ?: return null
        if (clockMs() - entry.timestampMs > ttlMs) {
            entries.remove(key, entry)
            return null
        }
        return entry.results
    }

    fun put(key: MirrorSpeedCacheKey, results: Map<String, MirrorProbeResult>) {
        if (results.isEmpty()) return
        entries[key] = Entry(clockMs(), results)
    }

    fun clear() {
        entries.clear()
    }
}

/**
 * Low-data parallel mirror speed tester using `GET` + `Range: bytes=0-262143` (256 KiB hard read cap)
 * against real distribution repository index files.
 *
 * - Bounded concurrency = 4, per-mirror connect 4s / read 5s / total 6s.
 * - Disconnects active sockets immediately on coroutine cancellation.
 * - Rejects `text/html*` SPA/captive-portal 200 responses and validates every redirect hop via [SafeHttpsClient].
 * - Ranks reachable mirrors by equivalent 5 MiB download time (`ttfbMs + 5_000_000 / bytesPerMs`),
 *   balancing metadata latency and bulk desktop-package bandwidth.
 */
object DistroMirrorSpeedTester {
    const val PROBE_MAX_BYTES = 262_144 // 256 KiB cap per mirror (< 2 MiB across full mirror list)
    const val MIN_BYTES_FOR_THROUGHPUT = 16_384 // 16 KiB floor before reporting MB/s
    const val MIN_TRANSFER_MS = 15L
    const val MAX_CONCURRENCY = 4
    const val CONNECT_TIMEOUT_MS = 4_000
    const val READ_TIMEOUT_MS = 5_000
    const val TOTAL_TIMEOUT_MS = 6_000L
    const val EQUIV_TRANSFER_BYTES = 5_000_000.0 // 5 MB reference workload for ranking

    fun computeScoreMs(ttfbMs: Long, bytesRead: Int, transferMs: Long): Pair<Double?, Double> {
        val safeTtfb = ttfbMs.coerceAtLeast(1L)
        if (bytesRead >= MIN_BYTES_FOR_THROUGHPUT) {
            val effectiveTransferMs = transferMs.coerceAtLeast(MIN_TRANSFER_MS)
            val bytesPerMs = bytesRead.toDouble() / effectiveTransferMs.toDouble()
            val mbps = (bytesRead.toDouble() / (1024.0 * 1024.0)) / (effectiveTransferMs.toDouble() / 1000.0)
            val score = safeTtfb.toDouble() + (EQUIV_TRANSFER_BYTES / bytesPerMs)
            return mbps to score
        }
        // Reachable but tiny payload: rank strictly behind full-throughput hits while keeping TTFB ordering
        return null to (safeTtfb.toDouble() + 50_000.0)
    }

    suspend fun probeSingle(
        candidate: MirrorProbeCandidate,
        resolver: (String) -> Array<InetAddress>? = { h ->
            runCatching { InetAddress.getAllByName(h) }.getOrNull()
        },
        localIpsOverride: Set<IpBytesKey>? = null,
        connectionFactory: (URL) -> HttpURLConnection = { u -> u.openConnection() as HttpURLConnection },
        nanoClock: () -> Long = { System.nanoTime() },
    ): MirrorProbeResult = withContext(Dispatchers.IO) {
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val cancelReg = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { activeConn.getAndSet(null)?.disconnect() }
            }
        }
        try {
            withTimeout(TOTAL_TIMEOUT_MS) {
                val timeoutReg = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        runCatching { activeConn.getAndSet(null)?.disconnect() }
                    }
                }
                try {
                val allowHttpHost = if (!candidate.isCustom &&
                    candidate.probeUrl.startsWith("${DistroMirrorCatalog.OFFICIAL_ARCH_ARM_BASE}/")
                ) {
                    DistroMirrorCatalog.OFFICIAL_ARCH_ARM_HOST
                } else {
                    null
                }
                val tStartNs = nanoClock()
                val resp = SafeHttpsClient.openVerifiedConnection(
                    urlStr = candidate.probeUrl,
                    method = "GET",
                    connectTimeoutMs = CONNECT_TIMEOUT_MS,
                    readTimeoutMs = READ_TIMEOUT_MS,
                    rangeHeader = "bytes=0-${PROBE_MAX_BYTES - 1}",
                    allowPrivateInitialHost = candidate.isCustom,
                    allowHttpForExactHost = allowHttpHost,
                    rejectHtmlContentType = true,
                    resolver = resolver,
                    localIpsOverride = localIpsOverride,
                    connectionFactory = connectionFactory,
                    onActiveConnection = { activeConn.set(it) },
                )
                val tHeaderNs = nanoClock()
                val ttfbMs = ((tHeaderNs - tStartNs) / 1_000_000L).coerceAtLeast(1L)

                if (resp.responseCode != 200 && resp.responseCode != 206) {
                    return@withTimeout MirrorProbeResult(
                        mirrorId = candidate.mirrorId,
                        probeUrl = candidate.probeUrl,
                        reachable = false,
                        ttfbMs = ttfbMs,
                        httpStatus = resp.responseCode,
                        errorDetail = "HTTP ${resp.responseCode}",
                    )
                }

                var totalRead = 0
                val buf = ByteArray(16_384)
                resp.connection.inputStream.use { inp ->
                    while (totalRead < PROBE_MAX_BYTES && isActive) {
                        val toRead = minOf(buf.size, PROBE_MAX_BYTES - totalRead)
                        val n = inp.read(buf, 0, toRead)
                        if (n <= 0) break
                        totalRead += n
                    }
                }
                val tEndNs = nanoClock()
                val transferMs = ((tEndNs - tHeaderNs) / 1_000_000L).coerceAtLeast(1L)
                if (totalRead <= 0) {
                    return@withTimeout MirrorProbeResult(
                        mirrorId = candidate.mirrorId,
                        probeUrl = candidate.probeUrl,
                        reachable = false,
                        ttfbMs = ttfbMs,
                        httpStatus = resp.responseCode,
                        errorDetail = "Empty response",
                    )
                }
                val (mbps, score) = computeScoreMs(ttfbMs, totalRead, transferMs)
                MirrorProbeResult(
                    mirrorId = candidate.mirrorId,
                    probeUrl = candidate.probeUrl,
                    reachable = true,
                    ttfbMs = ttfbMs,
                    throughputMBps = mbps,
                    bytesRead = totalRead,
                    scoreMs = score,
                    httpStatus = resp.responseCode,
                )
                } finally {
                    timeoutReg?.dispose()
                }
            }
        } catch (ce: CancellationException) {
            runCatching { activeConn.getAndSet(null)?.disconnect() }
            if (ce is kotlinx.coroutines.TimeoutCancellationException) {
                MirrorProbeResult(
                    mirrorId = candidate.mirrorId,
                    probeUrl = candidate.probeUrl,
                    reachable = false,
                    errorDetail = "Timeout",
                )
            } else {
                throw ce
            }
        } catch (t: Exception) {
            MirrorProbeResult(
                mirrorId = candidate.mirrorId,
                probeUrl = candidate.probeUrl,
                reachable = false,
                errorDetail = t.message?.take(80) ?: t.javaClass.simpleName,
            )
        } finally {
            cancelReg?.dispose()
            runCatching { activeConn.getAndSet(null)?.disconnect() }
        }
    }

    suspend fun probeAll(
        candidates: List<MirrorProbeCandidate>,
        onSingleResult: (MirrorProbeResult) -> Unit = {},
        resolver: (String) -> Array<InetAddress>? = { h ->
            runCatching { InetAddress.getAllByName(h) }.getOrNull()
        },
        localIpsOverride: Set<IpBytesKey>? = null,
        connectionFactory: (URL) -> HttpURLConnection = { u -> u.openConnection() as HttpURLConnection },
    ): Map<String, MirrorProbeResult> = coroutineScope {
        val sem = Semaphore(MAX_CONCURRENCY)
        val jobs = candidates.map { cand ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val res = probeSingle(
                        candidate = cand,
                        resolver = resolver,
                        localIpsOverride = localIpsOverride,
                        connectionFactory = connectionFactory,
                    )
                    onSingleResult(res)
                    cand.mirrorId to res
                }
            }
        }
        jobs.awaitAll().toMap()
    }
}
