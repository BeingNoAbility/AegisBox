package io.github.beingnoability.aegisbox.core

import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Value-equality wrapper for raw IP address bytes (IPv4 4-byte or IPv6 16-byte).
 */
class IpBytesKey(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is IpBytesKey && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()
}

/**
 * Single source of truth for AegisBox's anti-SSRF IPv4/IPv6 filtering and cached local
 * `NetworkInterface` inspection, shared by `AegisVpnProxy`, `AegisNetRelay`, and `OciRegistryClient`.
 *
 * Security Invariants:
 * - Always blocks unspecified (`0.0.0.0/8`, `::`), loopback (`127.0.0.0/8`, `::1`),
 *   link-local / cloud metadata (`169.254.0.0/16`, `fe80::/10`), multicast (`224.0.0.0/4`, `ff00::/8`),
 *   reserved/broadcast (`240.0.0.0/4`, `255.255.255.255`), and IPv4-mapped IPv6 (`::ffff:a.b.c.d`).
 * - Blocks live local device `NetworkInterface` IPs (e.g. `wlan0:5555`) with a 2-second TTL cache.
 * - Optionally blocks AegisBox internal AnyIP-`lo`/TUN subnets (`10.88.0.0/24` and `fd88:ae61::/64`)
 *   and private RFC1918/CGNAT/ULA ranges, while preserving RFC 2544 VPN Fake-IP (`198.18.0.0/15`).
 */
object LocalNetworkGuard {
    private const val LOCAL_IFACE_CACHE_MS = 2_000L

    @Volatile
    private var cacheTimeMs: Long = 0L

    @Volatile
    private var cachedLocalIps: Set<IpBytesKey> = emptySet()

    fun currentLocalInterfaceIps(): Set<IpBytesKey> {
        val now = System.currentTimeMillis()
        if (now - cacheTimeMs < LOCAL_IFACE_CACHE_MS) {
            return cachedLocalIps
        }
        val set = HashSet<IpBytesKey>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    set.add(IpBytesKey(addrs.nextElement().address))
                }
            }
        }
        cachedLocalIps = set
        cacheTimeMs = now
        return set
    }

    /**
     * Unpack a 4-byte IPv4 array from either a raw 4-byte IPv4 address or a 16-byte
     * IPv4-mapped IPv6 address (`::ffff:a.b.c.d`). Returns `null` for native IPv6.
     */
    fun extractIpv4Bytes(raw: ByteArray): ByteArray? = when {
        raw.size == 4 -> raw
        raw.size == 16 &&
            (0..9).all { raw[it].toInt() == 0 } &&
            (raw[10].toInt() and 0xFF) == 0xFF &&
            (raw[11].toInt() and 0xFF) == 0xFF -> raw.copyOfRange(12, 16)
        else -> null
    }

    fun isDisallowedIpv4Bytes(
        b: ByteArray,
        blockAegisTunSubnet: Boolean = false,
        blockPrivate: Boolean = false,
        checkLocalInterfaces: Boolean = true,
        localIpsOverride: Set<IpBytesKey>? = null,
    ): Boolean {
        if (b.size != 4) return true
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        // Always disallowed: 0.0.0.0/8, 127.0.0.0/8, 169.254.0.0/16, 224.0.0.0/4, 240.0.0.0/4 (incl. 255.255.255.255)
        if (b0 == 0 || b0 == 127) return true
        if (b0 == 169 && b1 == 254) return true
        if ((b0 and 0xF0) == 0xE0 || b0 >= 240) return true
        if (blockAegisTunSubnet && b0 == 10 && b1 == 88 && b2 == 0) return true
        if (blockPrivate) {
            val isRfc1918 = (b0 == 10) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168)
            val isCgnat = (b0 == 100 && (b1 and 0xC0) == 64)
            if (isRfc1918 || isCgnat) return true
        }
        if (checkLocalInterfaces) {
            val localIps = localIpsOverride ?: currentLocalInterfaceIps()
            if (localIps.contains(IpBytesKey(b))) return true
        }
        return false
    }

    /** True when raw 16-byte IPv6 address belongs to AegisBox's internal AnyIP-`lo` subnet (`fd88:ae61::/64`). */
    fun isAegisIpv6Subnet(raw: ByteArray): Boolean =
        raw.size == 16 &&
            (raw[0].toInt() and 0xFF) == 0xFD &&
            (raw[1].toInt() and 0xFF) == 0x88 &&
            (raw[2].toInt() and 0xFF) == 0xAE &&
            (raw[3].toInt() and 0xFF) == 0x61 &&
            raw[4].toInt() == 0 &&
            raw[5].toInt() == 0 &&
            raw[6].toInt() == 0 &&
            raw[7].toInt() == 0

    fun isDisallowedAddress(
        addr: InetAddress,
        blockPrivate: Boolean = false,
        blockAegisTunSubnet: Boolean = false,
        checkLocalInterfaces: Boolean = true,
        localIpsOverride: Set<IpBytesKey>? = null,
    ): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress ||
            addr.isLinkLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        val raw = addr.address
        val localIps = if (checkLocalInterfaces) (localIpsOverride ?: currentLocalInterfaceIps()) else emptySet()
        if (checkLocalInterfaces && localIps.contains(IpBytesKey(raw))) {
            return true
        }
        val v4 = extractIpv4Bytes(raw)
        if (v4 != null) {
            return isDisallowedIpv4Bytes(
                b = v4,
                blockAegisTunSubnet = blockAegisTunSubnet,
                blockPrivate = blockPrivate,
                checkLocalInterfaces = checkLocalInterfaces,
                localIpsOverride = localIps,
            )
        }
        if (raw.size == 16) {
            if (blockAegisTunSubnet && isAegisIpv6Subnet(raw)) return true
            if (blockPrivate) {
                val isUla = (raw[0].toInt() and 0xFE) == 0xFC
                if (isUla) return true
            }
        }
        return false
    }

    /**
     * CVE-2020-15157 & anti-SSRF guard for OCI auth `realm` AND every HTTPS redirect hop:
     * - Always blocks `localhost`, `*.localhost`, `*.local`, loopback, unspecified, link-local,
     *   multicast, broadcast, host NIC IPs, and IPv4-mapped IPv6 equivalents.
     * - Blocks RFC1918 / CGNAT / IPv6 ULA UNLESS `realmHost` exactly matches `targetRegistryHost`.
     */
    fun isDisallowedAuthRealmHost(
        realmHost: String,
        targetRegistryHost: String,
        resolver: (String) -> Array<InetAddress>? = { h ->
            runCatching { InetAddress.getAllByName(h) }.getOrNull()
        },
        localIpsOverride: Set<IpBytesKey>? = null,
    ): Boolean {
        val cleanRealm = realmHost.trim().lowercase().trim('[', ']')
        val cleanTarget = targetRegistryHost.trim().lowercase().trim('[', ']')
        if (cleanRealm.isEmpty() || cleanRealm == "localhost" ||
            cleanRealm.endsWith(".localhost") || cleanRealm.endsWith(".local")
        ) {
            return true
        }
        val sameHost = cleanRealm == cleanTarget
        val addrs = resolver(cleanRealm) ?: return true
        if (addrs.isEmpty()) return true
        for (addr in addrs) {
            if (isDisallowedAddress(
                    addr = addr,
                    blockPrivate = !sameHost,
                    blockAegisTunSubnet = false,
                    checkLocalInterfaces = true,
                    localIpsOverride = localIpsOverride,
                )
            ) {
                return true
            }
        }
        return false
    }
}
