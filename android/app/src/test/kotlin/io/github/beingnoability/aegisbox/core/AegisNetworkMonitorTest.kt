package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AegisNetworkMonitorTest {

    @Test
    fun formatSystemHttpProxyAllowsValidNonVpnProxyAndBlocksVpnOrMalformedInputs() {
        assertEquals(
            "http://192.168.1.2:8080",
            AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "192.168.1.2", port = 8080),
        )
        assertEquals(
            "http://proxy.corp.local:3128",
            AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = " proxy.corp.local ", port = 3128),
        )
        assertEquals(
            "http://[fd00::1]:8080",
            AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "fd00::1", port = 8080),
        )
        assertEquals(
            "http://[fd00::1]:8080",
            AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "[fd00::1]", port = 8080),
        )

        // VPN transport MUST suppress system HTTP proxy
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = true, host = "192.168.1.2", port = 8080))
        // Blank host or out-of-range ports
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = null, port = 8080))
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "   ", port = 8080))
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "192.168.1.2", port = 0))
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "192.168.1.2", port = -1))
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "192.168.1.2", port = 65536))
        // Injection characters rejected
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "user@evil.com", port = 8080))
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "evil.com/path", port = 8080))
        assertNull(AegisNetworkMonitor.formatSystemHttpProxy(isVpn = false, host = "evil.com\nX=1", port = 8080))
    }

    @Test
    fun snapshotTrackerIncrementsGenerationOnHandleVpnAndLinkChangesOnly() {
        val tracker = NetworkSnapshotTracker()
        assertEquals(HostNetworkSnapshot(hasIpv6 = false, networkGeneration = 1L, systemHttpProxy = null), tracker.snapshot())

        // Initial Wi-Fi seed with IPv6 + proxy keeps generation = 1L
        val seed = RawNetworkObservation(
            networkHandle = 100L,
            isVpn = false,
            hasIpv6DefaultRoute = true,
            linkFingerprint = "wlan0|192.168.1.10|0.0.0.0/0:192.168.1.1",
            httpProxyHost = "192.168.1.2",
            httpProxyPort = 8080,
        )
        val s1 = tracker.observe(seed)
        assertNotNull(s1)
        assertTrue(s1!!.hasIpv6)
        assertEquals(1L, s1.networkGeneration)
        assertEquals("http://192.168.1.2:8080", s1.systemHttpProxy)

        // Identical observation produces null (no spurious RPC)
        assertNull(tracker.observe(seed))

        // Enabling VPN flips TRANSPORT_VPN -> increments generation AND clears systemHttpProxy
        val vpnObs = seed.copy(isVpn = true)
        val s2 = tracker.observe(vpnObs)
        assertNotNull(s2)
        assertEquals(2L, s2!!.networkGeneration)
        assertNull(s2.systemHttpProxy)
        assertTrue(s2.hasIpv6)

        // Switching to cellular (new network handle, no IPv6, no VPN) -> increments generation
        val cellObs = RawNetworkObservation(
            networkHandle = 200L,
            isVpn = false,
            hasIpv6DefaultRoute = false,
            linkFingerprint = "rmnet0|10.20.30.40|0.0.0.0/0:10.20.30.1",
            httpProxyHost = null,
            httpProxyPort = -1,
        )
        val s3 = tracker.observe(cellObs)
        assertNotNull(s3)
        assertEquals(3L, s3!!.networkGeneration)
        assertFalse(s3.hasIpv6)
        assertNull(s3.systemHttpProxy)

        // Same handle, link IP re-DHCP -> increments generation to evict stale UDP EIM sockets
        val reDhcp = cellObs.copy(linkFingerprint = "rmnet0|10.20.30.99|0.0.0.0/0:10.20.30.1")
        val s4 = tracker.observe(reDhcp)
        assertNotNull(s4)
        assertEquals(4L, s4!!.networkGeneration)
    }
}
