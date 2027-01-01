package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet6Address
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class HostNetworkSnapshot(
    val hasIpv6: Boolean = false,
    val networkGeneration: Long = 1L,
    val systemHttpProxy: String? = null,
)

internal data class RawNetworkObservation(
    val networkHandle: Long?,
    val isVpn: Boolean,
    val hasIpv6DefaultRoute: Boolean,
    val linkFingerprint: String,
    val httpProxyHost: String?,
    val httpProxyPort: Int,
)

internal class NetworkSnapshotTracker {
    private var initialized: Boolean = false
    private var lastHandle: Long? = null
    private var lastIsVpn: Boolean = false
    private var lastFingerprint: String = ""
    private var current: HostNetworkSnapshot = HostNetworkSnapshot()

    @Synchronized
    fun snapshot(): HostNetworkSnapshot = current

    @Synchronized
    fun observe(obs: RawNetworkObservation): HostNetworkSnapshot? {
        val nextProxy = AegisNetworkMonitor.formatSystemHttpProxy(
            isVpn = obs.isVpn,
            host = obs.httpProxyHost,
            port = obs.httpProxyPort,
        )
        val nextGen = if (!initialized) {
            initialized = true
            current.networkGeneration
        } else if (
            obs.networkHandle != lastHandle ||
            obs.isVpn != lastIsVpn ||
            obs.linkFingerprint != lastFingerprint
        ) {
            current.networkGeneration + 1L
        } else {
            current.networkGeneration
        }
        lastHandle = obs.networkHandle
        lastIsVpn = obs.isVpn
        lastFingerprint = obs.linkFingerprint

        val next = HostNetworkSnapshot(
            hasIpv6 = obs.hasIpv6DefaultRoute,
            networkGeneration = nextGen,
            systemHttpProxy = nextProxy,
        )
        if (next == current) return null
        current = next
        return next
    }
}

/**
 * Monitors Android's default active network via `ConnectivityManager.registerDefaultNetworkCallback`
 * with 250ms debounce to drive `aegisd`'s unified transparent networking engine:
 * - `hasIpv6`: hot-toggles IPv6 `RTN_LOCAL ::/0` + AAAA suppression when upstream lacks default IPv6.
 * - `networkGeneration`: monotonically increments on network handle, VPN transport, or link/route change
 *   so `aegisd` evicts stale UDP EIM sockets cleanly.
 * - `systemHttpProxy`: exposes non-VPN Wi-Fi HTTP proxy only when `!TRANSPORT_VPN`.
 */
class AegisNetworkMonitor(private val context: Context) {
    companion object {
        private const val DEBOUNCE_MS = 250L

        internal fun hasDefaultIpv6Route(routes: List<RouteInfo>): Boolean =
            routes.any { it.isDefaultRoute && it.type == RouteInfo.RTN_UNICAST && it.destination.address is Inet6Address }

        internal fun formatSystemHttpProxy(isVpn: Boolean, host: String?, port: Int): String? {
            if (isVpn) return null
            val cleanHost = host?.trim().orEmpty()
            if (cleanHost.isEmpty() || port !in 1..65535) return null
            if (cleanHost.any { it <= ' ' || it == '@' || it == '/' || it == '?' || it == '#' }) {
                return null
            }
            val formattedHost = if (cleanHost.contains(':') && !cleanHost.startsWith("[")) {
                "[$cleanHost]"
            } else {
                cleanHost
            }
            return "http://$formattedHost:$port"
        }

        internal fun buildLinkFingerprint(lp: LinkProperties?): String {
            if (lp == null) return ""
            val addrs = lp.linkAddresses.mapNotNull { it.address?.hostAddress }.sorted()
            val defaults = lp.routes.filter { it.isDefaultRoute }
                .map { "${it.destination}:${it.gateway?.hostAddress.orEmpty()}" }
                .sorted()
            return "${lp.interfaceName.orEmpty()}|${addrs.joinToString(",")}|${defaults.joinToString(",")}"
        }
    }

    private val started = AtomicBoolean(false)
    private val tracker = NetworkSnapshotTracker()
    private val _state = MutableStateFlow(HostNetworkSnapshot())
    val state: StateFlow<HostNetworkSnapshot> = _state.asStateFlow()

    private val debounceExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "aegis-net-monitor").apply { isDaemon = true }
    }

    @Volatile
    private var pendingUpdate: ScheduledFuture<*>? = null

    @Volatile
    private var onChangeListener: ((HostNetworkSnapshot) -> Unit)? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleEvaluate()
        override fun onLost(network: Network) = scheduleEvaluate()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
            scheduleEvaluate()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            scheduleEvaluate()
    }

    fun setOnChangeListener(listener: ((HostNetworkSnapshot) -> Unit)?) {
        onChangeListener = listener
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        try { evaluateNow(notifyListener = false) } catch (_: Throwable) {}
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        try { cm.registerDefaultNetworkCallback(callback) } catch (_: Throwable) {}
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        pendingUpdate?.cancel(false)
        pendingUpdate = null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        try { cm.unregisterNetworkCallback(callback) } catch (_: Throwable) {}
    }

    private fun scheduleEvaluate() {
        if (!started.get()) return
        pendingUpdate?.cancel(false)
        pendingUpdate = debounceExec.schedule(
            {
                if (started.get()) {
                    try { evaluateNow(notifyListener = true) } catch (_: Throwable) {}
                }
            },
            DEBOUNCE_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun evaluateNow(notifyListener: Boolean) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val net = cm?.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        val lp = net?.let { cm.getLinkProperties(it) }
        val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val hasIpv6 = lp?.let { hasDefaultIpv6Route(it.routes) } == true
        val proxyInfo = lp?.httpProxy
        val hasPac = proxyInfo?.pacFileUrl != null && proxyInfo.pacFileUrl != Uri.EMPTY
        val obs = RawNetworkObservation(
            networkHandle = net?.networkHandle,
            isVpn = isVpn,
            hasIpv6DefaultRoute = hasIpv6,
            linkFingerprint = buildLinkFingerprint(lp),
            httpProxyHost = if (hasPac) null else proxyInfo?.host,
            httpProxyPort = if (hasPac) -1 else (proxyInfo?.port ?: -1),
        )
        val changed = tracker.observe(obs) ?: return
        _state.value = changed
        if (notifyListener) {
            try { onChangeListener?.invoke(changed) } catch (_: Throwable) {}
        }
    }
}
