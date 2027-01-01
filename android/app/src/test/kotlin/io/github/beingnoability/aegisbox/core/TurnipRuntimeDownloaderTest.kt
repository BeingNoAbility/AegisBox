package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.ui.TurnipRuntimeController
import io.github.beingnoability.aegisbox.ui.TurnipRuntimePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TurnipRuntimeDownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val publicResolver: (String) -> Array<InetAddress> = { _ ->
        arrayOf(InetAddress.getByAddress(byteArrayOf(140.toByte(), 82.toByte(), 121.toByte(), 4.toByte())))
    }

    private data class MockRoute(
        val code: Int = HttpURLConnection.HTTP_OK,
        val contentType: String = "application/octet-stream",
        val body: ByteArray = ByteArray(0),
        val location: String? = null,
        val streamWrapper: ((InputStream) -> InputStream)? = null,
    )

    private class MockHttpConnection(
        url: URL,
        private val route: MockRoute,
    ) : HttpURLConnection(url) {
        val recordedHeaders = mutableMapOf<String, String>()
        var disconnected: Boolean = false

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) recordedHeaders[key] = value
            super.setRequestProperty(key, value)
        }

        override fun connect() {}
        override fun disconnect() {
            disconnected = true
        }
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = route.code
        override fun getContentType(): String = route.contentType
        override fun getContentLengthLong(): Long =
            if (route.code in 200..299) route.body.size.toLong() else -1L

        override fun getHeaderField(name: String?): String? =
            if (name.equals("Location", ignoreCase = true)) route.location else null

        override fun getInputStream(): InputStream {
            val base = ByteArrayInputStream(route.body)
            return route.streamWrapper?.invoke(base) ?: base
        }
    }

    private data class SyntheticBundle(
        val version: String,
        val mesaVersion: String,
        val assetFilename: String,
        val glibcBytes: ByteArray,
        val muslBytes: ByteArray,
        val zipBytes: ByteArray,
        val manifestJson: String,
    )

    private fun padToSize(raw: ByteArray, minSize: Int, seed: Int): ByteArray {
        if (raw.size >= minSize) return raw
        val out = ByteArray(minSize)
        System.arraycopy(raw, 0, out, 0, raw.size)
        val rng = java.util.Random(seed.toLong() * 31_337L + 7L)
        val pad = ByteArray(minSize - raw.size)
        rng.nextBytes(pad)
        System.arraycopy(pad, 0, out, raw.size, pad.size)
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun buildSyntheticBundle(
        version: String = "25.1.0-aegis1",
        mesaVersion: String = "25.1.0",
        seed: Int = 1,
        glibcNeeded: List<String> = listOf("libm.so.6", "libc.so.6"),
        muslNeeded: List<String> = listOf("ld-musl-aarch64.so.1"),
        extraEntries: List<Pair<String, ByteArray>> = emptyList(),
        machine: Int = ElfDriverInspector.EM_AARCH64,
    ): SyntheticBundle {
        val glibcBytes = padToSize(
            ElfDriverInspectorTest.buildElf64So(machine = machine, needed = glibcNeeded),
            minSize = 1536,
            seed = seed,
        )
        val muslBytes = padToSize(
            ElfDriverInspectorTest.buildElf64So(machine = machine, needed = muslNeeded),
            minSize = 1536,
            seed = seed + 99,
        )
        val entries = buildList {
            add(TurnipRuntimeDownloader.GLIBC_VARIANT_PATH to glibcBytes)
            add(TurnipRuntimeDownloader.MUSL_VARIANT_PATH to muslBytes)
            addAll(extraEntries)
        }
        val zipBytes = buildZip(entries)
        assertTrue("Synthetic zip must be >= 1024 bytes", zipBytes.size >= 1024)
        val assetFilename = "aegis-turnip-kgsl-$version.zip"
        val manifestJson = buildManifestJson(
            version = version,
            mesaVersion = mesaVersion,
            assetFilename = assetFilename,
            sizeBytes = zipBytes.size.toLong(),
            sha256 = sha256Hex(zipBytes),
            glibcSha256 = sha256Hex(glibcBytes),
            glibcSize = glibcBytes.size.toLong(),
            muslSha256 = sha256Hex(muslBytes),
            muslSize = muslBytes.size.toLong(),
        )
        return SyntheticBundle(version, mesaVersion, assetFilename, glibcBytes, muslBytes, zipBytes, manifestJson)
    }

    private fun buildManifestJson(
        schemaVersion: Int = 1,
        version: String = "25.1.0-aegis1",
        mesaVersion: String = "25.1.0",
        arch: String = "aarch64",
        assetFilename: String = "aegis-turnip-kgsl-25.1.0-aegis1.zip",
        sizeBytes: Long = 4096L,
        sha256: String = "a".repeat(64),
        glibcPath: String = TurnipRuntimeDownloader.GLIBC_VARIANT_PATH,
        glibcSha256: String = "b".repeat(64),
        glibcSize: Long = 2048L,
        muslPath: String = TurnipRuntimeDownloader.MUSL_VARIANT_PATH,
        muslSha256: String = "c".repeat(64),
        muslSize: Long = 2048L,
        extraFields: String = "",
    ): String = """
        {
          "schema_version": $schemaVersion,
          "version": "$version",
          "mesa_version": "$mesaVersion",
          "arch": "$arch",
          "asset_filename": "$assetFilename",
          "size_bytes": $sizeBytes,
          "sha256": "$sha256",
          $extraFields
          "variants": {
            "glibc": {
              "path": "$glibcPath",
              "sha256": "$glibcSha256",
              "size_bytes": $glibcSize
            },
            "musl": {
              "path": "$muslPath",
              "sha256": "$muslSha256",
              "size_bytes": $muslSize
            }
          }
        }
    """.trimIndent()

    @Test
    fun safeHttpsClientAllowedHostsBlocksRedirectsToEvilHostAndAllowsGitHubCdn() {
        val requestedUrls = mutableListOf<String>()
        try {
            SafeHttpsClient.openVerifiedConnection(
                urlStr = TurnipRuntimeDownloader.MANIFEST_URL,
                allowedHosts = TurnipRuntimeDownloader.ALLOWED_HOSTS,
                userAgent = AppUpdateChecker.MINIMAL_USER_AGENT,
                resolver = publicResolver,
                localIpsOverride = emptySet(),
                connectionFactory = { url ->
                    requestedUrls.add(url.toString())
                    MockHttpConnection(
                        url,
                        MockRoute(
                            code = HttpURLConnection.HTTP_MOVED_TEMP,
                            location = "https://evil.com/aegis-turnip-kgsl-1.zip",
                        ),
                    )
                },
            )
            fail("Expected SecurityException when redirecting outside allowedHosts")
        } catch (e: SecurityException) {
            assertTrue(
                "Expected allowed host list error, got: ${e.message}",
                e.message.orEmpty().contains("Host 'evil.com' is not in allowed host list"),
            )
        }
        assertEquals(listOf(TurnipRuntimeDownloader.MANIFEST_URL), requestedUrls)

        // Initial disallowed host also blocked before any connection
        val initialOpened = AtomicInteger(0)
        try {
            SafeHttpsClient.openVerifiedConnection(
                urlStr = "https://evil.com/turnip-manifest.json",
                allowedHosts = TurnipRuntimeDownloader.ALLOWED_HOSTS,
                resolver = publicResolver,
                localIpsOverride = emptySet(),
                connectionFactory = { url ->
                    initialOpened.incrementAndGet()
                    MockHttpConnection(url, MockRoute(body = "ok".toByteArray()))
                },
            )
            fail("Expected SecurityException for disallowed initial host")
        } catch (e: SecurityException) {
            assertTrue(e.message.orEmpty().contains("not in allowed host list"))
        }
        assertEquals(0, initialOpened.get())

        // Allowed redirect from github.com -> release-assets.githubusercontent.com succeeds
        val cdnUrl = "https://release-assets.githubusercontent.com/github-production-release-asset/turnip.json"
        val resp = SafeHttpsClient.openVerifiedConnection(
            urlStr = TurnipRuntimeDownloader.MANIFEST_URL,
            allowedHosts = TurnipRuntimeDownloader.ALLOWED_HOSTS,
            userAgent = AppUpdateChecker.MINIMAL_USER_AGENT,
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { url ->
                val route = if (url.toString() == TurnipRuntimeDownloader.MANIFEST_URL) {
                    MockRoute(code = HttpURLConnection.HTTP_MOVED_TEMP, location = cdnUrl)
                } else {
                    MockRoute(code = HttpURLConnection.HTTP_OK, contentType = "application/json", body = "{}".toByteArray())
                }
                MockHttpConnection(url, route)
            },
        )
        assertEquals(HttpURLConnection.HTTP_OK, resp.responseCode)
        assertEquals(cdnUrl, resp.finalUrl)
        resp.connection.disconnect()
    }

    @Test
    fun manifestValidationAcceptsValidAndRejectsTamperedOrUnsupportedManifests() {
        val valid = TurnipRuntimeDownloader.parseAndValidateManifest(
            buildManifestJson(
                sha256 = "A".repeat(64),
                glibcSha256 = "B".repeat(64),
                muslSha256 = "C".repeat(64),
                extraFields = """"url": "https://evil.example/ignored.zip",""",
            ),
        )
        assertEquals(1, valid.schemaVersion)
        assertEquals("25.1.0-aegis1", valid.version)
        assertEquals("25.1.0", valid.mesaVersion)
        assertEquals("aarch64", valid.arch)
        assertEquals("a".repeat(64), valid.sha256)
        assertEquals("b".repeat(64), valid.glibc.sha256)
        assertEquals("c".repeat(64), valid.musl.sha256)

        val invalidManifests = listOf(
            "bad schema_version" to buildManifestJson(schemaVersion = 2),
            "wrong arch x86_64" to buildManifestJson(arch = "x86_64"),
            "bad version chars" to buildManifestJson(version = "25.1.0/../../bad"),
            "bad mesa_version" to buildManifestJson(mesaVersion = "25.1.0;rm -rf /"),
            "arbitrary url in asset_filename" to buildManifestJson(assetFilename = "https://evil.com/aegis-turnip-kgsl-1.zip"),
            "path traversal in asset_filename" to buildManifestJson(assetFilename = "aegis-turnip-kgsl-..evil.zip"),
            "bad prefix asset_filename" to buildManifestJson(assetFilename = "turnip-25.zip"),
            "too small size_bytes" to buildManifestJson(sizeBytes = 512L),
            "oversized size_bytes" to buildManifestJson(sizeBytes = TurnipRuntimeDownloader.MAX_ARCHIVE_BYTES + 1L),
            "short sha256" to buildManifestJson(sha256 = "deadbeef"),
            "non-hex sha256" to buildManifestJson(sha256 = "z".repeat(64)),
            "bad glibc path" to buildManifestJson(glibcPath = "glibc/libevil.so"),
            "bad musl path" to buildManifestJson(muslPath = "../musl/libvulkan_freedreno.so"),
            "bad glibc sha256" to buildManifestJson(glibcSha256 = "1234"),
            "bad musl size" to buildManifestJson(muslSize = 10L),
            "combined extracted overflow" to buildManifestJson(
                glibcSize = TurnipRuntimeDownloader.MAX_EXTRACTED_BYTES / 2 + 100L,
                muslSize = TurnipRuntimeDownloader.MAX_EXTRACTED_BYTES / 2 + 100L,
            ),
        )
        for ((label, json) in invalidManifests) {
            try {
                TurnipRuntimeDownloader.parseAndValidateManifest(json)
                fail("Expected manifest rejection for: $label")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // Fail-closed on non-aarch64 host even with a valid aarch64 manifest
        try {
            TurnipRuntimeDownloader.parseAndValidateManifest(buildManifestJson(), expectedArch = "x86_64")
            fail("Expected fail-closed rejection on x86_64 host")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun endToEndDownloadInstallAtomicUpdateAndRollbackPreserveV1WithZeroResidue() {
        val driversRoot = tempFolder.newFolder("drivers")
        // Pre-seed a stale temp file & user custom driver to verify sweep only removes .turnip-*
        val staleTemp = File(driversRoot, ".turnip-stale-123").apply { mkdirs() }
        File(staleTemp, "junk").writeText("old")
        val customDriver = File(driversRoot, "custom_user_driver").apply { mkdirs() }
        File(customDriver, "keep.txt").writeText("keep")

        val v1 = buildSyntheticBundle(version = "25.1.0-aegis1", mesaVersion = "25.1.0", seed = 1)
        val v2 = buildSyntheticBundle(version = "25.2.0-aegis1", mesaVersion = "25.2.0", seed = 2)
        val cdnV1Url = "https://release-assets.githubusercontent.com/assets/${v1.assetFilename}"
        val cdnV2Url = "https://objects.githubusercontent.com/assets/${v2.assetFilename}"

        var activeBundle = v1
        var activeCdn = cdnV1Url
        var corruptArchiveBody = false
        val capturedConnections = mutableListOf<MockHttpConnection>()
        var clockMs = 1_700_000_000_000L

        fun makeDownloader(
            renameDir: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
        ): TurnipRuntimeDownloader = TurnipRuntimeDownloader(
            driversRoot = driversRoot,
            expectedArch = { "aarch64" },
            nowEpochMs = { clockMs },
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { url ->
                val u = url.toString()
                val route = when (u) {
                    TurnipRuntimeDownloader.MANIFEST_URL -> MockRoute(
                        contentType = "application/json",
                        body = activeBundle.manifestJson.toByteArray(Charsets.UTF_8),
                    )
                    "${TurnipRuntimeDownloader.RELEASE_BASE_URL}${activeBundle.assetFilename}" -> MockRoute(
                        code = HttpURLConnection.HTTP_MOVED_TEMP,
                        location = activeCdn,
                    )
                    activeCdn -> {
                        val bytes = if (corruptArchiveBody) {
                            activeBundle.zipBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
                        } else {
                            activeBundle.zipBytes
                        }
                        MockRoute(contentType = "application/zip", body = bytes)
                    }
                    else -> MockRoute(code = HttpURLConnection.HTTP_NOT_FOUND)
                }
                MockHttpConnection(url, route).also { capturedConnections.add(it) }
            },
            renameDir = renameDir,
        )

        // 1. Fresh install v1
        val stages = mutableListOf<TurnipStage>()
        val status1 = makeDownloader().downloadAndInstall(onProgress = { stages.add(it.stage) })
        assertTrue(status1.installed)
        assertEquals("25.1.0-aegis1", status1.version)
        assertEquals("25.1.0", status1.mesaVersion)
        assertEquals(clockMs, status1.installedAtEpochMs)
        assertEquals((v1.glibcBytes.size + v1.muslBytes.size).toLong(), status1.totalBytes)
        assertTrue(stages.containsAll(listOf(TurnipStage.FETCHING_MANIFEST, TurnipStage.DOWNLOADING, TurnipStage.VERIFYING, TurnipStage.INSTALLING)))
        assertFalse("Stale .turnip-* temp dir must be swept", staleTemp.exists())
        assertTrue("User custom driver dir must remain untouched", File(customDriver, "keep.txt").isFile)
        assertZeroTempResidue(driversRoot)
        for (conn in capturedConnections) {
            assertEquals(AppUpdateChecker.MINIMAL_USER_AGENT, conn.recordedHeaders["User-Agent"])
            assertTrue("Connection must be disconnected", conn.disconnected)
        }
        val officialDir = File(driversRoot, TurnipRuntimeDownloader.OFFICIAL_TURNIP_PROFILE_ID)
        assertTrue(File(officialDir, TurnipRuntimeDownloader.GLIBC_VARIANT_PATH).readBytes().contentEquals(v1.glibcBytes))
        assertTrue(File(officialDir, TurnipRuntimeDownloader.MUSL_VARIANT_PATH).readBytes().contentEquals(v1.muslBytes))
        assertTrue(File(officialDir, TurnipRuntimeDownloader.INSTALLED_META_FILENAME).isFile)
        assertEquals(status1, TurnipRuntimeDownloader.readInstalledStatus(driversRoot))

        // 2. Corrupted v2 archive (SHA-256 mismatch) MUST leave v1 intact with zero residue
        activeBundle = v2
        activeCdn = cdnV2Url
        corruptArchiveBody = true
        clockMs += 10_000L
        try {
            makeDownloader().downloadAndInstall()
            fail("Expected SecurityException on corrupted v2 archive SHA-256")
        } catch (_: SecurityException) {
            // expected
        }
        assertEquals("25.1.0-aegis1", TurnipRuntimeDownloader.readInstalledStatus(driversRoot).version)
        assertTrue(File(officialDir, TurnipRuntimeDownloader.GLIBC_VARIANT_PATH).readBytes().contentEquals(v1.glibcBytes))
        assertZeroTempResidue(driversRoot)

        // 3. Simulated commit rename failure MUST roll back backupDir -> targetDir preserving v1!
        corruptArchiveBody = false
        val failCommitDownloader = makeDownloader(renameDir = { from, to ->
            if (from.name.startsWith(".turnip-staging-")) false else from.renameTo(to)
        })
        try {
            failCommitDownloader.downloadAndInstall()
            fail("Expected IOException when staging -> target rename fails")
        } catch (_: java.io.IOException) {
            // expected
        }
        assertEquals("25.1.0-aegis1", TurnipRuntimeDownloader.readInstalledStatus(driversRoot).version)
        assertTrue(File(officialDir, TurnipRuntimeDownloader.GLIBC_VARIANT_PATH).readBytes().contentEquals(v1.glibcBytes))
        assertZeroTempResidue(driversRoot)

        // 4. Clean atomic live update v1 -> v2
        clockMs += 20_000L
        val status2 = makeDownloader().downloadAndInstall()
        assertEquals("25.2.0-aegis1", status2.version)
        assertEquals("25.2.0", status2.mesaVersion)
        assertTrue(File(officialDir, TurnipRuntimeDownloader.GLIBC_VARIANT_PATH).readBytes().contentEquals(v2.glibcBytes))
        assertTrue(File(officialDir, TurnipRuntimeDownloader.MUSL_VARIANT_PATH).readBytes().contentEquals(v2.muslBytes))
        assertEquals(status2, TurnipRuntimeDownloader.readInstalledStatus(driversRoot))
        assertZeroTempResidue(driversRoot)
    }

    @Test
    fun rejectsBionicBinaryUnexpectedSoZipSlipAndCleansUpOnCancellation() {
        val driversRoot = tempFolder.newFolder("drivers_sec")

        fun runWithBundle(bundle: SyntheticBundle, streamWrapper: ((InputStream) -> InputStream)? = null, isCancelled: () -> Boolean = { false }) {
            val downloader = TurnipRuntimeDownloader(
                driversRoot = driversRoot,
                expectedArch = { "aarch64" },
                resolver = publicResolver,
                localIpsOverride = emptySet(),
                connectionFactory = { url ->
                    val route = if (url.toString() == TurnipRuntimeDownloader.MANIFEST_URL) {
                        MockRoute(contentType = "application/json", body = bundle.manifestJson.toByteArray(Charsets.UTF_8))
                    } else {
                        MockRoute(contentType = "application/zip", body = bundle.zipBytes, streamWrapper = streamWrapper)
                    }
                    MockHttpConnection(url, route)
                },
            )
            downloader.downloadAndInstall(isCancelled = isCancelled)
        }

        // 1. Bionic .so disguised at glibc/libvulkan_freedreno.so (even with matching manifest SHA-256!)
        val bionicDisguised = buildSyntheticBundle(
            version = "25.1.0-bionic",
            glibcNeeded = listOf("libc.so", "liblog.so"),
        )
        try {
            runWithBundle(bionicDisguised)
            fail("Expected SecurityException rejecting Bionic .so")
        } catch (e: SecurityException) {
            assertTrue(e.message.orEmpty().contains("ELF ABI verification"))
        }
        assertFalse(TurnipRuntimeDownloader.readInstalledStatus(driversRoot).installed)
        assertZeroTempResidue(driversRoot)

        // 2. Extra non-whitelisted .so inside zip (e.g. vulkan.adreno.so)
        val bionicExtra = padToSize(
            ElfDriverInspectorTest.buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libc.so")),
            minSize = 256,
            seed = 7,
        )
        val extraSoBundle = buildSyntheticBundle(
            version = "25.1.0-extra",
            extraEntries = listOf("vulkan.adreno.so" to bionicExtra),
        )
        try {
            runWithBundle(extraSoBundle)
            fail("Expected SecurityException rejecting extra .so entry")
        } catch (e: SecurityException) {
            assertTrue(e.message.orEmpty().contains("Unexpected shared library"))
        }
        assertZeroTempResidue(driversRoot)

        // 3. Zip-slip entry inside zip
        val slipBundle = buildSyntheticBundle(
            version = "25.1.0-slip",
            extraEntries = listOf("../escape.txt" to "pwn".toByteArray()),
        )
        try {
            runWithBundle(slipBundle)
            fail("Expected SecurityException rejecting zip-slip entry")
        } catch (e: SecurityException) {
            assertTrue(e.message.orEmpty().contains("Zip slip"))
        }
        assertZeroTempResidue(driversRoot)

        // 4. Cancellation mid-stream cleans up temp archive with zero residue
        val validBundle = buildSyntheticBundle(version = "25.1.0-cancel")
        val cancelFlag = AtomicBoolean(false)
        try {
            runWithBundle(
                bundle = validBundle,
                streamWrapper = { base ->
                    object : FilterInputStream(base) {
                        private var reads = 0
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            reads++
                            if (reads >= 2) {
                                cancelFlag.set(true)
                            }
                            return super.read(b, off, minOf(len, 512))
                        }
                    }
                },
                isCancelled = { cancelFlag.get() },
            )
            fail("Expected CancellationException on mid-stream cancellation")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse(TurnipRuntimeDownloader.readInstalledStatus(driversRoot).installed)
        assertZeroTempResidue(driversRoot)
    }

    @Test
    fun controllerLifecycleHandlesCheckDownloadCancelAndRemoveCleanly() {
        val vault = VaultManager(tempFolder.newFolder("ctrl_files"), tempFolder.newFolder("ctrl_cache"))
        val bundle = buildSyntheticBundle(version = "25.3.0-aegis1", mesaVersion = "25.3.0", seed = 5)
        val downloadGate = CountDownLatch(1)
        val downloadEntered = CountDownLatch(1)
        var gateDownload = false

        val downloader = TurnipRuntimeDownloader(
            driversRoot = vault.driversRoot,
            expectedArch = { "aarch64" },
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { url ->
                val route = if (url.toString() == TurnipRuntimeDownloader.MANIFEST_URL) {
                    MockRoute(contentType = "application/json", body = bundle.manifestJson.toByteArray(Charsets.UTF_8))
                } else {
                    MockRoute(
                        contentType = "application/zip",
                        body = bundle.zipBytes,
                        streamWrapper = { base ->
                            object : FilterInputStream(base) {
                                override fun read(b: ByteArray, off: Int, len: Int): Int {
                                    if (gateDownload) {
                                        downloadEntered.countDown()
                                        downloadGate.await(5, TimeUnit.SECONDS)
                                    }
                                    return super.read(b, off, minOf(len, 512))
                                }
                            }
                        },
                    )
                }
                MockHttpConnection(url, route)
            },
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = TurnipRuntimeController(vault = vault, downloader = downloader, scope = scope)
            assertFalse(controller.state.value.installed)
            assertEquals(TurnipRuntimePhase.IDLE, controller.state.value.phase)

            // 1. Check for update when not installed
            controller.checkForUpdate()
            awaitIdle(controller)
            assertEquals("25.3.0-aegis1", controller.state.value.availableVersion)
            assertEquals(bundle.zipBytes.size.toLong(), controller.state.value.availableSizeBytes)
            assertFalse(controller.state.value.upToDateChecked)
            assertNull(controller.state.value.errorMessage)

            // 2. Cancel mid-download cleanly
            gateDownload = true
            controller.downloadAndInstall()
            assertTrue("Download should enter stream", downloadEntered.await(3, TimeUnit.SECONDS))
            controller.cancelDownload()
            downloadGate.countDown()
            awaitIdle(controller)
            assertFalse(controller.state.value.installed)
            assertNull(controller.state.value.errorMessage)

            // 3. Complete download & install
            gateDownload = false
            controller.downloadAndInstall()
            awaitIdle(controller)
            assertTrue(controller.state.value.installed)
            assertEquals("25.3.0-aegis1", controller.state.value.installedVersion)
            assertEquals("25.3.0", controller.state.value.mesaVersion)
            assertTrue(controller.state.value.upToDateChecked)
            assertNull(controller.state.value.availableVersion)
            assertNull(controller.state.value.errorMessage)

            // 4. Subsequent check reports up-to-date
            controller.checkForUpdate()
            awaitIdle(controller)
            assertTrue(controller.state.value.upToDateChecked)
            assertNull(controller.state.value.availableVersion)

            // 5. Remove official Turnip
            controller.removeOfficialTurnip()
            awaitIdle(controller)
            assertFalse(controller.state.value.installed)
            assertEquals("", controller.state.value.installedVersion)
            assertFalse(vault.isOfficialTurnipInstalled())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rapidCancelRestartAndRemoveNeverCorruptsVaultOrDivergesUiState() {
        val vault = VaultManager(tempFolder.newFolder("race_files"), tempFolder.newFolder("race_cache"))
        val bundle = buildSyntheticBundle(version = "26.3.3-r1", mesaVersion = "26.3.3", seed = 7)
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        var stallFirstCommit = true

        val downloader = TurnipRuntimeDownloader(
            driversRoot = vault.driversRoot,
            expectedArch = { "aarch64" },
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { url ->
                val route = if (url.toString() == TurnipRuntimeDownloader.MANIFEST_URL) {
                    MockRoute(contentType = "application/json", body = bundle.manifestJson.toByteArray(Charsets.UTF_8))
                } else {
                    MockRoute(contentType = "application/zip", body = bundle.zipBytes)
                }
                MockHttpConnection(url, route)
            },
            renameDir = { from, to ->
                if (stallFirstCommit && to.name == TurnipRuntimeDownloader.OFFICIAL_TURNIP_PROFILE_ID) {
                    stallFirstCommit = false
                    commitEntered.countDown()
                    releaseCommit.await(5, TimeUnit.SECONDS)
                }
                from.renameTo(to)
            },
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = TurnipRuntimeController(vault = vault, downloader = downloader, scope = scope)

            // Start op1 and pause right inside commitStagingAtomically (under commitLock)
            controller.downloadAndInstall()
            assertTrue("op1 should enter commit", commitEntered.await(5, TimeUnit.SECONDS))

            // Cancel while op1 is committing, then immediately request removeOfficialTurnip()
            controller.cancelDownload()
            controller.removeOfficialTurnip()
            releaseCommit.countDown()
            awaitIdle(controller)

            // Give op1's NonCancellable post-commit refresh a beat to settle if still draining
            Thread.sleep(100)
            // Because removeOfficialTurnip serializes on commitLock AFTER op1's commit completes,
            // final disk state and controller UI state MUST agree (both uninstalled, zero temp residue).
            assertEquals(vault.isOfficialTurnipInstalled(), controller.state.value.installed)
            assertFalse(vault.isOfficialTurnipInstalled())
            assertFalse(controller.state.value.installed)
            assertZeroTempResidue(vault.driversRoot)

            // Subsequent clean download succeeds cleanly
            controller.downloadAndInstall()
            awaitIdle(controller)
            assertTrue(controller.state.value.installed)
            assertTrue(vault.isOfficialTurnipInstalled())
            assertEquals("26.3.3-r1", controller.state.value.installedVersion)
        } finally {
            scope.cancel()
        }
    }

    private fun awaitIdle(controller: TurnipRuntimeController, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (controller.state.value.phase != TurnipRuntimePhase.IDLE && System.currentTimeMillis() < deadline) {
            Thread.sleep(15)
        }
        assertEquals(TurnipRuntimePhase.IDLE, controller.state.value.phase)
    }

    private fun assertZeroTempResidue(driversRoot: File) {
        val leftovers = driversRoot.listFiles()?.filter { it.name.startsWith(TurnipRuntimeDownloader.TEMP_PREFIX) }.orEmpty()
        assertTrue("Expected zero .turnip-* leftovers, found: ${leftovers.map { it.name }}", leftovers.isEmpty())
    }
}
