package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class LocalNetworkGuardTest {

    private fun addr(ip: String): InetAddress = InetAddress.getByName(ip)

    private fun v4(a: Int, b: Int, c: Int, d: Int): ByteArray =
        byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())

    @Test
    fun blocksIpv4LoopbackAndUnspecifiedRanges() {
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(127, 0, 0, 1), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(127, 255, 255, 254), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(0, 0, 0, 0), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(0, 10, 20, 30), checkLocalInterfaces = false))
    }

    @Test
    fun blocksIpv4LinkLocalMetadataMulticastAndBroadcast() {
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(169, 254, 169, 254), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(169, 254, 0, 1), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(224, 0, 0, 1), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(239, 255, 255, 250), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(240, 0, 0, 1), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(255, 255, 255, 255), checkLocalInterfaces = false))
    }

    @Test
    fun blocksRfc1918AndCgnatOnlyWhenBlockPrivateEnabled() {
        val privateIps = listOf(
            v4(10, 0, 0, 1),
            v4(172, 16, 0, 1),
            v4(172, 31, 255, 254),
            v4(192, 168, 1, 1),
            v4(100, 64, 0, 1),
            v4(100, 127, 255, 254),
        )
        for (ip in privateIps) {
            assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(ip, blockPrivate = true, checkLocalInterfaces = false))
            assertFalse(LocalNetworkGuard.isDisallowedIpv4Bytes(ip, blockPrivate = false, checkLocalInterfaces = false))
        }
        // Adjacent non-private IPs stay allowed
        assertFalse(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(172, 15, 0, 1), blockPrivate = true, checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(172, 32, 0, 1), blockPrivate = true, checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(100, 128, 0, 1), blockPrivate = true, checkLocalInterfaces = false))
    }

    @Test
    fun blocksAegisTunSubnetWhenFlagEnabled() {
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(10, 88, 0, 1), blockAegisTunSubnet = true, checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(10, 88, 0, 2), blockAegisTunSubnet = true, checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedIpv4Bytes(v4(10, 88, 1, 2), blockAegisTunSubnet = true, checkLocalInterfaces = false))
        // IPv6 AegisBox AnyIP-lo subnet fd88:ae61::/64 (including fd88:ae61::2) MUST be blocked when blockAegisTunSubnet = true!
        assertTrue(LocalNetworkGuard.isAegisIpv6Subnet(addr("fd88:ae61::2").address))
        assertTrue(LocalNetworkGuard.isAegisIpv6Subnet(addr("fd88:ae61::1").address))
        assertFalse(LocalNetworkGuard.isAegisIpv6Subnet(addr("fd88:ae62::2").address))
        assertTrue(
            LocalNetworkGuard.isDisallowedAddress(
                addr = addr("fd88:ae61::2"),
                blockPrivate = false,
                blockAegisTunSubnet = true,
                checkLocalInterfaces = false,
            )
        )
        assertFalse(
            LocalNetworkGuard.isDisallowedAddress(
                addr = addr("fd88:ae62::2"),
                blockPrivate = false,
                blockAegisTunSubnet = true,
                checkLocalInterfaces = false,
            )
        )
    }

    @Test
    fun allowsRfc2544FakeIpRangeForVpnCompatibility() {
        assertFalse(
            LocalNetworkGuard.isDisallowedAddress(
                addr = addr("198.18.0.1"),
                blockPrivate = false,
                blockAegisTunSubnet = true,
                checkLocalInterfaces = false,
            )
        )
        assertFalse(
            LocalNetworkGuard.isDisallowedAddress(
                addr = addr("198.19.255.254"),
                blockPrivate = true,
                blockAegisTunSubnet = true,
                checkLocalInterfaces = false,
            )
        )
    }

    @Test
    fun rejectsMalformedByteArrayLengths() {
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(byteArrayOf(), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(byteArrayOf(8, 8, 8), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(byteArrayOf(8, 8, 8, 8, 8), checkLocalInterfaces = false))
    }

    @Test
    fun allowsPublicIpv4AndIpv6Addresses() {
        assertFalse(LocalNetworkGuard.isDisallowedAddress(addr("1.1.1.1"), blockPrivate = true, checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedAddress(addr("8.8.8.8"), blockPrivate = true, checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedAddress(addr("140.82.121.4"), blockPrivate = true, checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedAddress(addr("2606:4700:4700::1111"), blockPrivate = true, checkLocalInterfaces = false))
    }

    @Test
    fun blocksIpv6LoopbackUnspecifiedLinkLocalMulticastAndUla() {
        assertTrue(LocalNetworkGuard.isDisallowedAddress(addr("::1"), blockPrivate = false, checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedAddress(addr("::"), blockPrivate = false, checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedAddress(addr("fe80::1"), blockPrivate = false, checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedAddress(addr("ff02::1"), blockPrivate = false, checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedAddress(addr("fc00::1"), blockPrivate = true, checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedAddress(addr("fd12:3456:789a::1"), blockPrivate = true, checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedAddress(addr("fd12:3456:789a::1"), blockPrivate = false, checkLocalInterfaces = false))
    }

    @Test
    fun unpacksAndBlocksIpv4MappedIpv6Addresses() {
        // Construct raw 16-byte ::ffff:127.0.0.1 and ::ffff:169.254.169.254 (Java's InetAddress.getByName normalizes to v4)
        fun mappedV6(a: Int, b: Int, c: Int, d: Int): ByteArray = ByteArray(16).apply {
            this[10] = 0xFF.toByte()
            this[11] = 0xFF.toByte()
            this[12] = a.toByte()
            this[13] = b.toByte()
            this[14] = c.toByte()
            this[15] = d.toByte()
        }

        val v4Loop = LocalNetworkGuard.extractIpv4Bytes(mappedV6(127, 0, 0, 1))
        assertNotNull(v4Loop)
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4Loop!!, checkLocalInterfaces = false))

        val v4Meta = LocalNetworkGuard.extractIpv4Bytes(mappedV6(169, 254, 169, 254))
        assertNotNull(v4Meta)
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4Meta!!, checkLocalInterfaces = false))

        val v4Priv = LocalNetworkGuard.extractIpv4Bytes(mappedV6(10, 0, 0, 5))
        assertNotNull(v4Priv)
        assertTrue(LocalNetworkGuard.isDisallowedIpv4Bytes(v4Priv!!, blockPrivate = true, checkLocalInterfaces = false))

        assertNull(LocalNetworkGuard.extractIpv4Bytes(addr("2606:4700:4700::1111").address))
    }

    @Test
    fun blocksLocalDeviceNetworkInterfaceIps() {
        val localWlanIp = v4(192, 168, 50, 42)
        val localIps = setOf(IpBytesKey(localWlanIp))
        assertTrue(
            LocalNetworkGuard.isDisallowedAddress(
                addr = InetAddress.getByAddress(localWlanIp),
                blockPrivate = false,
                checkLocalInterfaces = true,
                localIpsOverride = localIps,
            )
        )
        assertFalse(
            LocalNetworkGuard.isDisallowedAddress(
                addr = InetAddress.getByAddress(v4(192, 168, 50, 1)),
                blockPrivate = false,
                checkLocalInterfaces = true,
                localIpsOverride = localIps,
            )
        )
    }

    @Test
    fun authRealmHostBlocksLocalhostAndDotLocalUnconditionally() {
        val publicResolver: (String) -> Array<InetAddress> = { arrayOf(addr("93.184.216.34")) }
        assertTrue(LocalNetworkGuard.isDisallowedAuthRealmHost("", "registry.example.com", publicResolver, emptySet()))
        assertTrue(LocalNetworkGuard.isDisallowedAuthRealmHost("localhost", "localhost", publicResolver, emptySet()))
        assertTrue(LocalNetworkGuard.isDisallowedAuthRealmHost("auth.localhost", "registry.example.com", publicResolver, emptySet()))
        assertTrue(LocalNetworkGuard.isDisallowedAuthRealmHost("nas.local", "nas.local", publicResolver, emptySet()))
    }

    @Test
    fun authRealmHostAllowsPrivateLanOnlyWhenMatchingTargetRegistryHost() {
        val lanResolver: (String) -> Array<InetAddress> = { arrayOf(addr("192.168.1.50")) }
        // Cross-origin redirect to private RFC1918 is BLOCKED
        assertTrue(
            LocalNetworkGuard.isDisallowedAuthRealmHost(
                realmHost = "evil-internal.corp",
                targetRegistryHost = "registry-1.docker.io",
                resolver = lanResolver,
                localIpsOverride = emptySet(),
            )
        )
        // Same-host private self-hosted registry is ALLOWED (unless it's the phone's own NIC)
        assertFalse(
            LocalNetworkGuard.isDisallowedAuthRealmHost(
                realmHost = "harbor.corp",
                targetRegistryHost = "harbor.corp",
                resolver = lanResolver,
                localIpsOverride = emptySet(),
            )
        )
        // Even same-host is BLOCKED if it resolves to the device's own NIC IP!
        assertTrue(
            LocalNetworkGuard.isDisallowedAuthRealmHost(
                realmHost = "harbor.corp",
                targetRegistryHost = "harbor.corp",
                resolver = lanResolver,
                localIpsOverride = setOf(IpBytesKey(v4(192, 168, 1, 50))),
            )
        )
    }

    @Test
    fun authRealmHostBlocksUnresolvableOrMixedLoopbackResults() {
        assertTrue(
            LocalNetworkGuard.isDisallowedAuthRealmHost(
                realmHost = "auth.docker.io",
                targetRegistryHost = "registry-1.docker.io",
                resolver = { null },
                localIpsOverride = emptySet(),
            )
        )
        assertTrue(
            LocalNetworkGuard.isDisallowedAuthRealmHost(
                realmHost = "rebind.example.com",
                targetRegistryHost = "registry-1.docker.io",
                resolver = { arrayOf(addr("93.184.216.34"), addr("127.0.0.1")) },
                localIpsOverride = emptySet(),
            )
        )
        assertFalse(
            LocalNetworkGuard.isDisallowedAuthRealmHost(
                realmHost = "auth.docker.io",
                targetRegistryHost = "registry-1.docker.io",
                resolver = { arrayOf(addr("93.184.216.34")) },
                localIpsOverride = emptySet(),
            )
        )
    }
}
