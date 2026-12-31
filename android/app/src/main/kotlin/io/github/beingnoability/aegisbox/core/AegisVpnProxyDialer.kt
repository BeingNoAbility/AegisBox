package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal enum class DialFailureKind(
    val token: String, val httpStatus: String, val socks5Reply: Int, val precedence: Int,
) {
    POLICY_BLOCKED("policy_blocked", "403 Forbidden", 0x02, 8),
    CONNECT_REFUSED("connect_refused", "502 Bad Gateway", 0x05, 7),
    CONNECT_TIMEOUT("connect_timeout", "504 Gateway Timeout", 0x06, 6),
    HOST_UNREACHABLE("host_unreachable", "502 Bad Gateway", 0x04, 5),
    NET_UNREACHABLE("net_unreachable", "502 Bad Gateway", 0x03, 4),
    DNS_FAILED("dns_failed", "502 Bad Gateway", 0x04, 3),
    PROXY_STOPPED("proxy_stopped", "503 Service Unavailable", 0x01, 2),
    IO_ERROR("io_error", "502 Bad Gateway", 0x01, 1),
}

internal class ProxyDialException(
    val kind: DialFailureKind, message: String,
    val attemptCount: Int = 0, val elapsedMs: Long = 0L, cause: Throwable? = null,
) : IOException(message, cause)

internal interface DialNetwork {
    val handle: Long
    fun getAllByName(host: String): Array<InetAddress>
    fun bindSocket(socket: Socket)
}

private class AndroidDialNetwork(private val net: Network) : DialNetwork {
    override val handle: Long get() = net.networkHandle
    override fun getAllByName(host: String): Array<InetAddress> = net.getAllByName(host)
    override fun bindSocket(socket: Socket) { runCatching { net.bindSocket(socket) } }
}

/**
 * RFC 8305-inspired concurrent Happy Eyeballs dialer for [AegisVpnProxy] with anti-SSRF
 * batch validation (including Aegis TUN subnet protection), bounded daemon concurrency,
 * single transient DNS retry, and redacted structured diagnostics.
 */
