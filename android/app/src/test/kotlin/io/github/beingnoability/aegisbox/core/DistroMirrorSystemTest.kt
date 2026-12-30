package io.github.beingnoability.aegisbox.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

class DistroMirrorSystemTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private val publicResolver: (String) -> Array<InetAddress> = { _ ->
        arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())))
    }

    private fun fakeHttpConn(
        url: URL,
        code: Int,
        body: ByteArray = ByteArray(0),
        contentType: String = "application/octet-stream",
        location: String? = null,
    ): HttpURLConnection = object : HttpURLConnection(url) {
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun connect() {}
        override fun getResponseCode(): Int = code
        override fun getContentType(): String = contentType
        override fun getContentLengthLong(): Long = body.size.toLong()
        override fun getHeaderField(name: String?): String? =
            if (name.equals("Location", ignoreCase = true)) location else null
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }

    /* ==================== 1. Capability Catalog & Custom URL Validation ==================== */

    @Test
    fun catalog_filtersByDistroAndArchAccurately() {
        val archArmIds = DistroMirrorCatalog.presetsForDistro(DistroMirrorCatalog.DISTRO_ARCH, "aarch64").map { it.id }
        assertTrue("tuna" in archArmIds)
        assertTrue("bfsu" in archArmIds)
        assertTrue("aliyun" in archArmIds)
        assertTrue("zju" in archArmIds)
        assertFalse("Huawei lacks archlinuxarm and must be hidden on aarch64", "huawei" in archArmIds)

        val archX64Ids = DistroMirrorCatalog.presetsForDistro(DistroMirrorCatalog.DISTRO_ARCH, "x86_64").map { it.id }
        assertTrue("huawei" in archX64Ids)
        assertTrue("kernel_org" in archX64Ids)

        val alpineIds = DistroMirrorCatalog.presetsForDistro(DistroMirrorCatalog.DISTRO_ALPINE, "aarch64").map { it.id }
        assertFalse("USTC returns 403 on Alpine and must be excluded", "ustc" in alpineIds)
        assertTrue("tuna" in alpineIds)
        assertTrue("huawei" in alpineIds)

        // Huawei lxc-images returns fake 200 HTML and must never advertise LXC rootfs support
        assertNull(DistroMirrorCatalog.presetById("huawei")?.lxcImagesBase)
        assertNotNull(DistroMirrorCatalog.presetById("tuna")?.lxcImagesBase)
        assertNotNull(DistroMirrorCatalog.presetById("bfsu")?.lxcImagesBase)
    }

    @Test
    fun catalog_rootfsFallbackChainAlwaysEndsWithOfficialAndNeverUsesCustom() {
        val chainAliyunDebian = DistroMirrorCatalog.rootfsCandidatesFor(DistroMirrorCatalog.DISTRO_DEBIAN_13, "aliyun")
        assertTrue(chainAliyunDebian.first().id in setOf("tuna", "bfsu"))
        assertEquals(DistroMirrorCatalog.ID_OFFICIAL, chainAliyunDebian.last().id)

        val chainCustom = DistroMirrorCatalog.rootfsCandidatesFor(DistroMirrorCatalog.DISTRO_UBUNTU, DistroMirrorCatalog.ID_CUSTOM)
        assertEquals(listOf(DistroMirrorCatalog.ID_OFFICIAL), chainCustom.map { it.id })
    }

    @Test
    fun catalog_resolveEffectiveMirrorFallsBackWhenGlobalUnsupported() {
        val res = DistroMirrorCatalog.resolveEffectiveMirror(
            distroId = DistroMirrorCatalog.DISTRO_ARCH,
            arch = "aarch64",
            instanceMirrorId = "",
            customMirrorUrl = "",
            globalDefaultId = "huawei",
        )
        assertEquals(DistroMirrorCatalog.ID_OFFICIAL, res.effectiveMirrorId)
        assertTrue(res.inheritedFromGlobal)
        assertTrue(res.fellBackToOfficial)

        assertEquals(DistroMirrorCatalog.DISTRO_UBUNTU, DistroMirrorCatalog.resolveDistroId("", "Ubuntu 24.04.5 LTS"))
        assertNull(DistroMirrorCatalog.resolveDistroId("", "SAF Custom Rootfs"))
    }

    @Test
    fun catalog_customUrlValidatorEnforcesHttpsAndBlocksInjection() {
        val ok = DistroMirrorCatalog.normalizeAndValidateCustomUrl("HTTPS://Mirrors.Example.EDU:8443/Ubuntu-Ports///")
        assertTrue(ok.isSuccess)
        assertEquals("https://mirrors.example.edu:8443/Ubuntu-Ports", ok.getOrThrow())

        // Private RFC1918 LAN mirror IS allowed for user-entered custom mirrors
        val lanOk = DistroMirrorCatalog.normalizeAndValidateCustomUrl("https://192.168.1.50:8443/ubuntu")
        assertTrue(lanOk.isSuccess)
        assertEquals("https://192.168.1.50:8443/ubuntu", lanOk.getOrThrow())

        val rejected = listOf(
            "",
            "http://mirrors.example.edu/ubuntu",
            "https://user:pass@mirrors.example.edu/ubuntu",
            "https://mirrors.example.edu/ubuntu?foo=1",
            "https://mirrors.example.edu/ubuntu#frag",
            "https://mirrors.example.edu/ubuntu/../etc",
            "https://mirrors.example.edu/ubuntu\nTrusted: yes",
            "https://mirrors.example.edu/\$repo/os/\$arch",
            "https://mirrors.example.edu/ubuntu;id",
            "https://localhost/ubuntu",
            "https://mirror.local/ubuntu",
            "https://127.0.0.1/ubuntu",
            "https://[::1]/ubuntu",
            "https://169.254.169.254/ubuntu",
            "https://10.88.0.1/ubuntu",
            "https://0.0.0.0/ubuntu",
            "https://mirrors.example.edu/" + "a".repeat(260),
        )
        for (bad in rejected) {
            assertTrue("Expected rejection for: $bad", DistroMirrorCatalog.normalizeAndValidateCustomUrl(bad).isFailure)
        }
    }

    /* ==================== 2. SafeHttpsClient Anti-SSRF & HTML Rejection ==================== */

    @Test
    fun safeHttpsClient_allowsCrossHostHttpsAndBlocksDowngradePrivateAndHtml() {
        // Cross-host HTTPS -> HTTPS redirect (e.g. BFSU -> TUNA) succeeds
        val r = SafeHttpsClient.openVerifiedConnection(
            urlStr = "https://mirrors.bfsu.edu.cn/lxc-images/streams/v1/images.json",
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { u ->
                if (u.host == "mirrors.bfsu.edu.cn") {
                    fakeHttpConn(u, 302, location = "https://mirrors.tuna.tsinghua.edu.cn/lxc-images/streams/v1/images.json")
                } else {
                    fakeHttpConn(u, 200, "{}".toByteArray(), contentType = "application/json")
                }
            },
        )
        assertEquals("https://mirrors.tuna.tsinghua.edu.cn/lxc-images/streams/v1/images.json", r.finalUrl)
        assertEquals(200, r.responseCode)

        // HTTPS -> HTTP downgrade rejected
        var downgradeBlocked = false
        try {
            SafeHttpsClient.openVerifiedConnection(
                urlStr = "https://mirrors.example.com/a",
                resolver = publicResolver,
                localIpsOverride = emptySet(),
                connectionFactory = { u -> fakeHttpConn(u, 302, location = "http://mirrors.example.com/b") },
            )
        } catch (_: SecurityException) {
            downgradeBlocked = true
        }
        assertTrue("HTTPS->HTTP downgrade must throw SecurityException", downgradeBlocked)

        // Redirect into RFC1918 / loopback / Aegis TUN blocked
        val ssrfResolver: (String) -> Array<InetAddress> = { h ->
            when (h) {
                "public.example.com" -> arrayOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)))
                "intranet.corp" -> arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 10)))
                "meta.internal" -> arrayOf(InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
                else -> arrayOf(InetAddress.getByAddress(byteArrayOf(10, 88, 0, 1)))
            }
        }
        for (target in listOf("https://intranet.corp/x", "https://meta.internal/x", "https://tun.internal/x")) {
            var blocked = false
            try {
                SafeHttpsClient.openVerifiedConnection(
                    urlStr = "https://public.example.com/start",
                    allowPrivateInitialHost = true, // even with initial private allowed, cross-host private is blocked!
                    resolver = ssrfResolver,
                    localIpsOverride = emptySet(),
                    connectionFactory = { u -> fakeHttpConn(u, 302, location = target) },
                )
            } catch (_: SecurityException) {
                blocked = true
            }
            assertTrue("Cross-host redirect to $target must be blocked", blocked)
        }

        // Same-host private LAN custom mirror IS allowed when allowPrivateInitialHost = true
        val lanOk = SafeHttpsClient.openVerifiedConnection(
            urlStr = "https://intranet.corp/ubuntu/Packages.xz",
            allowPrivateInitialHost = true,
            resolver = ssrfResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { u -> fakeHttpConn(u, 206, ByteArray(100), contentType = "application/x-xz") },
        )
        assertEquals(206, lanOk.responseCode)

        // 200 text/html SPA fallback / captive portal rejected
        var htmlRejected = false
        try {
            SafeHttpsClient.openVerifiedConnection(
                urlStr = "https://repo.huaweicloud.com/lxc-images/streams/v1/images.json",
                resolver = publicResolver,
                localIpsOverride = emptySet(),
                connectionFactory = { u -> fakeHttpConn(u, 200, "<html>404</html>".toByteArray(), contentType = "text/html; charset=utf-8") },
            )
        } catch (_: java.io.IOException) {
            htmlRejected = true
        }
        assertTrue("200 text/html must be rejected", htmlRejected)

        // Official Arch Linux ARM HTTP GeoDNS redirect to *.mirror.archlinuxarm.org succeeds,
        // while redirect to an unrelated HTTP host is still blocked.
        val archArmGeoOk = SafeHttpsClient.openVerifiedConnection(
            urlStr = "http://mirror.archlinuxarm.org/aarch64/extra/extra.db",
            allowHttpForExactHost = DistroMirrorCatalog.OFFICIAL_ARCH_ARM_HOST,
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { u ->
                if (u.host == "mirror.archlinuxarm.org") {
                    fakeHttpConn(u, 302, location = "http://mi.us.mirror.archlinuxarm.org/aarch64/extra/extra.db")
                } else {
                    fakeHttpConn(u, 206, ByteArray(100), contentType = "application/octet-stream")
                }
            },
        )
        assertEquals("http://mi.us.mirror.archlinuxarm.org/aarch64/extra/extra.db", archArmGeoOk.finalUrl)
        assertEquals(206, archArmGeoOk.responseCode)

        var unrelatedHttpBlocked = false
        try {
            SafeHttpsClient.openVerifiedConnection(
                urlStr = "http://mirror.archlinuxarm.org/aarch64/extra/extra.db",
                allowHttpForExactHost = DistroMirrorCatalog.OFFICIAL_ARCH_ARM_HOST,
                resolver = publicResolver,
                localIpsOverride = emptySet(),
                connectionFactory = { u -> fakeHttpConn(u, 302, location = "http://evil.example.com/extra.db") },
            )
        } catch (_: SecurityException) {
            unrelatedHttpBlocked = true
        }
        assertTrue("Unrelated HTTP redirect from ArchARM must be blocked", unrelatedHttpBlocked)
    }

    /* ==================== 3. SimpleStreams Lag Intersection & Tamper Rejection ==================== */

    @Test
    fun simpleStreams_selectsNewestIntersectionAndRejectsTamperedSha() {
        val sha28 = "a".repeat(64)
        val sha29 = "b".repeat(64)
        val sha30 = "c".repeat(64)
        val official = mapOf(
            "20261228_04:18" to SimpleStreamsRootfsItem("20261228_04:18", "images/arch/28/root.tar.xz", sha28),
            "20261229_04:18" to SimpleStreamsRootfsItem("20261229_04:18", "images/arch/29/root.tar.xz", sha29),
            "20261230_04:18" to SimpleStreamsRootfsItem("20261230_04:18", "images/arch/30/root.tar.xz", sha30),
        )
        val laggingMirror = mapOf(
            "20261227_04:18" to SimpleStreamsRootfsItem("20261227_04:18", "images/arch/27/root.tar.xz", "9".repeat(64)),
            "20261228_04:18" to SimpleStreamsRootfsItem("20261228_04:18", "images/arch/28/root.tar.xz", sha28),
            "20261229_04:18" to SimpleStreamsRootfsItem("20261229_04:18", "images/arch/29/root.tar.xz", sha29),
        )

        val chosen = DistroDownloader.selectCrossVerifiedVersion(laggingMirror, official)
        assertNotNull(chosen)
        assertEquals("20261229_04:18", chosen!!.version)
        assertEquals(sha29, chosen.sha256)
        assertTrue(chosen.crossVerifiedOfficial)

        // Tampered mirror SHA on intersection throws SecurityException
        val tampered = laggingMirror + (
            "20261229_04:18" to SimpleStreamsRootfsItem("20261229_04:18", "images/arch/29/root.tar.xz", "f".repeat(64))
        )
        var tamperCaught = false
        try {
            DistroDownloader.selectCrossVerifiedVersion(tampered, official)
        } catch (_: SecurityException) {
            tamperCaught = true
        }
        assertTrue("Tampered SHA-256 must be rejected", tamperCaught)

        // Offline official degrades cleanly to curated HTTPS mirror
        val offlineChoice = DistroDownloader.selectCrossVerifiedVersion(laggingMirror, null)
        assertNotNull(offlineChoice)
        assertEquals("20261229_04:18", offlineChoice!!.version)
        assertFalse(offlineChoice.crossVerifiedOfficial)
    }

    /* ==================== 4. Speed Tester Cap, Arch ARM Exception & Cache TTL ==================== */

    @Test
    fun speedTester_enforces256KiBCapAndAllowsOfficialArchArmHttpOnly() = runBlocking {
        val hugePayload = ByteArray(1024 * 1024) { 0x42 }
        var ticks = 0L
        val res = DistroMirrorSpeedTester.probeSingle(
            candidate = MirrorProbeCandidate(
                mirrorId = "tuna",
                probeUrl = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/dists/noble/main/binary-arm64/Packages.xz",
            ),
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { u -> fakeHttpConn(u, 200, hugePayload, contentType = "application/x-xz") },
            nanoClock = {
                ticks += 40_000_000L // 40ms per step
                ticks
            },
        )
        assertTrue(res.reachable)
        assertEquals(DistroMirrorSpeedTester.PROBE_MAX_BYTES, res.bytesRead)
        assertEquals(40L, res.ttfbMs)
        assertNotNull(res.throughputMBps)
        assertTrue(res.throughputMBps!! > 1.0)

        // Official Arch ARM HTTP probe succeeds while non-official HTTP fails
        val archArmOfficial = DistroMirrorSpeedTester.probeSingle(
            candidate = MirrorProbeCandidate(
                mirrorId = DistroMirrorCatalog.ID_OFFICIAL,
                probeUrl = "http://mirror.archlinuxarm.org/aarch64/extra/extra.db",
            ),
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { u -> fakeHttpConn(u, 206, ByteArray(65536), contentType = "application/octet-stream") },
        )
        assertTrue(archArmOfficial.reachable)

        val badHttpCustom = DistroMirrorSpeedTester.probeSingle(
            candidate = MirrorProbeCandidate(
                mirrorId = DistroMirrorCatalog.ID_CUSTOM,
                probeUrl = "http://evil.example.com/aarch64/extra/extra.db",
                isCustom = true,
            ),
            resolver = publicResolver,
            localIpsOverride = emptySet(),
            connectionFactory = { u -> fakeHttpConn(u, 206, ByteArray(65536)) },
        )
        assertFalse(badHttpCustom.reachable)
    }

    @Test
    fun speedCache_respectsTtlAndNetworkFingerprint() {
        var now = 1_000L
        val cache = MirrorSpeedCache(ttlMs = 60_000L, clockMs = { now })
        val kWifi = MirrorSpeedCacheKey("ubuntu_24_04", "aarch64", "100:false")
        val kVpn = MirrorSpeedCacheKey("ubuntu_24_04", "aarch64", "100:true")
        val data = mapOf("tuna" to MirrorProbeResult("tuna", "https://t", reachable = true, ttfbMs = 20L))

        cache.put(kWifi, data)
        assertEquals(data, cache.get(kWifi))
        assertNull("VPN toggle must invalidate cache lookup", cache.get(kVpn))

        now += 61_000L
        assertNull("Expired entry must return null", cache.get(kWifi))
    }

    /* ==================== 5. Guest Mirror Applier Scripts & Vault Persistence ==================== */

    @Test
    fun applier_generatesExactPerDistroAndPerArchAtomicScripts() {
        val ubuntuArm = DistroMirrorApplier.buildApplyScript(DistroMirrorCatalog.DISTRO_UBUNTU, "aarch64", "tuna")!!
        assertTrue(ubuntuArm.contains("URIs: https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports"))
        assertTrue(ubuntuArm.contains("Suites: __SUITE__ __SUITE__-updates __SUITE__-backports __SUITE__-security"))
        assertTrue(ubuntuArm.contains("Components: main restricted universe multiverse"))
        assertTrue(ubuntuArm.contains("/etc/apt/sources.list.d/ubuntu.sources"))
        assertTrue(ubuntuArm.contains("<<'AEGIS_MIRROR_EOF'"))
        assertFalse(ubuntuArm.contains("rm -rf /etc/apt/sources.list.d"))

        val debianFau = DistroMirrorApplier.buildApplyScript(DistroMirrorCatalog.DISTRO_DEBIAN_13, "aarch64", "fau")!!
        assertTrue(debianFau.contains("URIs: https://ftp.fau.de/debian"))
        assertTrue(debianFau.contains("URIs: https://security.debian.org/debian-security"))
        assertTrue(debianFau.contains("/etc/apt/sources.list.d/debian.sources"))

        val alpineTuna = DistroMirrorApplier.buildApplyScript(DistroMirrorCatalog.DISTRO_ALPINE, "aarch64", "tuna")!!
        assertTrue(alpineTuna.contains("https://mirrors.tuna.tsinghua.edu.cn/alpine"))
        assertTrue(alpineTuna.contains("/etc/apk/repositories"))
        assertFalse("Must never manually touch /etc/ssl/cert.pem on Alpine 3.21", alpineTuna.contains("/etc/ssl/cert.pem"))

        val archArm = DistroMirrorApplier.buildApplyScript(DistroMirrorCatalog.DISTRO_ARCH, "aarch64", "aliyun")!!
        assertTrue(archArm.contains("Server = https://mirrors.aliyun.com/archlinuxarm/\$arch/\$repo"))
        assertTrue(archArm.contains("Server = http://mirror.archlinuxarm.org/\$arch/\$repo"))

        val archX64 = DistroMirrorApplier.buildApplyScript(DistroMirrorCatalog.DISTRO_ARCH, "x86_64", "aliyun")!!
        assertTrue(archX64.contains("Server = https://mirrors.aliyun.com/archlinux/\$repo/os/\$arch"))
        assertTrue(archX64.contains("Server = https://geo.mirror.pkgbuild.com/\$repo/os/\$arch"))

        assertNull(DistroMirrorApplier.buildApplyScript("", "aarch64", "tuna"))
        assertNull(
            DistroMirrorApplier.buildApplyScript(
                DistroMirrorCatalog.DISTRO_UBUNTU,
                "aarch64",
                DistroMirrorCatalog.ID_CUSTOM,
                "https://evil.com/x\nTrusted: yes",
            )
        )
    }

    @Test
    fun vault_persistsMirrorSettingsAndBackfillsRestoredDistroId() {
        val vault = VaultManager(tmpDir.newFolder("files"), tmpDir.newFolder("cache"))
        val updatedSettings = vault.updateVaultSettings { it.copy(defaultDistroMirrorId = "tuna") }
        assertEquals("tuna", updatedSettings.defaultDistroMirrorId)
        assertEquals("official", vault.updateVaultSettings { it.copy(defaultDistroMirrorId = "nonexistent") }.defaultDistroMirrorId)

        val cfg = vault.allocateSparseInstance(
            name = "ubu",
            distro = "Ubuntu 24.04.5 LTS",
            sizeGb = 4,
            distroId = DistroMirrorCatalog.DISTRO_UBUNTU,
            packageMirrorId = "aliyun",
        )
        assertEquals(DistroMirrorCatalog.DISTRO_UBUNTU, cfg.distroId)
        assertEquals("aliyun", cfg.packageMirrorId)
        assertEquals("", cfg.appliedMirrorKey)

        vault.updateInstanceAppliedMirrorKey(cfg.id, "ubuntu_24_04|aarch64|aliyun|")
        assertEquals("ubuntu_24_04|aarch64|aliyun|", vault.listConfigs().first { it.id == cfg.id }.appliedMirrorKey)

        vault.updateInstanceMirror(cfg.id, DistroMirrorCatalog.ID_CUSTOM, "https://mirror.corp.example/ubuntu-ports")
        val afterCustom = vault.listConfigs().first { it.id == cfg.id }
        assertEquals(DistroMirrorCatalog.ID_CUSTOM, afterCustom.packageMirrorId)
        assertEquals("https://mirror.corp.example/ubuntu-ports", afterCustom.customMirrorUrl)
        assertEquals("", afterCustom.appliedMirrorKey)

        val (slotId, _) = vault.prepareRestoreSlot()
        val restored = vault.commitRestoredSlot(
            slotId,
            BackupManifestDto(name = "restored-deb", distro = "Debian 13 Trixie", sizeGb = 8),
        )
        assertEquals(DistroMirrorCatalog.DISTRO_DEBIAN_13, restored.distroId)
        assertEquals("", restored.appliedMirrorKey)
    }
}
