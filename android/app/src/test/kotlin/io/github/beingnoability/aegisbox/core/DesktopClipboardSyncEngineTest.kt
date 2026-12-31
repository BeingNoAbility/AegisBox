package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopClipboardSyncEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeClock(var now: Long = 1_000L) {
        fun tick(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }

    @Test
    fun zeroToastGatesNeverInvokeReadText() {
        val clock = FakeClock(1_000L)
        val engine = DesktopClipboardSyncEngine(nowMs = clock::tick, minIntervalMs = 250L)
        var readTextCalls = 0
        val countingRead: () -> String? = {
            readTextCalls++
            "should-not-be-read"
        }
        val normalMeta = AndroidClipMeta(
            timestampMs = 100L,
            isSensitive = false,
            isText = true,
            isAegisOrigin = false,
        )

        // Gate 0a: disabled + unfocused
        assertEquals(AndroidToLinuxAction.Skip, engine.onAndroidClipboardEvent(normalMeta, countingRead))
        assertEquals(0, readTextCalls)

        // Gate 0b: enabled + unfocused
        assertFalse(engine.setSyncEnabled(true))
        assertEquals(AndroidToLinuxAction.Skip, engine.onAndroidClipboardEvent(normalMeta, countingRead))
        assertEquals(0, readTextCalls)

        // Gate 0c: disabled + focused
        assertFalse(engine.setSyncEnabled(false))
        assertFalse(engine.setDesktopFocused(true))
        assertEquals(AndroidToLinuxAction.Skip, engine.onAndroidClipboardEvent(normalMeta, countingRead))
        assertEquals(0, readTextCalls)

        // Activate both
        assertTrue(engine.setSyncEnabled(true))

        // Gate 1a: Aegis-origin custom extra
        val aegisMeta = normalMeta.copy(timestampMs = 101L, isAegisOrigin = true)
        assertEquals(AndroidToLinuxAction.Skip, engine.onAndroidClipboardEvent(aegisMeta, countingRead))
        assertEquals(0, readTextCalls)

        // Gate 1b: OEM stripped extra, but recorded Android write timestamp matches
        engine.recordAndroidClipWritten(202L)
        val oemEchoMeta = normalMeta.copy(timestampMs = 202L, isAegisOrigin = false)
        assertEquals(AndroidToLinuxAction.Skip, engine.onAndroidClipboardEvent(oemEchoMeta, countingRead))
        assertEquals(0, readTextCalls)

        // Gate 3: sensitive clip (password / OTP / private key)
        val sensitiveMeta = normalMeta.copy(timestampMs = 303L, isSensitive = true)
        assertEquals(AndroidToLinuxAction.Skip, engine.onAndroidClipboardEvent(sensitiveMeta, countingRead))
        assertEquals(0, readTextCalls)

        // Gate 4: non-text clip (image / file URI)
        val imageMeta = normalMeta.copy(timestampMs = 404L, isText = false)
        assertEquals(AndroidToLinuxAction.Skip, engine.onAndroidClipboardEvent(imageMeta, countingRead))
        assertEquals(0, readTextCalls)

        // Gate 2: repeated focus on unchanged Android clipboard timestamp
        assertEquals(
            AndroidToLinuxAction.PushToLinux("hello"),
            engine.onAndroidClipboardEvent(normalMeta.copy(timestampMs = 505L)) {
                readTextCalls++
                "hello"
            },
        )
        assertEquals(1, readTextCalls)
        assertFalse(engine.setDesktopFocused(false))
        assertTrue(engine.setDesktopFocused(true))
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(normalMeta.copy(timestampMs = 505L), countingRead),
        )
        assertEquals(1, readTextCalls)
    }

    @Test
    fun sensitiveClipClearsLastSyncedHashSoLaterLinuxRecopyIsAccepted() {
        val clock = FakeClock(1_000L)
        val engine = DesktopClipboardSyncEngine(nowMs = clock::tick, minIntervalMs = 250L)
        engine.setSyncEnabled(true)
        engine.setDesktopFocused(true)

        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("shared-snippet"),
            engine.onRemoteLinuxClipboard("shared-snippet".toByteArray(Charsets.UTF_8)),
        )

        var readCalls = 0
        val sensitiveMeta = AndroidClipMeta(
            timestampMs = 2_000L,
            isSensitive = true,
            isText = true,
            isAegisOrigin = false,
        )
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(sensitiveMeta) {
                readCalls++
                "my-password"
            },
        )
        assertEquals(0, readCalls)

        clock.advance(300L)
        // Because sensitive clip invalidated lastSyncedSha256, re-copying "shared-snippet" in Linux syncs again.
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("shared-snippet"),
            engine.onRemoteLinuxClipboard("shared-snippet".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun nonTextClipClearsLastSyncedHashSoLaterLinuxRecopyIsAccepted() {
        val clock = FakeClock(1_000L)
        val engine = DesktopClipboardSyncEngine(nowMs = clock::tick, minIntervalMs = 250L)
        engine.setSyncEnabled(true)
        engine.setDesktopFocused(true)

        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("terminal-cmd"),
            engine.onRemoteLinuxClipboard("terminal-cmd".toByteArray(Charsets.UTF_8)),
        )

        var readCalls = 0
        val imageMeta = AndroidClipMeta(
            timestampMs = 2_500L,
            isSensitive = false,
            isText = false,
            isAegisOrigin = false,
        )
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(imageMeta) {
                readCalls++
                null
            },
        )
        assertEquals(0, readCalls)

        clock.advance(300L)
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("terminal-cmd"),
            engine.onRemoteLinuxClipboard("terminal-cmd".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun threeLayerEchoPreventionBlocksRoundtripAndClipmanBounceBack() {
        val clock = FakeClock(1_000L)
        val engine = DesktopClipboardSyncEngine(nowMs = clock::tick, minIntervalMs = 250L)
        engine.setSyncEnabled(true)
        engine.setDesktopFocused(true)

        // Linux -> Android
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("alpha"),
            engine.onRemoteLinuxClipboard("alpha".toByteArray(Charsets.UTF_8)),
        )
        engine.recordAndroidClipWritten(5_000L)

        // Layer 1 & 2: origin extra and timestamp fallback skip with zero reads
        var readCalls = 0
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(5_000L, false, true, true)) {
                readCalls++
                "alpha"
            },
        )
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(5_000L, false, true, false)) {
                readCalls++
                "alpha"
            },
        )
        assertEquals(0, readCalls)

        // Layer 3a: even if OEM strips extra AND mutates timestamp, SHA-256 hash dedupe suppresses echo
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(5_001L, false, true, false)) {
                readCalls++
                "alpha"
            },
        )
        assertEquals(1, readCalls)
        // Refocusing with timestamp 5001 now hits Gate 2 (no second read)
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(5_001L, false, true, false)) {
                readCalls++
                "alpha"
            },
        )
        assertEquals(1, readCalls)

        // Layer 3b: Android -> Linux -> Linux echo suppressed by SHA-256
        clock.advance(300L)
        assertEquals(
            AndroidToLinuxAction.PushToLinux("beta"),
            engine.onAndroidClipboardEvent(AndroidClipMeta(6_000L, false, true, false)) { "beta" },
        )
        assertEquals(
            LinuxToAndroidAction.Skip,
            engine.onRemoteLinuxClipboard("beta".toByteArray(Charsets.UTF_8)),
        )

        // Layer 3c: manual paste of a sensitive password blocks xfce4-clipman bounce-back to Android
        clock.advance(300L)
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(7_000L, true, true, false)) { "S3cr3t!Pass" },
        )
        engine.onManualPasteToLinux("S3cr3t!Pass")
        assertEquals(
            LinuxToAndroidAction.Skip,
            engine.onRemoteLinuxClipboard("S3cr3t!Pass".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun rateLimitingEnforcesMinIntervalIndependentlyPerDirection() {
        val clock = FakeClock(1_000L)
        val engine = DesktopClipboardSyncEngine(nowMs = clock::tick, minIntervalMs = 250L)
        engine.setSyncEnabled(true)
        engine.setDesktopFocused(true)

        // Android -> Linux rate limit
        assertEquals(
            AndroidToLinuxAction.PushToLinux("a1"),
            engine.onAndroidClipboardEvent(AndroidClipMeta(10L, false, true, false)) { "a1" },
        )
        var blockedReads = 0
        clock.advance(100L) // t = 1100
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(11L, false, true, false)) {
                blockedReads++
                "a2"
            },
        )
        clock.advance(149L) // t = 1249 (< 250ms)
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(11L, false, true, false)) {
                blockedReads++
                "a2"
            },
        )
        assertEquals(0, blockedReads)

        clock.advance(1L) // t = 1250 (== 250ms)
        assertEquals(
            AndroidToLinuxAction.PushToLinux("a2"),
            engine.onAndroidClipboardEvent(AndroidClipMeta(11L, false, true, false)) { "a2" },
        )

        // Opposite direction (Linux -> Android) is NOT blocked by Android -> Linux push 10ms ago
        clock.advance(10L) // t = 1260
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("l1"),
            engine.onRemoteLinuxClipboard("l1".toByteArray(Charsets.UTF_8)),
        )

        // Linux -> Android rate limit
        clock.advance(100L) // t = 1360
        assertEquals(
            LinuxToAndroidAction.Skip,
            engine.onRemoteLinuxClipboard("l2".toByteArray(Charsets.UTF_8)),
        )
        clock.advance(149L) // t = 1509
        assertEquals(
            LinuxToAndroidAction.Skip,
            engine.onRemoteLinuxClipboard("l2".toByteArray(Charsets.UTF_8)),
        )
        clock.advance(1L) // t = 1510 (== 250ms since 1260)
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("l2"),
            engine.onRemoteLinuxClipboard("l2".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun sizeLimitsEmptyPayloadsAndMultibyteUtf8Roundtrip() {
        val clock = FakeClock(1_000L)
        val engine = DesktopClipboardSyncEngine(nowMs = clock::tick, minIntervalMs = 0L)
        engine.setSyncEnabled(true)
        engine.setDesktopFocused(true)

        // Empty / null rejected
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(1L, false, true, false)) { "" },
        )
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(2L, false, true, false)) { null },
        )
        assertEquals(LinuxToAndroidAction.Skip, engine.onRemoteLinuxClipboard(ByteArray(0)))

        // Exact 256 KiB via 4-byte emoji (65536 * 4 = 262144 bytes) accepted; +1 byte rejected
        val maxEmoji = "🚀".repeat(NativeDisplayBridge.MAX_CLIPBOARD_BYTES / 4)
        assertEquals(NativeDisplayBridge.MAX_CLIPBOARD_BYTES, maxEmoji.toByteArray(Charsets.UTF_8).size)
        val overMaxEmoji = maxEmoji + "a"
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(3L, false, true, false)) { overMaxEmoji },
        )
        assertEquals(
            LinuxToAndroidAction.Skip,
            engine.onRemoteLinuxClipboard(overMaxEmoji.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(
            AndroidToLinuxAction.PushToLinux(maxEmoji),
            engine.onAndroidClipboardEvent(AndroidClipMeta(4L, false, true, false)) { maxEmoji },
        )
        val exactAscii = "x".repeat(NativeDisplayBridge.MAX_CLIPBOARD_BYTES)
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid(exactAscii),
            engine.onRemoteLinuxClipboard(exactAscii.toByteArray(Charsets.UTF_8)),
        )

        // Mixed CJK + 4-byte emoji + ZWJ sequence + multiline roundtrip
        val richText = "你好 AegisBox 🚀👨‍👩‍👧‍👦\nこんにちは\tline2"
        assertEquals(
            AndroidToLinuxAction.PushToLinux(richText),
            engine.onAndroidClipboardEvent(AndroidClipMeta(5L, false, true, false)) { richText },
        )
        val richText2 = "Linux -> Android 中文测试 🎉🔥\n  indented"
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid(richText2),
            engine.onRemoteLinuxClipboard(richText2.toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun disablingOrUnfocusingImmediatelyBlocksRemoteLinuxWritesAndResetClearsState() {
        val clock = FakeClock(1_000L)
        val engine = DesktopClipboardSyncEngine(nowMs = clock::tick, minIntervalMs = 250L)
        engine.setSyncEnabled(true)
        engine.setDesktopFocused(true)

        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("x1"),
            engine.onRemoteLinuxClipboard("x1".toByteArray(Charsets.UTF_8)),
        )
        clock.advance(300L)

        // Unfocus immediately blocks remote Linux writes
        assertFalse(engine.setDesktopFocused(false))
        assertFalse(engine.isActive())
        assertEquals(
            LinuxToAndroidAction.Skip,
            engine.onRemoteLinuxClipboard("x2".toByteArray(Charsets.UTF_8)),
        )

        // Refocus re-enables immediately
        assertTrue(engine.setDesktopFocused(true))
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("x2"),
            engine.onRemoteLinuxClipboard("x2".toByteArray(Charsets.UTF_8)),
        )

        // Disable immediately blocks remote Linux writes and clears last-seen timestamp for clean re-enable
        assertEquals(
            AndroidToLinuxAction.PushToLinux("a-prev"),
            engine.onAndroidClipboardEvent(AndroidClipMeta(90L, false, true, false)) { "a-prev" },
        )
        assertFalse(engine.setSyncEnabled(false))
        assertFalse(engine.isActive())
        assertEquals(
            LinuxToAndroidAction.Skip,
            engine.onRemoteLinuxClipboard("x3".toByteArray(Charsets.UTF_8)),
        )
        assertTrue(engine.setSyncEnabled(true))
        assertEquals(
            AndroidToLinuxAction.PushToLinux("a-prev"),
            engine.onAndroidClipboardEvent(AndroidClipMeta(90L, false, true, false)) { "a-prev" },
        )

        // resetSession clears everything cleanly
        engine.resetSession(keepEnabled = true)
        assertTrue(engine.isSyncEnabled())
        assertFalse(engine.isDesktopFocused())
        assertFalse(engine.isActive())

        engine.resetSession()
        assertFalse(engine.isSyncEnabled())
        assertFalse(engine.isDesktopFocused())
    }

    @Test
    fun engineRetainsNoPlaintextStringFieldsInMemory() {
        val textFields = DesktopClipboardSyncEngine::class.java.declaredFields.filter { field ->
            CharSequence::class.java.isAssignableFrom(field.type)
        }
        assertTrue("Engine must store SHA-256 hashes only, never plaintext strings", textFields.isEmpty())
    }

    @Test
    fun vaultManagerPersistsClipboardSyncAndAboxRestoreDefaultsOff() {
        val filesDir = tempFolder.newFolder("vault_files")
        val cacheDir = tempFolder.newFolder("vault_cache")
        val vault = VaultManager(filesDir, cacheDir)

        val created = vault.allocateSparseInstance("dev-box", "Ubuntu 24.04", sizeGb = 4)
        assertFalse(created.clipboardSync)

        val enabled = vault.updateInstanceClipboardSync(created.id, true)
        assertNotNull(enabled)
        assertTrue(enabled!!.clipboardSync)
        assertNull(vault.updateInstanceClipboardSync(999, true))

        // Reload from disk to verify atomic persistence in instances.json
        val reloaded = VaultManager(filesDir, cacheDir).listConfigs().first { it.id == created.id }
        assertTrue(reloaded.clipboardSync)

        val disabled = vault.updateInstanceClipboardSync(created.id, false)
        assertNotNull(disabled)
        assertFalse(disabled!!.clipboardSync)

        // .abox restore must NEVER silently enable clipboard sync
        val (restoreId, _) = vault.prepareRestoreSlot()
        val restored = vault.commitRestoredSlot(
            restoreId,
            BackupManifestDto(name = "imported-box", distro = "Debian 12", sizeGb = 4),
        )
        assertFalse(restored.clipboardSync)
    }

    @Test
    fun onPresenterReconnectedResetsGatesOnlyWhenLastSyncWasFromAndroid() {
        var clock = 1_000L
        val engine = DesktopClipboardSyncEngine(nowMs = { clock }, minIntervalMs = 250L)
        engine.setSyncEnabled(true)
        engine.setDesktopFocused(true)

        // Initially nothing was synced -> reconnect must NOT trigger an Android clipboard read
        assertFalse(engine.onPresenterReconnected())

        // Android -> Linux sync: presenter now owns X11 CLIPBOARD
        assertEquals(
            AndroidToLinuxAction.PushToLinux("hello-from-android"),
            engine.onAndroidClipboardEvent(AndroidClipMeta(100L, false, true, false)) { "hello-from-android" },
        )

        // Auto-fullscreen / rotation / RandR restarts aegis-presenter 100ms later
        clock += 100L
        assertTrue(engine.onPresenterReconnected())
        assertEquals(
            AndroidToLinuxAction.PushToLinux("hello-from-android"),
            engine.onAndroidClipboardEvent(AndroidClipMeta(100L, false, true, false)) { "hello-from-android" },
        )

        // Sensitive clip after presenter reconnect MUST still be blocked with 0 readText() calls
        clock += 100L
        assertTrue(engine.onPresenterReconnected())
        var readCalls = 0
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(200L, true, true, false)) {
                readCalls++
                "pw-secret"
            },
        )
        assertEquals(0, readCalls)

        // Linux -> Android sync: Linux owns X11 CLIPBOARD -> presenter reconnect must NOT re-read Android
        clock += 500L
        assertEquals(
            LinuxToAndroidAction.WriteToAndroid("from-linux"),
            engine.onRemoteLinuxClipboard("from-linux".toByteArray(Charsets.UTF_8)),
        )
        engine.recordAndroidClipWritten(300L)
        assertFalse(engine.onPresenterReconnected())
        assertEquals(
            AndroidToLinuxAction.Skip,
            engine.onAndroidClipboardEvent(AndroidClipMeta(300L, false, true, false)) {
                readCalls++
                "from-linux"
            },
        )
        assertEquals(0, readCalls)
    }
}