internal class AegisVpnProxyDialer internal constructor(
    private val running: AtomicBoolean,
    private val activeSockets: MutableSet<Socket>,
    private val activeNetworkProvider: () -> DialNetwork?,
    private val fallbackResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    private val socketFactory: () -> Socket = { Socket() },
    private val localIpsOverride: Set<IpBytesKey>? = null,
    private val staggerDelayMs: Long = STAGGER_DELAY_MS,
    private val singleAttemptConnectTimeoutMs: Long = SINGLE_ATTEMPT_CONNECT_TIMEOUT_MS,
    private val perAttemptConnectTimeoutMs: Long = PER_ATTEMPT_CONNECT_TIMEOUT_MS,
    private val totalDialDeadlineMs: Long = TOTAL_DIAL_DEADLINE_MS,
    private val dnsRetryBackoffMs: Long = DNS_RETRY_BACKOFF_MS,
    private val dnsRetryMinRemainingMs: Long = DNS_RETRY_MIN_REMAINING_MS,
    private val maxConcurrentAttempts: Int = MAX_CONCURRENT_ATTEMPTS_PER_DIAL,
    private val racePermits: Semaphore = Semaphore(GLOBAL_RACE_PERMITS),
    private val failureLogger: ((String) -> Unit)? = null,
) : AutoCloseable {

    constructor(context: Context, running: AtomicBoolean, activeSockets: MutableSet<Socket>) : this(
        running = running,
        activeSockets = activeSockets,
        activeNetworkProvider = {
            context.getSystemService(ConnectivityManager::class.java)?.activeNetwork?.let(::AndroidDialNetwork)
        },
    )

    companion object {
        private const val LOG_TAG = "AegisVpnProxy"
        const val ERROR_HEADER_NAME = "X-Aegis-Proxy-Error"
        const val MAX_CANDIDATE_ADDRS = 8
        const val SINGLE_ATTEMPT_CONNECT_TIMEOUT_MS = 8_000L
        const val STAGGER_DELAY_MS = 250L
        const val PER_ATTEMPT_CONNECT_TIMEOUT_MS = 5_000L
        const val TOTAL_DIAL_DEADLINE_MS = 12_000L
        const val MAX_CONCURRENT_ATTEMPTS_PER_DIAL = 3
        const val DNS_RETRY_BACKOFF_MS = 180L
        const val DNS_RETRY_MIN_REMAINING_MS = 1_500L
        const val GLOBAL_RACE_PERMITS = 96
        private const val MAX_DIAL_POOL_THREADS = 64

        private val CANCELLED = Any()
        private val threadSeq = AtomicInteger(0)
        private val NXDOMAIN_TOKENS = arrayOf(
            "eai_noname", "eai_nodata", "no address associated with hostname",
            "name or service not known", "nodename nor servname",
        )
        private val TRANSIENT_DNS_TOKENS = arrayOf("eai_again", "eai_fail", "try again", "temporary")

        private data class OsErrnoTable(
            val eaiAgain: Int = 0, val eaiFail: Int = 0, val eaiNoname: Int = 0, val eaiNodata: Int = 0,
            val econnrefused: Int = 0, val etimedout: Int = 0, val ehostunreach: Int = 0,
            val enetunreach: Int = 0, val enetdown: Int = 0,
        )

        private val osErrno: OsErrnoTable by lazy {
            try {
                OsErrnoTable(
                    OsConstants.EAI_AGAIN, OsConstants.EAI_FAIL, OsConstants.EAI_NONAME, OsConstants.EAI_NODATA,
                    OsConstants.ECONNREFUSED, OsConstants.ETIMEDOUT, OsConstants.EHOSTUNREACH,
                    OsConstants.ENETUNREACH, OsConstants.ENETDOWN,
                )
            } catch (_: Throwable) { OsErrnoTable() }
        }

        fun writeHttpDialFailure(out: OutputStream, err: ProxyDialException) {
            AegisVpnProxyHttp.sendHttpStatus(out, err.kind.httpStatus, mapOf(ERROR_HEADER_NAME to err.kind.token))
        }

        /** Interleave resolved addresses IPv4-first, deduplicating raw bytes and capping at [maxCandidates]. */
        fun orderCandidates(addrs: Array<InetAddress>, maxCandidates: Int = MAX_CANDIDATE_ADDRS): List<InetAddress> {
            if (addrs.isEmpty() || maxCandidates <= 0) return emptyList()
            val seen = HashSet<IpBytesKey>(addrs.size * 2)
            val v4 = ArrayList<InetAddress>(addrs.size)
            val v6 = ArrayList<InetAddress>(addrs.size)
            for (addr in addrs) {
                if (!seen.add(IpBytesKey(addr.address))) continue
                if (addr is Inet4Address) v4.add(addr) else v6.add(addr)
            }
            val out = ArrayList<InetAddress>(minOf(v4.size + v6.size, maxCandidates))
            var i = 0; var j = 0
            while (out.size < maxCandidates && (i < v4.size || j < v6.size)) {
                if (i < v4.size) out.add(v4[i++])
                if (out.size < maxCandidates && j < v6.size) out.add(v6[j++])
            }
            return out
        }

        internal fun pickHigherPrecedence(current: DialFailureKind?, candidate: DialFailureKind): DialFailureKind =
            if (current == null || candidate.precedence > current.precedence) candidate else current

        internal fun isTransientDnsError(err: Throwable): Boolean {
            val e = osErrno
            var sawTransient = false
            for (cur in causeChain(err)) {
                val gaiCode = if (cur.javaClass.name == "android.system.GaiException") {
                    runCatching { cur.javaClass.getField("error").getInt(cur) }.getOrDefault(0)
                } else 0
                if (gaiCode != 0) {
                    if ((e.eaiNoname != 0 && gaiCode == e.eaiNoname) || (e.eaiNodata != 0 && gaiCode == e.eaiNodata)) return false
                    if ((e.eaiAgain != 0 && gaiCode == e.eaiAgain) || (e.eaiFail != 0 && gaiCode == e.eaiFail)) sawTransient = true
                }
                if (cur is SocketTimeoutException) sawTransient = true
                val msg = cur.message?.lowercase(Locale.US).orEmpty()
                if (NXDOMAIN_TOKENS.any(msg::contains)) return false
                if (TRANSIENT_DNS_TOKENS.any(msg::contains)) sawTransient = true
            }
            return sawTransient
        }

        internal fun classifyConnectError(err: Throwable): DialFailureKind {
            if (err is ProxyDialException) return err.kind
            if (err is SecurityException) return DialFailureKind.POLICY_BLOCKED
            val chain = causeChain(err)
            val e = osErrno
            for (cur in chain) {
                if (cur is ErrnoException && cur.errno != 0) {
                    when (cur.errno) {
                        e.econnrefused -> return DialFailureKind.CONNECT_REFUSED
                        e.etimedout -> return DialFailureKind.CONNECT_TIMEOUT
                        e.ehostunreach -> return DialFailureKind.HOST_UNREACHABLE
                        e.enetunreach, e.enetdown -> return DialFailureKind.NET_UNREACHABLE
                    }
                }
            }
            for (cur in chain) {
                if (cur is SocketTimeoutException) return DialFailureKind.CONNECT_TIMEOUT
                val msg = cur.message?.lowercase(Locale.US).orEmpty()
                when {
                    msg.contains("econnrefused") || msg.contains("connection refused") -> return DialFailureKind.CONNECT_REFUSED
                    msg.contains("etimedout") || msg.contains("timed out") -> return DialFailureKind.CONNECT_TIMEOUT
                    msg.contains("enetunreach") || msg.contains("network is unreachable") ||
                        msg.contains("network unreachable") || msg.contains("enetdown") -> return DialFailureKind.NET_UNREACHABLE
                    msg.contains("ehostunreach") || msg.contains("no route to host") ||
                        msg.contains("host is unreachable") || msg.contains("host unreachable") -> return DialFailureKind.HOST_UNREACHABLE
                }
            }
            for (cur in chain) {
                when (cur) {
                    is NoRouteToHostException -> return DialFailureKind.HOST_UNREACHABLE
                    is ConnectException -> return DialFailureKind.CONNECT_REFUSED
                    is UnknownHostException -> return DialFailureKind.DNS_FAILED
                }
            }
            return DialFailureKind.IO_ERROR
        }

        private fun causeChain(err: Throwable): List<Throwable> = buildList(4) {
            var cur: Throwable? = err
            while (cur != null && size < 16) {
                add(cur)
                cur = cur.cause?.takeIf { it !== cur }
            }
        }
    }

    private data class ResolvedTarget(val network: DialNetwork?, val addrs: Array<InetAddress>)

    private inner class ActiveDial {
        val lock = Object()
        val winnerState = AtomicReference<Any?>(null)
        val inFlightSockets = ConcurrentHashMap.newKeySet<Socket>()
        val attempts = AtomicInteger(0)
        var activeCount = 0
        var nextLaunchNs = 0L
        var bestFailure: DialFailureKind? = null

        fun recordFailure(kind: DialFailureKind) = synchronized(lock) {
            bestFailure = pickHigherPrecedence(bestFailure, kind)
        }

        fun closeInFlightSockets(except: Socket? = null) {
            for (s in inFlightSockets.toList()) {
                if (s !== except && inFlightSockets.remove(s)) {
                    activeSockets.remove(s); closeQuietly(s)
                }
            }
        }

        fun cancel() {
            winnerState.compareAndSet(null, CANCELLED)
            closeInFlightSockets(except = null)
            synchronized(lock) { lock.notifyAll() }
        }
    }

    private val closed = AtomicBoolean(false)
    private val activeDials = ConcurrentHashMap.newKeySet<ActiveDial>()
    private val dialExec = ThreadPoolExecutor(
        0, MAX_DIAL_POOL_THREADS, 30L, TimeUnit.SECONDS, SynchronousQueue(),
        ThreadFactory { r -> Thread(r, "aegis-vpn-dial-${threadSeq.incrementAndGet()}").apply { isDaemon = true } },
    )

    fun isClosed(): Boolean = closed.get()

    override fun close() {
        closed.set(true)
        for (dial in activeDials.toList()) dial.cancel()
        dialExec.shutdownNow()
    }

    fun dial(host: String, port: Int, protocol: String = "unknown"): Socket {
        val startNs = System.nanoTime()
        if (isStopped()) throw failAndLog(protocol, port, DialFailureKind.PROXY_STOPPED, 0, startNs)
        if (port !in 1..65535) throw failAndLog(protocol, port, DialFailureKind.POLICY_BLOCKED, 0, startNs)
        val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
        if (cleanHost.isEmpty()) throw failAndLog(protocol, port, DialFailureKind.POLICY_BLOCKED, 0, startNs)

        val deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(totalDialDeadlineMs)
        val dial = ActiveDial()
        activeDials.add(dial)
        try {
            if (isStopped()) throw failAndLog(protocol, port, DialFailureKind.PROXY_STOPPED, 0, startNs)
            val resolved = try {
                resolveWithShortRetry(dial, cleanHost, deadlineNs)
            } catch (e: ProxyDialException) {
                throw failAndLog(protocol, port, e.kind, 0, startNs, e.cause)
            }
            // Validate ALL resolved addresses BEFORE any connect() or candidate cap.
            for (addr in resolved.addrs) {
                if (LocalNetworkGuard.isDisallowedAddress(
                        addr = addr, blockPrivate = false, blockAegisTunSubnet = true,
                        checkLocalInterfaces = true, localIpsOverride = localIpsOverride,
                    )
                ) {
                    throw failAndLog(protocol, port, DialFailureKind.POLICY_BLOCKED, 0, startNs)
                }
            }
            val candidates = orderCandidates(resolved.addrs, MAX_CANDIDATE_ADDRS)
            if (candidates.isEmpty()) throw failAndLog(protocol, port, DialFailureKind.DNS_FAILED, 0, startNs)

            if (candidates.size == 1) {
                val remMs = remainingDeadlineMs(deadlineNs)
                if (remMs <= 0L) throw failAndLog(protocol, port, DialFailureKind.CONNECT_TIMEOUT, 0, startNs)
                val timeoutMs = minOf(singleAttemptConnectTimeoutMs, remMs).coerceAtLeast(1L).toInt()
                runAttempt(dial, resolved.network, candidates[0], port, timeoutMs, holdsPermit = false, isAsync = false)
            } else {
                raceCandidates(dial, resolved.network, candidates, port, deadlineNs)
            }
            return finalizeDial(dial, protocol, port, startNs, deadlineNs)
        } finally {
            activeDials.remove(dial)
        }
    }

    private fun resolveOnce(net: DialNetwork?, host: String): Array<InetAddress> =
        if (net != null) net.getAllByName(host) else fallbackResolver(host)

    private fun resolveWithShortRetry(dial: ActiveDial, host: String, deadlineNs: Long): ResolvedTarget {
        val net1 = activeNetworkProvider()
        val oldHandle = net1?.handle
        var firstErr: Throwable? = null
        try {
            val addrs = resolveOnce(net1, host)
            if (addrs.isNotEmpty()) return ResolvedTarget(net1, addrs)
        } catch (t: Throwable) { firstErr = t }
        if (isStopped()) throw ProxyDialException(DialFailureKind.PROXY_STOPPED, "Proxy stopped", cause = firstErr)

        val remMs = remainingDeadlineMs(deadlineNs)
        val shouldRetry = remMs >= dnsRetryMinRemainingMs &&
            (oldHandle != activeNetworkProvider()?.handle || (firstErr != null && isTransientDnsError(firstErr)))
        if (!shouldRetry) throw ProxyDialException(DialFailureKind.DNS_FAILED, "DNS resolution failed", cause = firstErr)

        if (dnsRetryBackoffMs > 0L) {
            val sleepMs = minOf(dnsRetryBackoffMs, remainingDeadlineMs(deadlineNs).coerceAtLeast(1L))
            synchronized(dial.lock) { if (!isStopped()) runCatching { dial.lock.wait(sleepMs) } }
        }
        if (isStopped()) throw ProxyDialException(DialFailureKind.PROXY_STOPPED, "Proxy stopped")

        val net2 = activeNetworkProvider()
        try {
            val addrs2 = resolveOnce(net2, host)
            if (addrs2.isNotEmpty()) return ResolvedTarget(net2, addrs2)
        } catch (t: Throwable) {
            val kind = if (isStopped()) DialFailureKind.PROXY_STOPPED else DialFailureKind.DNS_FAILED
            throw ProxyDialException(kind, "DNS retry failed", cause = t)
        }
        throw ProxyDialException(DialFailureKind.DNS_FAILED, "DNS returned empty addresses")
    }

    private fun raceCandidates(
        dial: ActiveDial, net: DialNetwork?, candidates: List<InetAddress>, port: Int, deadlineNs: Long,
    ) {
        var nextIdx = 0
        while (dial.winnerState.get() !is Socket && !isStopped()) {
            val remMs = remainingDeadlineMs(deadlineNs)
            if (remMs <= 0L) break
            var inlineTarget: InetAddress? = null
            var inlineTimeoutMs = 0
            var waitMs = 0L

            synchronized(dial.lock) {
                if (dial.winnerState.get() is Socket || isStopped() ||
                    (nextIdx >= candidates.size && dial.activeCount == 0)
                ) {
                    waitMs = -1L
                } else {
                    val nowNs = System.nanoTime()
                    val canLaunch = nextIdx < candidates.size && dial.activeCount < maxConcurrentAttempts
                    val dueNow = dial.activeCount == 0 || nowNs >= dial.nextLaunchNs
                    if (canLaunch && dueNow) {
                        val target = candidates[nextIdx]
                        val attemptTimeoutMs = minOf(perAttemptConnectTimeoutMs, remMs).coerceAtLeast(1L).toInt()
                        val needsPermit = dial.activeCount > 0
                        if (!needsPermit || racePermits.tryAcquire()) {
                            dial.activeCount++; nextIdx++
                            dial.nextLaunchNs = nowNs + TimeUnit.MILLISECONDS.toNanos(staggerDelayMs)
                            if (!trySubmitAttempt(dial, net, target, port, attemptTimeoutMs, needsPermit)) {
                                dial.activeCount--
                                if (needsPermit) racePermits.release()
                                if (dial.activeCount == 0 && !isStopped()) {
                                    inlineTarget = target; inlineTimeoutMs = attemptTimeoutMs
                                } else { nextIdx--; waitMs = remMs }
                            }
                        } else { waitMs = remMs }
                    } else if (canLaunch) {
                        val untilStaggerMs = ((dial.nextLaunchNs - nowNs) + 999_999L) / 1_000_000L
                        waitMs = minOf(remMs, untilStaggerMs.coerceAtLeast(1L))
                    } else { waitMs = remMs }
                }
                if (inlineTarget == null && waitMs > 0L && dial.winnerState.get() == null && !isStopped()) {
                    runCatching { dial.lock.wait(waitMs) }
                }
            }

            val syncTarget = inlineTarget
            if (syncTarget != null) {
                runAttempt(dial, net, syncTarget, port, inlineTimeoutMs, holdsPermit = false, isAsync = false)
            } else if (waitMs < 0L) break
        }
    }

    private fun finalizeDial(
        dial: ActiveDial, protocol: String, port: Int, startNs: Long, deadlineNs: Long,
    ): Socket {
        dial.winnerState.compareAndSet(null, CANCELLED)
        val state = dial.winnerState.get()
        if (state is Socket) {
            dial.inFlightSockets.remove(state)
            dial.closeInFlightSockets(except = state)
            if (isStopped()) {
                activeSockets.remove(state); closeQuietly(state)
                throw failAndLog(protocol, port, DialFailureKind.PROXY_STOPPED, dial.attempts.get(), startNs)
            }
            return state
        }
        dial.closeInFlightSockets(except = null)
        if (isStopped()) throw failAndLog(protocol, port, DialFailureKind.PROXY_STOPPED, dial.attempts.get(), startNs)
        if (remainingDeadlineMs(deadlineNs) <= 0L) dial.recordFailure(DialFailureKind.CONNECT_TIMEOUT)
        val kind = synchronized(dial.lock) { dial.bestFailure } ?: DialFailureKind.IO_ERROR
        throw failAndLog(protocol, port, kind, dial.attempts.get(), startNs)
    }

    private fun trySubmitAttempt(
        dial: ActiveDial, net: DialNetwork?, target: InetAddress, port: Int, timeoutMs: Int, holdsPermit: Boolean,
    ): Boolean = try {
        dialExec.execute { runAttempt(dial, net, target, port, timeoutMs, holdsPermit, isAsync = true) }
        true
    } catch (_: RejectedExecutionException) { false }

    private fun runAttempt(
        dial: ActiveDial, net: DialNetwork?, target: InetAddress, port: Int,
        timeoutMs: Int, holdsPermit: Boolean, isAsync: Boolean,
    ) {
        var sock: Socket? = null
        try {
            if (dial.winnerState.get() != null || isStopped()) return
            dial.attempts.incrementAndGet()
            val s = socketFactory()
            sock = s
            dial.inFlightSockets.add(s)
            activeSockets.add(s)
            if (dial.winnerState.get() != null || isStopped()) {
                dial.inFlightSockets.remove(s); activeSockets.remove(s); closeQuietly(s)
                return
            }
            net?.bindSocket(s)
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(target, port), timeoutMs)
            if (!isStopped() && dial.winnerState.compareAndSet(null, s)) {
                dial.inFlightSockets.remove(s)
                dial.closeInFlightSockets(except = s)
                synchronized(dial.lock) { dial.lock.notifyAll() }
            } else {
                dial.inFlightSockets.remove(s); activeSockets.remove(s); closeQuietly(s)
            }
        } catch (e: Exception) {
            sock?.let { s -> dial.inFlightSockets.remove(s); activeSockets.remove(s); closeQuietly(s) }
            if (dial.winnerState.get() == null && !isStopped()) {
                val kind = classifyConnectError(e)
                synchronized(dial.lock) {
                    dial.bestFailure = pickHigherPrecedence(dial.bestFailure, kind)
                    dial.nextLaunchNs = 0L // fast failure wakes coordinator immediately
                }
            }
        } finally {
            if (holdsPermit) racePermits.release()
            if (isAsync) synchronized(dial.lock) { dial.activeCount--; dial.lock.notifyAll() }
        }
    }

    private fun isStopped(): Boolean = closed.get() || !running.get()

    private fun remainingDeadlineMs(deadlineNs: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())

    private fun failAndLog(
        protocol: String, port: Int, kind: DialFailureKind, attemptCount: Int, startNs: Long, cause: Throwable? = null,
    ): ProxyDialException {
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNs).coerceAtLeast(0L))
        val msg = "dial_failed protocol=$protocol port=$port kind=${kind.token} attempts=$attemptCount elapsedMs=$elapsedMs"
        failureLogger?.invoke(msg) ?: runCatching { Log.w(LOG_TAG, msg) }
        return ProxyDialException(kind, "Dial failed (${kind.token})", attemptCount, elapsedMs, cause)
    }

    private fun closeQuietly(c: AutoCloseable?) { try { c?.close() } catch (_: Exception) {} }
}
