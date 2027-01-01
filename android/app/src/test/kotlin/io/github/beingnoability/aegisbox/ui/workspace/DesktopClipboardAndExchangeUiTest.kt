package io.github.beingnoability.aegisbox.ui.workspace

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.view.MotionEvent
import android.view.Surface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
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
        rule.onNodeWithText("Syncs plain text while the desktop is focused", substring = true).assertIsDisplayed()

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

    @Test
    fun desktopFloatingControlsSupportsEdgePillBallAndHiddenStylesWithAnchorSide() {
        var hudStyle by mutableStateOf(DesktopHudStyle.EDGE_TAB)
        var anchorEdge by mutableStateOf("right")
        var anchorY by mutableStateOf(DesktopHudPolicy.DEFAULT_ANCHOR_Y_FRACTION)
        var controlledExpanded by mutableStateOf(false)
        val anchorUpdates = mutableListOf<Pair<String, Float>>()

        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                val density = LocalDensity.current
                val wPx = with(density) { 360.dp.toPx() }
                val hPx = with(density) { 640.dp.toPx() }
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(Modifier.fillMaxSize().testTag("hud_styles_root")) {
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
                            hudStyle = hudStyle,
                            anchorEdge = anchorEdge,
                            anchorYFraction = anchorY,
                            menuExpanded = controlledExpanded,
                            onMenuExpandedChange = { controlledExpanded = it },
                            onAnchorChanged = { edge, y ->
                                anchorUpdates.add(edge to y)
                                anchorEdge = edge
                                anchorY = y
                            },
                        )
                    }
                }
            }
        }

        val rootBounds = rule.onNodeWithTag("hud_styles_root").getUnclippedBoundsInRoot()

        // 1. EDGE_TAB on right edge: flush right, opens on inward drag & click, panel anchored to right side
        val edgeBoundsRight = rule.onNodeWithTag("desktop_floating_ball").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Right edge pill should hug right bezel", edgeBoundsRight.right >= rootBounds.right - 2.dp)
        rule.onNodeWithTag("desktop_floating_ball").performTouchInput {
            down(center)
            moveBy(Offset(-120f, 0f))
            up()
        }
        rule.waitForIdle()
        assertTrue("Inward horizontal drag on edge pill should open panel", controlledExpanded)
        val rightMenuBounds = rule.onNodeWithTag("desktop_hud_menu").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Right-anchored panel should stay on right half", rightMenuBounds.right >= rootBounds.right - 24.dp)

        // 2. Left anchor: panel shifts to left side
        rule.runOnIdle { anchorEdge = "left" }
        rule.waitForIdle()
        val leftMenuBounds = rule.onNodeWithTag("desktop_hud_menu").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Left-anchored panel should align near left edge", leftMenuBounds.left <= rootBounds.left + 24.dp)

        // 3. BALL style when collapsed shows 40dp circle & persists anchor on drag
        rule.runOnIdle {
            controlledExpanded = false
            hudStyle = DesktopHudStyle.BALL
            anchorEdge = "right"
        }
        rule.waitForIdle()
        val ballBounds = rule.onNodeWithTag("desktop_floating_ball").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(40f, (ballBounds.right - ballBounds.left).value, 1.5f)
        rule.onNodeWithTag("desktop_floating_ball").performTouchInput {
            down(center)
            moveBy(Offset(-600f, 80f))
            up()
        }
        rule.waitForIdle()
        assertTrue("Dragging ball across center must persist left anchor", anchorUpdates.isNotEmpty())
        assertEquals("left", anchorUpdates.last().first)
        assertTrue(anchorUpdates.last().second in DesktopHudPolicy.MIN_ANCHOR_Y_FRACTION..DesktopHudPolicy.MAX_ANCHOR_Y_FRACTION)

        // 4. HIDDEN style renders 0 pixels when collapsed, but opens cleanly when summoned via hoisted state
        rule.runOnIdle { hudStyle = DesktopHudStyle.HIDDEN }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_floating_ball").assertDoesNotExist()
        rule.onNodeWithTag("desktop_hud_menu").assertDoesNotExist()
        rule.runOnIdle { controlledExpanded = true }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_menu").assertIsDisplayed()
        rule.onNodeWithTag("desktop_floating_ball").assertDoesNotExist()
    }

    @Test
    fun desktopControlPanelPortraitAccordionDeduplicationAndOverflowMenuWorkCleanly() {
        var fpsClicks = 0
        var reconnectClicks = 0
        var guideClicks = 0
        var settingsClicks = 0
        var collapseClicks = 0
        var selectedAspect by mutableStateOf(DesktopAspectMode.AUTO_FIT.id)
        var selectedScale by mutableStateOf(DesktopDisplayScale.COMFORT_125.id)
        var quickActions by mutableStateOf(DesktopHudPolicy.DEFAULT_QUICK_ACTIONS)

        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                val density = LocalDensity.current
                val wPx = with(density) { 360.dp.toPx() }
                val hPx = with(density) { 640.dp.toPx() }
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    DesktopControlPanel(
                        desktop = DesktopUiState(
                            desktopConnected = true,
                            surfaceViewWidth = 2480,
                            surfaceViewHeight = 1116,
                            refDisplayLongPx = 2480,
                            refDisplayShortPx = 1116,
                            aspectMode = selectedAspect,
                            displayScale = selectedScale,
                        ),
                        showImeBar = false,
                        onToggleFullscreen = {},
                        onToggleTouchpad = {},
                        onSelectPreset = { selectedAspect = it },
                        onSelectAspectMode = { selectedAspect = it },
                        onSelectDisplayScale = { selectedScale = it },
                        onToggleFps = { fpsClicks++ },
                        onToggleIme = {},
                        onPasteClipboard = {},
                        onToggleExternalMonitor = {},
                        onReconnect = { reconnectClicks++ },
                        onOpenGestureGuide = { guideClicks++ },
                        onOpenDisplaySettings = { settingsClicks++ },
                        onCollapse = { collapseClicks++ },
                        containerWidthPx = wPx,
                        containerHeightPx = hPx,
                        canToggleClipboardSync = true,
                        canExchangeFiles = true,
                        quickActions = quickActions,
                    )
                }
            }
        }

        // Removed duplicate pills must NOT exist
        rule.onNodeWithTag("desktop_cutout_toggle").assertDoesNotExist()
        rule.onNodeWithTag("desktop_customize_keys_btn").assertDoesNotExist()

        // Default quick actions pin PASTE once (not duplicated in Transfer section)
        rule.onAllNodesWithTag("desktop_hud_paste").assertCountEquals(1)
        rule.onNodeWithTag("desktop_hud_section_transfer").assertIsDisplayed()

        // Portrait Display accordion starts collapsed while still showing live computed resolution
        rule.onNodeWithTag("desktop_hud_display_accordion").assertIsDisplayed()
        rule.onNodeWithTag("desktop_hud_computed_res").assertTextContains("1984×892", substring = true)
        rule.onNodeWithTag("desktop_aspect_1080p").assertDoesNotExist()

        // Expanding Display accordion reveals Aspect & Scale chips
        rule.onNodeWithTag("desktop_hud_display_accordion").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_scale_100").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("desktop_aspect_1080p").performScrollTo().assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals("100", selectedScale)
        assertEquals("1080p", selectedAspect)

        // Pinning all 4 transfer actions deduplicates & hides Transfer section header completely
        rule.runOnIdle {
            quickActions = listOf(
                DesktopHudActionId.FULLSCREEN,
                DesktopHudActionId.PASTE,
                DesktopHudActionId.CLIPBOARD_SYNC,
                DesktopHudActionId.SEND_FILE,
                DesktopHudActionId.EXPORT_FILE,
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_section_transfer").assertDoesNotExist()
        rule.onAllNodesWithTag("desktop_hud_paste").assertCountEquals(1)
        rule.onAllNodesWithTag("desktop_hud_clipboard_sync").assertCountEquals(1)
        rule.onAllNodesWithTag("desktop_hud_exchange_send").assertCountEquals(1)
        rule.onAllNodesWithTag("desktop_hud_exchange_export").assertCountEquals(1)

        // Direct Settings icon invokes onOpenDisplaySettings & collapses
        rule.onNodeWithTag("desktop_hud_settings_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, settingsClicks)
        assertEquals(1, collapseClicks)

        // Overflow menu (...) exposes FPS, Reconnect, Gesture Guide, and Display Settings
        rule.onNodeWithTag("desktop_hud_more_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_fps").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, fpsClicks)

        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_reconnect").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, reconnectClicks)

        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_gesture_guide_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, guideClicks)

        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_display_settings").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(2, settingsClicks)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h405dp-xxhdpi")
    fun landscapeTwoColumnHudFits405dpHeightWithoutClippingOrScrolling() {
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(800.dp, 405.dp))) {
                val density = LocalDensity.current
                val wPx = with(density) { 800.dp.toPx() }
                val hPx = with(density) { 405.dp.toPx() }
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(Modifier.fillMaxSize().testTag("land_405_root")) {
                        DesktopControlPanel(
                            desktop = DesktopUiState(
                                desktopConnected = true,
                                desktopFullscreen = true,
                                surfaceViewWidth = 2480,
                                surfaceViewHeight = 1116,
                                refDisplayLongPx = 2480,
                                refDisplayShortPx = 1116,
                                aspectMode = DesktopAspectMode.AUTO_FIT.id,
                                displayScale = DesktopDisplayScale.COMFORT_125.id,
                            ),
                            showImeBar = false,
                            onToggleFullscreen = {},
                            onToggleTouchpad = {},
                            onSelectPreset = {},
                            onToggleFps = {},
                            onToggleIme = {},
                            onPasteClipboard = {},
                            onToggleExternalMonitor = {},
                            onReconnect = {},
                            onCollapse = {},
                            containerWidthPx = wPx,
                            containerHeightPx = hPx,
                            canToggleClipboardSync = true,
                            canExchangeFiles = true,
                        )
                    }
                }
            }
        }

        val rootBounds = rule.onNodeWithTag("land_405_root").getUnclippedBoundsInRoot()
        val menuBounds = rule.onNodeWithTag("desktop_hud_menu").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Landscape popover bottom ${menuBounds.bottom} must fit inside 405dp", menuBounds.bottom <= rootBounds.bottom + 1.dp)
        assertTrue("Landscape popover width should use 2-column width (>=440dp)", (menuBounds.right - menuBounds.left) >= 438.dp)

        // All Tier 1 + Tier 2 + Display controls must be immediately visible with ZERO scrolling!
        listOf(
            "desktop_hud_fullscreen",
            "desktop_hud_rotate",
            "desktop_hud_input_mode",
            "desktop_hud_keyboard",
            "desktop_hud_extra_keys",
            "desktop_hud_paste",
            "desktop_hud_clipboard_sync",
            "desktop_hud_exchange_send",
            "desktop_hud_exchange_export",
            "desktop_hud_computed_res",
            "desktop_aspect_auto",
            "desktop_aspect_1080p",
            "desktop_scale_100",
            "desktop_scale_200",
        ).forEach { tag ->
            val b = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag bottom ${b.bottom} clipped past ${rootBounds.bottom}", b.bottom <= rootBounds.bottom + 1.dp)
            assertTrue("$tag right ${b.right} clipped past ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }
    }
}
