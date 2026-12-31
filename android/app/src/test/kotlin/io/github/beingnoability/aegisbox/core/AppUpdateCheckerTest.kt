package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.ui.AppUpdateController
import io.github.beingnoability.aegisbox.ui.AppUpdateUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppUpdateCheckerTest {

    private val publicResolver: (String) -> Array<InetAddress> = { _ ->
        arrayOf(InetAddress.getByAddress(byteArrayOf(140.toByte(), 82.toByte(), 121.toByte(), 4.toByte())))
    }

    private class RecordingHttpConnection(
        url: URL,
        private val code: Int,
        private val location: String? = null,
        private val ioFailure: IOException? = null,
    ) : HttpURLConnection(url) {
        val recordedHeaders = mutableListOf<Pair<String, String>>()
        var disconnected: Boolean = false

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) {
                recordedHeaders.add(key to value)
            }
            super.setRequestProperty(key, value)
        }

        override fun addRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) {
                recordedHeaders.add(key to value)
            }
            super.addRequestProperty(key, value)
        }

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun connect() {}

        override fun getResponseCode(): Int {
            ioFailure?.let { throw it }
            return code
        }

        override fun getHeaderField(name: String?): String? =
            if (name.equals("Location", ignoreCase = true)) location else null
    }

    private fun checkerWith(
        currentVersion: String,
        code: Int = HttpURLConnection.HTTP_MOVED_TEMP,
        location: String? = null,
        ioFailure: IOException? = null,
        resolver: (String) -> Array<InetAddress>? = publicResolver,
        onConnection: ((RecordingHttpConnection) -> Unit)? = null,
    ): AppUpdateChecker = AppUpdateChecker(
        currentVersion = currentVersion,
        resolver = resolver,
        localIpsOverride = emptySet(),
        connectionFactory = { url ->
            RecordingHttpConnection(url, code = code, location = location, ioFailure = ioFailure).also {
                onConnection?.invoke(it)
            }
        },
    )

    @Test
    fun valid302NewerVersionReturnsUpdateAvailableWithExactReleaseUrl() {
        val targetUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0"
        val res = checkerWith(currentVersion = "1.1.4", location = targetUrl).checkForUpdate()
        assertEquals(
            UpdateCheckResult.UpdateAvailable(
                currentVersion = "1.1.4",
                latestVersion = "1.2.0",
                releaseUrl = targetUrl,
            ),
            res,
        )

        val patchUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.1.5"
        assertEquals(
            UpdateCheckResult.UpdateAvailable("1.1.4", "1.1.5", patchUrl),
            checkerWith(currentVersion = "1.1.4", location = patchUrl).checkForUpdate(),
        )

        val majorUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0"
        assertEquals(
            UpdateCheckResult.UpdateAvailable("1.9.9", "2.0.0", majorUrl),
            checkerWith(currentVersion = "1.9.9", location = majorUrl).checkForUpdate(),
        )
    }

    @Test
    fun sameOlderAndDebugSuffixVersionsReturnUpToDate() {
        val tagUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.1.4"

        assertEquals(
            UpdateCheckResult.UpToDate(currentVersion = "1.1.4", latestVersion = "1.1.4"),
            checkerWith(currentVersion = "1.1.4", location = tagUrl).checkForUpdate(),
        )
        assertEquals(
            UpdateCheckResult.UpToDate(currentVersion = "1.2.0", latestVersion = "1.1.4"),
            checkerWith(currentVersion = "1.2.0", location = tagUrl).checkForUpdate(),
        )
        assertEquals(
            UpdateCheckResult.UpToDate(currentVersion = "1.1.4-debug", latestVersion = "1.1.4"),
            checkerWith(currentVersion = "1.1.4-debug", location = tagUrl).checkForUpdate(),
        )
        assertEquals(
            UpdateCheckResult.UpToDate(currentVersion = "1.1.4-debug", latestVersion = "1.1.4"),
            checkerWith(currentVersion = "v1.1.4-debug", location = tagUrl).checkForUpdate(),
        )
    }

    @Test
    fun preReleasePhishingDowngradeWrongRepoAndPathTraversalRejected() {
        val badLocations = listOf(
            "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0-beta.1",
            "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0-rc1",
            "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0+build5",
            "https://evil.example/BeingNoAbility/AegisBox/releases/tag/v2.0.0",
            "http://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0",
            "https://github.com/OtherOwner/AegisBox/releases/tag/v2.0.0",
            "https://github.com/BeingNoAbility/OtherRepo/releases/tag/v2.0.0",
            "https://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0?utm=1",
            "https://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0#notes",
            "https://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0/../v1.0.0",
            "https://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0\r\nX-Injected: 1",
            "",
            null,
        )

        for (bad in badLocations) {
            val res = checkerWith(currentVersion = "1.0.0", location = bad).checkForUpdate()
            assertTrue("Expected Error for Location=$bad, got $res", res is UpdateCheckResult.Error)
            if (bad != null) {
                assertFalse("Expected untrusted URL: $bad", AppUpdateChecker.isTrustedReleaseUrl(bad))
            }
        }
        assertTrue(AppUpdateChecker.isTrustedReleaseUrl("https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.3"))
    }

    @Test
    fun ssrfPrivateLoopbackTunAndDnsRebindingRejected() {
        val disallowedIps = listOf(
            byteArrayOf(127, 0, 0, 1),
            byteArrayOf(192.toByte(), 168.toByte(), 1, 10),
            byteArrayOf(10, 0, 0, 1),
            byteArrayOf(10, 88, 0, 1),
            byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
        )

        for (ip in disallowedIps) {
            val connectionsOpened = AtomicInteger(0)
            val checker = AppUpdateChecker(
                currentVersion = "1.0.0",
                resolver = { arrayOf(InetAddress.getByAddress(ip)) },
                localIpsOverride = emptySet(),
                connectionFactory = { url ->
                    connectionsOpened.incrementAndGet()
                    RecordingHttpConnection(url, 302, "https://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0")
                },
            )
            val res = checker.checkForUpdate()
            assertTrue("Expected SSRF rejection for ${ip.joinToString(".")}, got $res", res is UpdateCheckResult.Error)
            assertEquals("Connection must never open on blocked DNS", 0, connectionsOpened.get())
        }

        // DNS rebinding on Location hop check: 1st lookup returns public IP, 2nd returns loopback
        val lookups = AtomicInteger(0)
        val rebindChecker = checkerWith(
            currentVersion = "1.0.0",
            location = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v2.0.0",
            resolver = {
                if (lookups.getAndIncrement() == 0) {
                    arrayOf(InetAddress.getByAddress(byteArrayOf(140.toByte(), 82.toByte(), 121.toByte(), 4.toByte())))
                } else {
                    arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                }
            },
        )
        assertTrue(rebindChecker.checkForUpdate() is UpdateCheckResult.Error)
    }

    @Test
    fun requestUsesHeadNoRedirectsNoCacheAndMinimalUserAgentOnly() {
        var captured: RecordingHttpConnection? = null
        val targetUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0"

        val res = checkerWith(
            currentVersion = "1.1.4",
            location = targetUrl,
            onConnection = { captured = it },
        ).checkForUpdate()

        assertTrue(res is UpdateCheckResult.UpdateAvailable)
        val conn = requireNotNull(captured) { "Expected connection to be created" }
        assertEquals(AppUpdateChecker.LATEST_RELEASE_URL, conn.url.toString())
        assertEquals("HEAD", conn.requestMethod)
        assertFalse("instanceFollowRedirects must be false", conn.instanceFollowRedirects)
        assertFalse("useCaches must be false", conn.useCaches)
        assertEquals(AppUpdateChecker.CONNECT_TIMEOUT_MS, conn.connectTimeout)
        assertEquals(AppUpdateChecker.READ_TIMEOUT_MS, conn.readTimeout)
        assertEquals(
            "Request MUST send ONLY minimal User-Agent: AegisBox with zero telemetry headers",
            listOf("User-Agent" to "AegisBox"),
            conn.recordedHeaders,
        )
        assertTrue("Connection must be disconnected in finally", conn.disconnected)
    }

    @Test
    fun non302StatusAndIoExceptionReturnConciseError() {
        for (status in listOf(200, 301, 404, 503)) {
            val res = checkerWith(
                currentVersion = "1.1.4",
                code = status,
                location = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0",
            ).checkForUpdate()
            assertTrue("Expected Error for HTTP $status, got $res", res is UpdateCheckResult.Error)
            assertTrue((res as UpdateCheckResult.Error).message.contains(status.toString()))
        }

        val ioRes = checkerWith(
            currentVersion = "1.1.4",
            ioFailure = IOException("Connection timed out"),
        ).checkForUpdate()
        assertEquals(UpdateCheckResult.Error("Connection timed out"), ioRes)

        val badVerRes = checkerWith(
            currentVersion = "not-a-version",
            location = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0",
        ).checkForUpdate()
        assertTrue(badVerRes is UpdateCheckResult.Error)
    }

    @Test
    fun controllerStartsIdleWithZeroNetworkCallsAndDeduplicatesConcurrentClicks() {
        val calls = AtomicInteger(0)
        val startedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val targetUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.3.0"

        val checker = AppUpdateChecker(
            currentVersion = "1.2.0",
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { url ->
                calls.incrementAndGet()
                startedLatch.countDown()
                releaseLatch.await(3, TimeUnit.SECONDS)
                RecordingHttpConnection(url, HttpURLConnection.HTTP_MOVED_TEMP, targetUrl)
            },
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = AppUpdateController(scope = scope, checker = checker)
            assertEquals(AppUpdateUiState.Idle, controller.state.value)
            assertEquals("Controller must never trigger check automatically", 0, calls.get())

            controller.checkForUpdates()
            assertEquals(AppUpdateUiState.Checking, controller.state.value)
            assertTrue("Background check did not start in time", startedLatch.await(3, TimeUnit.SECONDS))

            // Concurrent second click must be ignored while Checking
            controller.checkForUpdates()
            assertEquals(1, calls.get())

            releaseLatch.countDown()
            val deadline = System.currentTimeMillis() + 3_000L
            while (controller.state.value is AppUpdateUiState.Checking && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(
                AppUpdateUiState.UpdateAvailable("1.2.0", "1.3.0", targetUrl),
                controller.state.value,
            )
            assertEquals(1, calls.get())
        } finally {
            scope.cancel()
        }
    }
}
