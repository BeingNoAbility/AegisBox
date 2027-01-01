package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DaemonUpgradeHandoffTest {

    private fun runningLinux(id: Int = 1, state: String = "Running") = LiveInstanceStatus(
        id = id,
        name = "ubuntu",
        state = state,
        laneAUid = 8000 + id,
        securityTier = "L1Stock515",
        leaderPid = 1234,
        taskCount = 4,
        memoryBytes = 64L * 1024 * 1024,
    )

    private fun activePod() = LivePodStatus(
        podId = "pod_web",
        name = "web",
        holderPid = 4321,
        memberIds = listOf(100),
        serviceHosts = listOf("nginx"),
        transparentNetActive = true,
    )

    @Test
    fun staleProbeDetectionCoversLegacyMissingRevOldRevAndDeletedExe() {
        // v1.0.0 / v1.1.0 probe JSON lacks daemon_protocol_rev -> MUST be detected as stale!
        assertTrue(isStaleDaemonProbe(JSONObject("""{"kernel_release":"5.15.167"}""")))
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":1,"daemon_exe_deleted":false}""")))
        // Older rev daemons upgraded in-place to rev 8 -> MUST be detected as stale!
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":2,"daemon_exe_deleted":false}""")))
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":3,"daemon_exe_deleted":false}""")))
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":4,"daemon_exe_deleted":false}""")))
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":5,"daemon_exe_deleted":false}""")))
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":6,"daemon_exe_deleted":false}""")))
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":7,"daemon_exe_deleted":false}""")))
        // Current rev daemon with deleted exe -> MUST be detected as stale!
        assertTrue(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":8,"daemon_exe_deleted":true}""")))
        // Fresh current daemon -> NOT stale
        assertFalse(isStaleDaemonProbe(JSONObject("""{"daemon_protocol_rev":8,"daemon_exe_deleted":false}""")))
    }

    @Test
    fun idleStaleDaemonTriggersOneShotUpgradeAndResetsOnceFreshDaemonConnects() {
        val coord = DaemonUpgradeCoordinator()
        val staleProbe = JSONObject("""{"kernel_release":"5.15.167"}""")
        val stoppedOci = mapOf(100 to runningLinux(100, state = "Stopped"))

        // Stopped-only instances count as 0 active workloads -> immediate seamless upgrade
        assertEquals(DaemonUpgradeDecision.UPGRADE_NOW, coord.evaluate(staleProbe, stoppedOci, emptyMap()))
        // Second call before reconnect must NOT loop!
        assertEquals(DaemonUpgradeDecision.NO_OP, coord.evaluate(staleProbe, stoppedOci, emptyMap()))

        // Manual retry re-arms trigger cleanly
        coord.resetTriggerForManualRetry()
        assertEquals(DaemonUpgradeDecision.UPGRADE_NOW, coord.evaluate(staleProbe, emptyMap(), emptyMap()))

        // Once fresh daemon connects, coordinator returns CURRENT and resets cleanly for future upgrades
        val freshProbe = JSONObject("""{"daemon_protocol_rev":8,"daemon_exe_deleted":false}""")
        assertEquals(DaemonUpgradeDecision.CURRENT, coord.evaluate(freshProbe, emptyMap(), emptyMap()))
        val laterDeleted = JSONObject("""{"daemon_protocol_rev":8,"daemon_exe_deleted":true}""")
        assertEquals(DaemonUpgradeDecision.UPGRADE_NOW, coord.evaluate(laterDeleted, emptyMap(), emptyMap()))
    }

    @Test
    fun runningContainersOrPodsNeverTriggerShutdownAndAutoUpgradeOnceStopped() {
        val coord = DaemonUpgradeCoordinator()
        val deletedProbe = JSONObject("""{"daemon_protocol_rev":8,"daemon_exe_deleted":true}""")

        // Running Linux host -> show calm pending banner ONCE, never shutdown!
        assertEquals(
            DaemonUpgradeDecision.SHOW_PENDING_BANNER,
            coord.evaluate(deletedProbe, mapOf(1 to runningLinux(1, "Running")), emptyMap()),
        )
        assertEquals(
            DaemonUpgradeDecision.NO_OP,
            coord.evaluate(deletedProbe, mapOf(1 to runningLinux(1, "Frozen")), emptyMap()),
        )
        // Active Pod even with 0 containers -> still never shutdown!
        assertEquals(
            DaemonUpgradeDecision.NO_OP,
            coord.evaluate(deletedProbe, emptyMap(), mapOf("pod_web" to activePod())),
        )

        // Once user stops the last running host & pod -> seamless upgrade triggers immediately!
        assertEquals(
            DaemonUpgradeDecision.UPGRADE_NOW,
            coord.evaluate(deletedProbe, emptyMap(), emptyMap()),
        )
    }
}
