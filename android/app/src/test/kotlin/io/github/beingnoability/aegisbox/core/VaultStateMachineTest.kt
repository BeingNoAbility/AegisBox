package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudActionId
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudPolicy
import io.github.beingnoability.aegisbox.ui.workspace.ThreeFingerTapAction
import kotlinx.serialization.encodeToString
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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VaultStateMachineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newPaths(): VaultPaths =
        VaultPaths(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))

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

    @Test
    fun roundtripsAllVaultModelsThroughAegisJson() {
        val inst = InstanceConfig(
            id = 1,
            name = "ubuntu-dev",
            distro = "Ubuntu 24.04.5 LTS",
            sizeGb = 8,
            imagePath = "/vault/instances/inst_1/rootfs.img",
            deltaImagePath = "/vault/instances/inst_1/delta.img",
            hasCheckpoint = true,
            hostSocketDir = "/cache/run/ct_1",
            gpuMode = "track1_adreno_turnip",
            driverProfile = "turnip_v25",
            sudoPolicy = "require_token",
            powerProfile = "performance",
            autoStart = true,
            enableOciCtl = true,
        )
        assertEquals(inst, AegisJson.decodeFromString<InstanceConfig>(AegisJson.encodeToString(inst)))

        val hc = OciHealthCheckConfig(
            testCmd = listOf("redis-cli", "ping"),
            tcpPort = 6379,
            intervalSecs = 15,
            timeoutSecs = 5,
            startPeriodSecs = 10,
            retries = 4,
        )
        assertEquals(hc, AegisJson.decodeFromString<OciHealthCheckConfig>(AegisJson.encodeToString(hc)))

        val img = OciImageRecord(
            id = "img_1",
            reference = "redis:7-alpine",
            arch = "arm64",
            configDigest = "sha256:" + "a".repeat(64),
            layerDigests = listOf("sha256:" + "b".repeat(64)),
            entrypoint = listOf("docker-entrypoint.sh"),
            cmd = listOf("redis-server"),
            env = listOf("PATH=/usr/bin"),
            workingDir = "/data",
            user = "redis",
            exposedPorts = listOf(6379),
            totalBytes = 12_345_678L,
            healthcheck = hc,
        )
        assertEquals(img, AegisJson.decodeFromString<OciImageRecord>(AegisJson.encodeToString(img)))

        val ct = OciContainerConfig(
            id = 100,
            name = "demo-cache",
            imageRef = "redis:7-alpine",
            sizeGb = 2,
            ociUidBase = 200_008_000,
            ports = listOf(OciPortConfig(16379, 6379, "tcp", false)),
            volumes = listOf(OciVolumeMountConfig("redis_data", "/data", false)),
            restartPolicy = "unless_stopped",
            secretEnvKeys = listOf("REDIS_PASSWORD"),
            podId = "pod_demo",
            serviceName = "cache",
            healthcheck = hc,
        )
        assertEquals(ct, AegisJson.decodeFromString<OciContainerConfig>(AegisJson.encodeToString(ct)))

        val pod = OciPodRecord(podId = "pod_demo", name = "demo", memberIds = listOf(100, 101))
        assertEquals(pod, AegisJson.decodeFromString<OciPodRecord>(AegisJson.encodeToString(pod)))

        val vol = OciVolumeConfig(name = "redis_data", sizeGb = 4, imagePath = "/vault/volumes/redis_data.img")
        assertEquals(vol, AegisJson.decodeFromString<OciVolumeConfig>(AegisJson.encodeToString(vol)))
    }

    @Test
    fun enforcesTwoStrikeBootCircuitBreakerStateTransitions() {
        val vault = InstanceVault(newPaths())
        vault.setBootAutoStartGlobalEnabled(true)
        assertFalse(vault.isBootCircuitBreakerTripped())

        // Strike 1 and Strike 2 are allowed
        assertTrue(vault.recordBootAttempt(nowMs = 1000L))
        assertFalse(vault.isBootCircuitBreakerTripped())
        assertTrue(vault.recordBootAttempt(nowMs = 2000L))
        assertFalse(vault.isBootCircuitBreakerTripped())

        // Strike 3 without markBootHealthy() MUST trip breaker AND disable global auto-start!
        assertFalse(vault.recordBootAttempt(nowMs = 3000L))
        assertTrue(vault.isBootCircuitBreakerTripped())
        assertFalse(vault.isBootAutoStartGlobalEnabled())

        // Subsequent attempts stay blocked until explicitly reset
        assertFalse(vault.recordBootAttempt(nowMs = 4000L))

        // Reset restores clean state
        vault.resetBootCircuitBreaker()
        assertFalse(vault.isBootCircuitBreakerTripped())
        assertTrue(vault.recordBootAttempt(nowMs = 5000L))
        vault.markBootHealthy(nowMs = 6000L)
        // After markBootHealthy(), counter resets to 0 so 2 more attempts are allowed
        assertTrue(vault.recordBootAttempt(nowMs = 7000L))
        assertTrue(vault.recordBootAttempt(nowMs = 8000L))
    }

    @Test
    fun persistsSettingsAcrossReloads() {
        val paths = newPaths()
        val vault1 = InstanceVault(paths)
        assertEquals(60, vault1.getScreenOffFreezeDelaySec())
        assertFalse(vault1.isBootAutoStartGlobalEnabled())

        vault1.setScreenOffFreezeDelaySec(300)
        vault1.setBootAutoStartGlobalEnabled(true)

        val vault2 = InstanceVault(paths)
        assertEquals(300, vault2.getScreenOffFreezeDelaySec())
        assertTrue(vault2.isBootAutoStartGlobalEnabled())
    }

    @Test
    fun roundtripsWorkstationVaultSettingsAndClampsSensitivity() {
        val paths = newPaths()
        val vault1 = InstanceVault(paths)
        val defaults = vault1.getVaultSettings()
        assertEquals("auto", defaults.desktopAspectMode)
        assertEquals("125", defaults.desktopDisplayScale)
        assertEquals("trackpad", defaults.desktopInputMode)
        assertEquals(1.0f, defaults.desktopTouchSensitivity, 0.001f)
        assertTrue(defaults.desktopNaturalScroll)
        assertFalse(defaults.desktopZeroLatencyTap)
        assertEquals("middle_click", defaults.desktopThreeFingerTap)
        assertFalse(defaults.desktopCutoutSafeArea)
        assertFalse(defaults.desktopAutoFullscreen)
        assertEquals("landscape", defaults.desktopCanvasOrientation)
        assertEquals("landscape", defaults.desktopFullscreenOrientation)
        assertEquals("", defaults.terminalExtraKeysJson)
        assertEquals("", defaults.desktopExtraKeysJson)
        assertFalse(defaults.shareExtraKeysLayout)

        vault1.updateVaultSettings {
            it.copy(
                desktopAspectMode = "1080p",
                desktopDisplayScale = "100",
                desktopInputMode = "direct",
                desktopTouchSensitivity = 9.5f, // clamped to 2.5f
                desktopNaturalScroll = false,
                desktopZeroLatencyTap = true,
                desktopThreeFingerTap = "disabled",
                desktopCutoutSafeArea = true,
                desktopAutoFullscreen = true,
                desktopCanvasOrientation = "portrait",
                desktopFullscreenOrientation = "sensor",
                terminalExtraKeysJson = """{"rows":[[{"primary":"ESC"}]]}""",
                desktopExtraKeysJson = """{"rows":[[{"primary":"TAB"}]]}""",
                shareExtraKeysLayout = true,
            )
        }

        val reloaded = InstanceVault(paths).getVaultSettings()
        assertEquals("1080p", reloaded.desktopAspectMode)
        assertEquals("100", reloaded.desktopDisplayScale)
        assertEquals("direct", reloaded.desktopInputMode)
        assertEquals(2.5f, reloaded.desktopTouchSensitivity, 0.001f)
        assertFalse(reloaded.desktopNaturalScroll)
        assertTrue(reloaded.desktopZeroLatencyTap)
        assertEquals("disabled", reloaded.desktopThreeFingerTap)
        assertTrue(reloaded.desktopCutoutSafeArea)
        assertTrue(reloaded.desktopAutoFullscreen)
        assertEquals("portrait", reloaded.desktopCanvasOrientation)
        assertEquals("sensor", reloaded.desktopFullscreenOrientation)
        assertEquals("""{"rows":[[{"primary":"ESC"}]]}""", reloaded.terminalExtraKeysJson)
        assertEquals("""{"rows":[[{"primary":"TAB"}]]}""", reloaded.desktopExtraKeysJson)
        assertTrue(reloaded.shareExtraKeysLayout)

        // Old settings.json lacking workstation keys decodes safely to defaults
        paths.settingsFile.writeText("""{"screenOffFreezeDelaySec":15,"bootAutoStartEnabled":false,"themeMode":"dark"}""")
        val migrated = InstanceVault(paths).getVaultSettings()
        assertEquals(15, migrated.screenOffFreezeDelaySec)
        assertEquals("dark", migrated.themeMode)
        assertEquals("125", migrated.desktopDisplayScale)
        assertEquals("trackpad", migrated.desktopInputMode)
        assertFalse(migrated.desktopAutoFullscreen)
        assertEquals("landscape", migrated.desktopCanvasOrientation)
        assertEquals("landscape", migrated.desktopFullscreenOrientation)
        assertFalse(migrated.desktopKeepScreenOn)
        assertEquals("edge_tab", migrated.desktopHudStyle)
        assertEquals("right", migrated.desktopHudAnchorEdge)
        assertEquals(0.38f, migrated.desktopHudAnchorYFraction, 0.001f)
        assertEquals(emptyList<String>(), migrated.desktopHudQuickActions)
        assertEquals(13, migrated.terminalFontSizeSp)
    }

    @Test
    fun roundtripsHudAndTerminalVaultSettingsAndValidatesHudPolicy() {
        val paths = newPaths()
        val vault = InstanceVault(paths)
        val defaults = vault.getVaultSettings()
        assertFalse(defaults.desktopKeepScreenOn)
        assertEquals("edge_tab", defaults.desktopHudStyle)
        assertEquals("right", defaults.desktopHudAnchorEdge)
        assertEquals(0.38f, defaults.desktopHudAnchorYFraction, 0.001f)
        assertEquals(emptyList<String>(), defaults.desktopHudQuickActions)
        assertEquals(13, defaults.terminalFontSizeSp)

        vault.updateVaultSettings {
            it.copy(
                desktopKeepScreenOn = true,
                desktopHudStyle = "hidden",
                desktopHudAnchorEdge = "left",
                desktopHudAnchorYFraction = 0.64f,
                desktopHudQuickActions = listOf("fullscreen", "keyboard", "fps"),
                terminalFontSizeSp = 18,
                desktopThreeFingerTap = ThreeFingerTapAction.OPEN_HUD.id,
            )
        }

        val reloaded = InstanceVault(paths).getVaultSettings()
        assertTrue(reloaded.desktopKeepScreenOn)
        assertEquals("hidden", reloaded.desktopHudStyle)
        assertEquals("left", reloaded.desktopHudAnchorEdge)
        assertEquals(0.64f, reloaded.desktopHudAnchorYFraction, 0.001f)
        assertEquals(listOf("fullscreen", "keyboard", "fps"), reloaded.desktopHudQuickActions)
        assertEquals(18, reloaded.terminalFontSizeSp)
        assertEquals("open_hud", reloaded.desktopThreeFingerTap)
        assertEquals(ThreeFingerTapAction.OPEN_HUD, ThreeFingerTapAction.fromId(reloaded.desktopThreeFingerTap))

        // DesktopHudPolicy.resolveQuickActions bounds, ordering, and unknown-ID handling
        assertEquals(DesktopHudPolicy.DEFAULT_QUICK_ACTIONS, DesktopHudPolicy.resolveQuickActions(emptyList()))
        assertEquals(
            DesktopHudPolicy.DEFAULT_QUICK_ACTIONS,
            DesktopHudPolicy.resolveQuickActions(listOf("bogus", "fullscreen")), // < MIN_PINNED_ACTIONS -> default
        )
        assertEquals(
            listOf(DesktopHudActionId.FULLSCREEN, DesktopHudActionId.FPS),
            DesktopHudPolicy.resolveQuickActions(listOf("fps", "unknown_id", "fullscreen", "fps")),
        )
        val allIds = DesktopHudActionId.entries.map { it.id }
        assertEquals(
            DesktopHudPolicy.MAX_PINNED_ACTIONS,
            DesktopHudPolicy.resolveQuickActions(allIds).size,
        )

        // DesktopHudPolicy.toggleQuickAction enforces [2..8], unknown rejection, and default reset
        assertNull(DesktopHudPolicy.toggleQuickAction(emptyList(), "not_a_real_action"))
        val seven = DesktopHudPolicy.toggleQuickAction(emptyList(), DesktopHudActionId.FPS.id)
        assertNotNull(seven)
        assertEquals(7, seven!!.size)
        val eight = DesktopHudPolicy.toggleQuickAction(seven, DesktopHudActionId.CLIPBOARD_SYNC.id)
        assertNotNull(eight)
        assertEquals(8, eight!!.size)
        assertNull(DesktopHudPolicy.toggleQuickAction(eight, DesktopHudActionId.SEND_FILE.id))

        // Removing back to exact DEFAULT_QUICK_ACTIONS normalizes to emptyList()
        val backToSeven = DesktopHudPolicy.toggleQuickAction(eight, DesktopHudActionId.CLIPBOARD_SYNC.id)!!
        assertEquals(emptyList<String>(), DesktopHudPolicy.toggleQuickAction(backToSeven, DesktopHudActionId.FPS.id))

        // Lower bound MIN_PINNED_ACTIONS = 2
        val twoIds = listOf(DesktopHudActionId.FULLSCREEN.id, DesktopHudActionId.KEYBOARD.id)
        assertNull(DesktopHudPolicy.toggleQuickAction(twoIds, DesktopHudActionId.FULLSCREEN.id))
        val threeIds = DesktopHudPolicy.toggleQuickAction(twoIds, DesktopHudActionId.PASTE.id)
        assertNotNull(threeIds)
        assertEquals(3, threeIds!!.size)

        // Anchor normalization
        assertEquals("left", DesktopHudPolicy.normalizeAnchorEdge("left"))
        assertEquals("right", DesktopHudPolicy.normalizeAnchorEdge("right"))
        assertEquals("right", DesktopHudPolicy.normalizeAnchorEdge("top"))
        assertEquals(DesktopHudPolicy.DEFAULT_ANCHOR_Y_FRACTION, DesktopHudPolicy.normalizeAnchorY(Float.NaN), 0.001f)
        assertEquals(DesktopHudPolicy.MIN_ANCHOR_Y_FRACTION, DesktopHudPolicy.normalizeAnchorY(-1f), 0.001f)
        assertEquals(DesktopHudPolicy.MAX_ANCHOR_Y_FRACTION, DesktopHudPolicy.normalizeAnchorY(2f), 0.001f)
    }

    @Test
    fun allocatesNonOverlappingNetdExemptOciUidBlocks() {
        val seen = HashSet<Int>()
        var prev = -1
        for (instId in 100 until 400) {
            val base = VaultPaths.computeOciUidBase(instId)
            val max = base + 99
            assertTrue("Expected base >= 200_008_000, got $base", base >= 200_008_000)
            assertTrue("Expected max < Int.MAX_VALUE, got $max", max < Int.MAX_VALUE)
            assertEquals(8_000, base % 100_000)
            assertEquals(base / 100_000, max / 100_000)
            assertTrue("Block base must increase monotonically", base > prev)
            assertTrue("Block base must be unique", seen.add(base))
            prev = base
        }
    }

    @Test
    fun rejectsZipSlipAndExcessiveEntriesInImportDriverProfile() {
        val vault = InstanceVault(newPaths())

        val slipZip = buildZip(listOf("../../evil.so" to "ELF".toByteArray()))
        try {
            vault.importDriverProfile("malicious.zip", ByteArrayInputStream(slipZip))
            fail("Expected zip-slip rejection")
        } catch (_: SecurityException) {
            assertTrue(vault.listDriverProfiles().isEmpty())
        }

        val absZip = buildZip(listOf("/system/lib64/evil.so" to "ELF".toByteArray()))
        try {
            vault.importDriverProfile("abs.zip", ByteArrayInputStream(absZip))
            fail("Expected absolute path zip-slip rejection")
        } catch (_: SecurityException) {
            assertTrue(vault.listDriverProfiles().isEmpty())
        }

        val bombZip = buildZip((1..35).map { "lib_$it.so" to byteArrayOf(1) })
        try {
            vault.importDriverProfile("bomb.zip", ByteArrayInputStream(bombZip))
            fail("Expected zip entry-count cap rejection")
        } catch (_: IllegalArgumentException) {
            assertTrue(vault.listDriverProfiles().isEmpty())
        }
    }

    @Test
    fun importsValidDriverZipAndSkipsMetaJson() {
        val paths = newPaths()
        val vault = InstanceVault(paths)
        val validLinuxTurnipSo = ElfDriverInspectorTest.buildElf64So(
            machine = ElfDriverInspector.expectedHostElfMachine(),
            needed = listOf("libc.so.6"),
        )
        val zip = buildZip(
            listOf(
                "turnip/libvulkan_freedreno.so" to validLinuxTurnipSo,
                "turnip/freedreno_icd.json" to """{"ICD":{}}""".toByteArray(),
                "meta.json" to """{"name":"adrenotools"}""".toByteArray(),
            )
        )
        val profile = vault.importDriverProfile("turnip_25.zip", ByteArrayInputStream(zip))
        assertEquals("turnip_25", profile)
        val dir = vault.driverProfileDir(profile)
        assertNotNull(dir)
        assertTrue(File(dir, "libvulkan_freedreno.so").isFile)
        assertTrue(File(dir, "freedreno_icd.json").isFile)
        assertFalse(File(dir, "meta.json").exists())
        // Path traversal lookup returns null
        assertNull(vault.driverProfileDir("../instances"))
    }

    @Test
    fun resolvesEffectiveDriverDirProtectsOfficialTurnipNamespaceAndHidesTempDirs() {
        val paths = newPaths()
        val vault = InstanceVault(paths)
        val validSo = ElfDriverInspectorTest.buildElf64So(
            machine = ElfDriverInspector.expectedHostElfMachine(),
            needed = listOf("libc.so.6"),
        )

        // Reserved official ID and dot-prefixed profile names must be rejected by importDriverProfile
        for (reserved in listOf("aegis-turnip-official.zip", "AEGIS-TURNIP-OFFICIAL.so", ".turnip-tmp.zip", ".hidden.so")) {
            try {
                val payload = if (reserved.endsWith(".zip")) {
                    buildZip(listOf("libvulkan_freedreno.so" to validSo))
                } else {
                    validSo
                }
                vault.importDriverProfile(reserved, ByteArrayInputStream(payload))
                fail("Expected SecurityException rejecting reserved profile $reserved")
            } catch (_: SecurityException) {
                // expected
            }
        }

        // Import one legitimate custom profile
        val customProfile = vault.importDriverProfile(
            "custom_turnip.zip",
            ByteArrayInputStream(buildZip(listOf("libvulkan_freedreno.so" to validSo))),
        )
        assertEquals("custom_turnip", customProfile)

        // Before official Turnip is installed: auto + blank -> null
        val autoCfg = InstanceConfig(id = 1, name = "auto", distro = "Ubuntu", sizeGb = 8, gpuMode = "auto", driverProfile = "")
        val track1Cfg = autoCfg.copy(id = 2, gpuMode = "track1_adreno_turnip")
        val track2Cfg = autoCfg.copy(id = 3, gpuMode = "track2_virgl_venus")
        val track3Cfg = autoCfg.copy(id = 4, gpuMode = "track3_software")
        val explicitCfg = autoCfg.copy(id = 5, driverProfile = customProfile)

        assertFalse(vault.isOfficialTurnipInstalled())
        assertNull(vault.resolveEffectiveDriverDir(autoCfg))
        assertNull(vault.resolveEffectiveDriverDir(track1Cfg))
        assertEquals(vault.driverProfileDir(customProfile), vault.resolveEffectiveDriverDir(explicitCfg))

        // Install official dual-libc Turnip directory + create a temp .turnip-staging dir
        val officialDir = File(paths.driversRoot, InstanceVault.OFFICIAL_TURNIP_PROFILE_ID)
        File(officialDir, TurnipRuntimeDownloader.GLIBC_VARIANT_PATH).apply {
            parentFile?.mkdirs()
            writeBytes(validSo)
        }
        File(officialDir, TurnipRuntimeDownloader.MUSL_VARIANT_PATH).apply {
            parentFile?.mkdirs()
            writeBytes(validSo)
        }
        File(officialDir, TurnipRuntimeDownloader.INSTALLED_META_FILENAME).writeText(
            """{"schema_version":1,"version":"25.1.0-aegis1","mesa_version":"25.1.0","installed_at_epoch_ms":1234,"total_bytes":1024}""",
        )
        File(paths.driversRoot, ".turnip-staging-999").mkdirs()

        // listDriverProfiles hides both aegis-turnip-official and .turnip-*
        assertEquals(listOf("custom_turnip"), vault.listDriverProfiles())
        assertTrue(vault.isOfficialTurnipInstalled())
        val st = vault.officialTurnipStatus()
        assertEquals("25.1.0-aegis1", st.version)
        assertEquals("25.1.0", st.mesaVersion)

        // Effective driver resolution rules
        assertEquals(officialDir, vault.resolveEffectiveDriverDir(autoCfg))
        assertEquals(officialDir, vault.resolveEffectiveDriverDir(track1Cfg))
        assertNull(vault.resolveEffectiveDriverDir(track2Cfg))
        assertNull(vault.resolveEffectiveDriverDir(track3Cfg))
        assertEquals(vault.driverProfileDir(customProfile), vault.resolveEffectiveDriverDir(explicitCfg))

        // deleteDriverProfile must ignore reserved official ID
        vault.deleteDriverProfile(InstanceVault.OFFICIAL_TURNIP_PROFILE_ID)
        assertTrue(vault.isOfficialTurnipInstalled())

        // removeOfficialTurnip removes official bundle while preserving custom profile
        assertTrue(vault.removeOfficialTurnip())
        assertFalse(vault.isOfficialTurnipInstalled())
        assertNull(vault.resolveEffectiveDriverDir(autoCfg))
        assertEquals(listOf("custom_turnip"), vault.listDriverProfiles())
    }

    @Test
    fun garbageCollectsUnreferencedOciBlobsWhileKeepingSharedBlobs() {
        val paths = newPaths()
        val ociVault = OciVault(paths)
        val sharedHex = "1".repeat(64)
        val onlyImg1Hex = "2".repeat(64)
        val onlyImg2Hex = "3".repeat(64)
        val cfg1Hex = "4".repeat(64)
        val cfg2Hex = "5".repeat(64)
        val partFile = File(paths.ociBlobsDir, "6".repeat(64) + ".part")

        for (h in listOf(sharedHex, onlyImg1Hex, onlyImg2Hex, cfg1Hex, cfg2Hex)) {
            File(paths.ociBlobsDir, h).writeText("blob-$h")
        }
        partFile.writeText("in-progress")

        val img1 = OciImageRecord(
            id = "img_1",
            reference = "app:v1",
            arch = "arm64",
            configDigest = "sha256:$cfg1Hex",
            layerDigests = listOf("sha256:$sharedHex", "sha256:$onlyImg1Hex"),
            entrypoint = emptyList(),
            cmd = listOf("/bin/sh"),
            env = emptyList(),
            workingDir = "/",
            user = "",
            exposedPorts = emptyList(),
            totalBytes = 100L,
        )
        val img2 = img1.copy(
            id = "img_2",
            reference = "app:v2",
            configDigest = "sha256:$cfg2Hex",
            layerDigests = listOf("sha256:$sharedHex", "sha256:$onlyImg2Hex"),
        )
        ociVault.saveOrReplaceOciImage(img1)
        ociVault.saveOrReplaceOciImage(img2)

        ociVault.deleteOciImage("img_1")

        // Unreferenced blobs of img_1 are deleted; shared + img_2 + in-progress .part survive!
        assertFalse(File(paths.ociBlobsDir, onlyImg1Hex).exists())
        assertFalse(File(paths.ociBlobsDir, cfg1Hex).exists())
        assertTrue(File(paths.ociBlobsDir, sharedHex).exists())
        assertTrue(File(paths.ociBlobsDir, onlyImg2Hex).exists())
        assertTrue(File(paths.ociBlobsDir, cfg2Hex).exists())
        assertTrue(partFile.exists())
    }

    @Test
    fun persistsInstanceUpdatesAndCheckpointsCleanly() {
        val paths = newPaths()
        val vault = InstanceVault(paths)
        val cfg = vault.allocateSparseInstance("devbox", "Ubuntu 24.04.5 LTS", 1)
        assertEquals(1, cfg.id)
        assertFalse(cfg.hasCheckpoint)

        vault.updateInstanceGpu(cfg.id, "track1_adreno_turnip", "turnip_v25")
        vault.updateInstanceSudoPolicy(cfg.id, "require_token")
        vault.updateInstancePowerProfile(cfg.id, "server")
        vault.updateInstanceAutoStart(cfg.id, true)
        vault.updateInstanceOciCtl(cfg.id, true)
        vault.allocateCheckpointDelta(cfg.id, 1)

        val reloaded = vault.listConfigs().single()
        assertEquals("track1_adreno_turnip", reloaded.gpuMode)
        assertEquals("turnip_v25", reloaded.driverProfile)
        assertEquals("require_token", reloaded.sudoPolicy)
        assertEquals("server", reloaded.powerProfile)
        assertTrue(reloaded.autoStart)
        assertTrue(reloaded.enableOciCtl)
        assertTrue(reloaded.hasCheckpoint)

        assertTrue(vault.deleteCheckpointDelta(cfg.id))
        assertFalse(vault.listConfigs().single().hasCheckpoint)

        // Guest locale defaults, allocation, update & normalization
        assertEquals(DistroLocaleScripts.LOCALE_EN, reloaded.guestLocale)
        val updatedZh = vault.updateInstanceGuestLocale(cfg.id, DistroLocaleScripts.LOCALE_ZH_CN)
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, updatedZh?.guestLocale)
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, vault.listConfigs().single().guestLocale)
        val normalizedBad = vault.updateInstanceGuestLocale(cfg.id, "invalid_locale")
        assertEquals(DistroLocaleScripts.LOCALE_EN, normalizedBad?.guestLocale)
        val cfgZh = vault.allocateSparseInstance("zh-host", "Ubuntu 24.04.5 LTS", 1, guestLocale = DistroLocaleScripts.LOCALE_ZH_CN)
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, cfgZh.guestLocale)

        // Desktop networkMode defaults to "transparent", persists "host_shared", and sanitizes invalid values
        assertEquals("transparent", reloaded.networkMode)
        val shared = vault.updateInstanceNetworkMode(cfg.id, "host_shared")
        assertEquals("host_shared", shared?.networkMode)
        assertEquals("host_shared", vault.listConfigs().first { it.id == cfg.id }.networkMode)
        val badNet = vault.updateInstanceNetworkMode(cfg.id, "bogus_mode")
        assertEquals("transparent", badNet?.networkMode)
        assertNull(vault.updateInstanceNetworkMode(999, "host_shared"))
    }

    @Test
    fun commitsAndSanitizesRestoredBackupManifestSlot() {
        val paths = newPaths()
        val vault = InstanceVault(paths)
        val (slotId, _) = vault.prepareRestoreSlot()
        val manifest = BackupManifestDto(
            name = "my\u0000host\nname",
            distro = "Debian 13",
            sizeGb = 6,
            gpuMode = "invalid_gpu",
            sudoPolicy = "invalid_sudo",
        )
        val cfg = vault.commitRestoredSlot(slotId, manifest)
        assertEquals("myhostname", cfg.name)
        assertEquals("auto", cfg.gpuMode)
        assertEquals("passwordless", cfg.sudoPolicy)
        assertEquals(6, cfg.sizeGb)
    }

    @Test
    fun rollsBackAndCommitsRecreatedOciRootfsLosslessly() {
        val paths = newPaths()
        val ociVault = OciVault(paths)
        val imgFile = paths.instanceImageFile(100).apply {
            parentFile?.mkdirs()
            writeText("ORIGINAL_ROOTFS")
        }

        val (fresh, bak) = ociVault.beginRecreateOciRootfs(100, 1)
        assertNotNull(bak)
        assertTrue(fresh.exists())
        ociVault.rollbackRecreateOciRootfs(100, bak)
        assertEquals("ORIGINAL_ROOTFS", imgFile.readText())

        val (_, bak2) = ociVault.beginRecreateOciRootfs(100, 1)
        ociVault.commitRecreateOciRootfs(bak2)
        assertFalse(bak2!!.exists())
        assertTrue(imgFile.exists())
    }

    @Test
    fun sanitizesAndDeduplicatesOciMirrors() {
        val ociVault = OciVault(newPaths())
        ociVault.saveOciMirrors(
            listOf(
                "https://mirror.gcr.io/",
                "MIRROR.GCR.IO",
                "http://docker.1ms.run",
                "evil.com/path/inject",
                "bad?query=1",
                "user@evil.com",
            )
        )
        assertEquals(listOf("mirror.gcr.io", "docker.1ms.run"), ociVault.listOciMirrors())
    }

    @Test
    fun managesPodsAndRemovesEmptyPodsWhenLastMemberDeleted() {
        val ociVault = OciVault(newPaths())
        ociVault.saveOrReplaceOciPod(OciPodRecord("pod_a", "a", listOf(100, 101)))
        ociVault.removeMemberFromOciPods(100)
        assertEquals(listOf(101), ociVault.listOciPods().single().memberIds)

        ociVault.removeMemberFromOciPods(101)
        assertTrue(ociVault.listOciPods().isEmpty())
    }
}
