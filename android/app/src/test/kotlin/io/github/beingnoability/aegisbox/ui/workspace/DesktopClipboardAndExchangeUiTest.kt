package io.github.beingnoability.aegisbox.ui.workspace

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.linux.InstanceClipboardSyncRow
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
class DesktopClipboardAndExchangeUiTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun desktopControlPanelTransferSectionActionsAndHotToggleContract() {
        var syncEnabled by mutableStateOf(false)
        var canToggleSync by mutableStateOf(true)
        var canExchange by mutableStateOf(true)
        var connected by mutableStateOf(true)
        var pasteClicks = 0
        var syncToggles = 0
        var sendClicks = 0
        var exportClicks = 0
        var collapseClicks = 0

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                DesktopControlPanel(
                    desktop = DesktopUiState(desktopConnected = connected),
                    showImeBar = false,
                    onToggleFullscreen = {},
                    onToggleTouchpad = {},
                    onSelectPreset = {},
                    onToggleFps = {},
                    onToggleIme = {},
                    onPasteClipboard = { pasteClicks++ },
                    onToggleExternalMonitor = {},
                    onReconnect = {},
                    onCollapse = { collapseClicks++ },
                    clipboardSyncEnabled = syncEnabled,
                    canToggleClipboardSync = canToggleSync,
                    canExchangeFiles = canExchange,
                    onToggleClipboardSync = {
                        syncToggles++
                        syncEnabled = !syncEnabled
                    },
                    onSendExchangeFile = { sendClicks++ },
                    onExportExchangeFile = { exportClicks++ },
                )
            }
        }

        rule.onNodeWithTag("desktop_hud_section_transfer").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Clipboard & Files").assertIsDisplayed()

        // Hot-toggle Clip Sync MUST NOT collapse HUD
        rule.onNodeWithTag("desktop_hud_clipboard_sync").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(1, syncToggles)
        assertTrue(syncEnabled)
        assertEquals("Clip Sync must hot-toggle without collapsing HUD", 0, collapseClicks)

        // Paste collapses HUD
        rule.onNodeWithTag("desktop_hud_paste").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(1, pasteClicks)
        assertEquals(1, collapseClicks)

        // Send File & Export File invoke callbacks and collapse HUD
        rule.onNodeWithTag("desktop_hud_exchange_send").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(1, sendClicks)
        assertEquals(2, collapseClicks)

        rule.onNodeWithTag("desktop_hud_exchange_export").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(1, exportClicks)
        assertEquals(3, collapseClicks)

        // Disabled states gate every transfer pill
        rule.runOnIdle {
            connected = false
            canToggleSync = false
            canExchange = false
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_paste").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("desktop_hud_clipboard_sync").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("desktop_hud_exchange_send").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("desktop_hud_exchange_export").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun desktopControlPanelFitsNarrow360dpAt130PercentFontScale() {
        var syncClicks = 0
        var sendClicks = 0
        var exportClicks = 0
        var pasteClicks = 0

        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(Modifier.fillMaxSize().testTag("narrow_viewport")) {
                        DesktopControlPanel(
                            desktop = DesktopUiState(desktopConnected = true),
                            showImeBar = false,
                            onToggleFullscreen = {},
                            onToggleTouchpad = {},
                            onSelectPreset = {},
                            onToggleFps = {},
                            onToggleIme = {},
                            onPasteClipboard = { pasteClicks++ },
                            onToggleExternalMonitor = {},
                            onReconnect = {},
                            onCollapse = {},
                            clipboardSyncEnabled = true,
                            canToggleClipboardSync = true,
                            canExchangeFiles = true,
                            onToggleClipboardSync = { syncClicks++ },
                            onSendExchangeFile = { sendClicks++ },
                            onExportExchangeFile = { exportClicks++ },
                        )
                    }
                }
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        val menuBounds = rule.onNodeWithTag("desktop_hud_menu").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("HUD menu right ${menuBounds.right} exceeds 360dp root ${rootBounds.right}", menuBounds.right <= rootBounds.right + 1.dp)

        listOf(
            "desktop_hud_paste",
            "desktop_hud_clipboard_sync",
            "desktop_hud_exchange_send",
            "desktop_hud_exchange_export",
        ).forEach { tag ->
            val bounds = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag left ${bounds.left} must stay inside viewport", bounds.left >= rootBounds.left - 1.dp)
            assertTrue("$tag right ${bounds.right} exceeds 360dp root ${rootBounds.right}", bounds.right <= rootBounds.right + 1.dp)
            rule.onNodeWithTag(tag).performClick()
        }
        rule.waitForIdle()
        assertEquals(1, pasteClicks)
        assertEquals(1, syncClicks)
        assertEquals(1, sendClicks)
        assertEquals(1, exportClicks)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h480dp-xxhdpi")
    fun desktopFloatingControlBallLandscape800x480KeepsTransferPillsReachable() {
        var syncEnabled by mutableStateOf(false)
        var sendClicks = 0
        var exportClicks = 0

        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(800.dp, 480.dp))) {
                val density = LocalDensity.current
                val wPx = with(density) { 800.dp.toPx() }
                val hPx = with(density) { 480.dp.toPx() }
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(Modifier.fillMaxSize().testTag("landscape_viewport")) {
                        DesktopFloatingControlBall(
                            desktop = DesktopUiState(desktopConnected = true),
                            containerWidthPx = wPx,
                            containerHeightPx = hPx,
                            showImeBar = false,
                            onToggleFullscreen = {},
                            onToggleTouchpad = {},
                            onSelectPreset = {},
                            onToggleFps = {},
                            onToggleIme = {},
                            onPasteClipboard = {},
                            onToggleExternalMonitor = {},
                            onReconnect = {},
                            clipboardSyncEnabled = syncEnabled,
                            canToggleClipboardSync = true,
                            canExchangeFiles = true,
                            onToggleClipboardSync = { syncEnabled = !syncEnabled },
                            onSendExchangeFile = { sendClicks++ },
                            onExportExchangeFile = { exportClicks++ },
                        )
                    }
                }
            }
        }

        rule.onNodeWithTag("desktop_floating_ball").assertIsDisplayed().performClick()
        rule.waitForIdle()

        val rootBounds = rule.onNodeWithTag("landscape_viewport").getUnclippedBoundsInRoot()
        listOf(
            "desktop_hud_paste",
            "desktop_hud_clipboard_sync",
            "desktop_hud_exchange_send",
            "desktop_hud_exchange_export",
        ).forEach { tag ->
            val bounds = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${bounds.right} exceeds 800dp landscape viewport", bounds.right <= rootBounds.right + 1.dp)
        }

        // Clip Sync stays expanded
        rule.onNodeWithTag("desktop_hud_clipboard_sync").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(syncEnabled)
        rule.onNodeWithTag("desktop_hud_menu").assertIsDisplayed()

        // Send File collapses HUD back to floating ball
        rule.onNodeWithTag("desktop_hud_exchange_send").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, sendClicks)
        rule.onNodeWithTag("desktop_floating_ball").assertIsDisplayed()

        // Re-open and verify Export File collapses HUD
        rule.onNodeWithTag("desktop_floating_ball").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_exchange_export").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, exportClicks)
        rule.onNodeWithTag("desktop_floating_ball").assertIsDisplayed()
    }

    @Test
    fun instanceClipboardSyncRowDisplaysStateAndTogglesCleanlyAt360dp130Percent() {
        var checked by mutableStateOf(false)
        var enabled by mutableStateOf(true)

        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                    Box(Modifier.fillMaxSize().testTag("narrow_viewport")) {
                        InstanceClipboardSyncRow(
                            checked = checked,
                            enabled = enabled,
                            onCheckedChange = { checked = it },
                        )
                    }
                }
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        val rowBounds = rule.onNodeWithTag("detail_clipboard_sync_row").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Row right ${rowBounds.right} exceeds 360dp viewport", rowBounds.right <= rootBounds.right + 1.dp)

        rule.onNodeWithText("Desktop Clipboard Sync").assertIsDisplayed()
        rule.onNodeWithText("Sync plain text while desktop is focused", substring = true).assertIsDisplayed()

        rule.onNodeWithTag("detail_clipboard_sync_toggle").assertIsDisplayed().assertIsEnabled().assertIsOff().performClick()
        rule.waitForIdle()
        assertTrue(checked)
        rule.onNodeWithTag("detail_clipboard_sync_toggle").assertIsOn().performClick()
        rule.waitForIdle()
        assertFalse(checked)
        rule.onNodeWithTag("detail_clipboard_sync_toggle").assertIsOff()

        rule.runOnIdle { enabled = false }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_clipboard_sync_toggle").assertIsNotEnabled()
    }

    @Test
    fun clipDescriptionInspectorFiltersSensitiveAegisOriginAndUriListMetadata() {
        val plain = ClipData.newPlainText("plain", "hello").description
        val plainMeta = inspectClipDescription(plain)
        assertTrue(plainMeta.isText)
        assertFalse(plainMeta.isSensitive)
        assertFalse(plainMeta.isAegisOrigin)

        val sensitiveBool = ClipData.newPlainText("pw", "secret").description.apply {
            extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        }
        assertTrue(inspectClipDescription(sensitiveBool).isSensitive)

        val sensitiveInt = ClipData.newPlainText("pw", "secret").description.apply {
            extras = PersistableBundle().apply { putInt("android.content.extra.IS_SENSITIVE", 1) }
        }
        assertTrue(inspectClipDescription(sensitiveInt).isSensitive)

        val aegisOrigin = ClipData.newPlainText("linux", "echo").description.apply {
            extras = PersistableBundle().apply { putBoolean(NativeDisplayBridge.CLIPBOARD_ORIGIN_EXTRA, true) }
        }
        assertTrue(inspectClipDescription(aegisOrigin).isAegisOrigin)

        val uriList = ClipDescription("files", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN, "text/uri-list"))
        assertFalse("text/uri-list must not be treated as plain text", inspectClipDescription(uriList).isText)

        val imageOnly = ClipDescription("img", arrayOf("image/png"))
        assertFalse(inspectClipDescription(imageOnly).isText)
    }

    @Test
    fun desktopClipboardSyncEffectWritesRemoteClipWithOriginExtraAndCleansUpOnDispose() {
        val remoteEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
        val focusHistory = mutableListOf<Boolean>()
        val writtenTimestamps = mutableListOf<Long>()
        var inspectCallsAfterRemote = 0
        var writingPhaseStarted = false
        var mountEffect by mutableStateOf(true)

        rule.setContent {
            if (mountEffect) {
                DesktopClipboardSyncEffect(
                    desktopVisible = true,
                    syncEnabled = true,
                    remoteClipEvents = remoteEvents,
                    onActiveFocusChanged = { focusHistory.add(it) },
                    onAndroidClipInspect = { _, _, _, _, _ ->
                        if (writingPhaseStarted) inspectCallsAfterRemote++
                    },
                    onAndroidClipWritten = { writtenTimestamps.add(it) },
                )
            }
        }
        rule.waitForIdle()

        writingPhaseStarted = true
        assertTrue(remoteEvents.tryEmit("synced from linux"))
        rule.waitForIdle()

        val cm = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)!!
        assertEquals("synced from linux", cm.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(
            "Remote clip must carry CLIPBOARD_ORIGIN_EXTRA",
            cm.primaryClipDescription?.extras?.getBoolean(NativeDisplayBridge.CLIPBOARD_ORIGIN_EXTRA, false) == true,
        )
        assertEquals(1, writtenTimestamps.size)
        assertEquals("Re-entrant listener must be skipped during remote write", 0, inspectCallsAfterRemote)

        rule.runOnIdle { mountEffect = false }
        rule.waitForIdle()
        assertFalse("Leaving composition must report active focus false", focusHistory.last())
    }

    @Test
    fun desktopClipboardSyncEffectSkipsBufferedRemoteClipWhenActiveSyncIsFalse() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)!!
        cm.setPrimaryClip(ClipData.newPlainText("seed", "android-keep"))

        val remoteEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
        val writtenTimestamps = mutableListOf<Long>()
        var desktopVisible by mutableStateOf(true)
        var syncEnabled by mutableStateOf(true)

        rule.setContent {
            DesktopClipboardSyncEffect(
                desktopVisible = desktopVisible,
                syncEnabled = syncEnabled,
                remoteClipEvents = remoteEvents,
                onActiveFocusChanged = {},
                onAndroidClipInspect = { _, _, _, _, _ -> },
                onAndroidClipWritten = { writtenTimestamps.add(it) },
            )
        }
        rule.waitForIdle()

        // Active sync writes through initially (proves window is focused in test harness)
        assertTrue(remoteEvents.tryEmit("active-sync-clip"))
        rule.waitForIdle()
        assertEquals("active-sync-clip", cm.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(1, writtenTimestamps.size)

        // Toggle off: buffered remote emission MUST NOT overwrite Android clipboard
        rule.runOnIdle { syncEnabled = false }
        rule.waitForIdle()
        assertTrue(remoteEvents.tryEmit("stale-while-disabled"))
        rule.waitForIdle()
        assertEquals("active-sync-clip", cm.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(1, writtenTimestamps.size)

        // Desktop hidden while syncEnabled=true: remote emission MUST NOT overwrite Android clipboard
        rule.runOnIdle {
            desktopVisible = false
            syncEnabled = true
        }
        rule.waitForIdle()
        assertTrue(remoteEvents.tryEmit("stale-while-hidden"))
        rule.waitForIdle()
        assertEquals("active-sync-clip", cm.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(1, writtenTimestamps.size)
    }

    @Test
    fun desktopExchangeBridgeHostOpensSharedExportPickerAndRefreshesTargetInstance() {
        val listedIds = mutableListOf<Int>()
        var actionsRef: DesktopExchangeActions? = null

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                DesktopExchangeBridgeHost(
                    exchangeFilesByInstance = mapOf(7 to listOf(ExchangeFileEntry("report.txt", 1024L))),
                    exchangeFilesLoadingInstanceId = null,
                    exchangeFilesErrorByInstance = emptyMap(),
                    onListExchangeFiles = { listedIds.add(it) },
                    onSendFile = { _, _ -> },
                    onExportFile = { _, _, _ -> },
                ) { actions ->
                    actionsRef = actions
                }
            }
        }
        rule.waitForIdle()

        rule.runOnIdle { actionsRef!!.onExportFile(7) }
        rule.waitForIdle()
        assertEquals(listOf(7), listedIds)
        rule.onNodeWithTag("exchange_export_picker_dialog").assertIsDisplayed()
        rule.onNodeWithTag("exchange_export_item_report.txt").assertIsDisplayed()

        rule.onNodeWithText("Refresh").performClick()
        rule.waitForIdle()
        assertEquals(listOf(7, 7), listedIds)

        rule.onNodeWithText("Close").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exchange_export_picker_dialog").assertDoesNotExist()
    }
}
