package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.UsbActiveHolderUiInfo
import io.github.beingnoability.aegisbox.ui.UsbDeviceUiInfo
import io.github.beingnoability.aegisbox.ui.UsbForceDetachPrompt
import io.github.beingnoability.aegisbox.ui.UsbPassthroughUiState
import io.github.beingnoability.aegisbox.ui.components.UsbDevicesSheet
import io.github.beingnoability.aegisbox.ui.components.UsbForceDetachDialog
import io.github.beingnoability.aegisbox.ui.linux.InstanceDetailScreen
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
class UsbPassthroughUiTest {

    @get:Rule
    val rule = createComposeRule()

    private val forbiddenJargon = listOf(
        "libusb", "usbfs", "cdc_acm", "mknodat", "tiocvhangup",
        "ioctl", "sysfs", "rdev", "cgroup", "dummy_udc", "netlink",
    )

    private val ubuntuCfg = InstanceConfig(id = 1, name = "Ubuntu", distro = "Ubuntu 24.04", sizeGb = 16)
    private val runningUbuntu = LiveInstanceStatus(
        id = 1, name = "Ubuntu", state = "Running", laneAUid = 8001, securityTier = "L2",
        leaderPid = 1001, taskCount = 4, memoryBytes = 128L * 1024 * 1024, gpuModeActive = "track2_virgl_venus",
    )
    private val frozenUbuntu = runningUbuntu.copy(state = "frozen")

    private val devAvailable = UsbDeviceUiInfo(
        sysfsId = "1-1", bus = 1, devnum = 2, vendorId = 0x303A, productId = 0x1001,
        productName = "", manufacturer = "Espressif", kind = "serial",
        devNode = "/dev/bus/usb/001/002", ttyNodes = listOf("/dev/ttyACM0"),
    )
    private val devAttached = UsbDeviceUiInfo(
        sysfsId = "3-2", bus = 3, devnum = 2, vendorId = 0x0483, productId = 0x374B,
        productName = "ST-LINK/V2-1 Debugger", manufacturer = "STMicroelectronics", kind = "composite",
        devNode = "/dev/bus/usb/003/002", ttyNodes = listOf("/dev/ttyACM0"),
        attachedInstanceId = 1, attachedPaths = listOf("/dev/ttyACM0", "/dev/bus/usb/003/002"),
    )
    private val devOther = UsbDeviceUiInfo(
        sysfsId = "3-4", bus = 3, devnum = 4, vendorId = 0x1050, productId = 0x0407,
        productName = "YubiKey 5C NFC", manufacturer = "Yubico", kind = "security",
        devNode = "/dev/bus/usb/003/004", attachedInstanceId = 2, attachedPaths = listOf("/dev/bus/usb/003/004"),
    )

    private fun setNarrowContent(themeMode: AegisThemeMode = AegisThemeMode.DARK, content: @Composable () -> Unit) {
        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = themeMode) {
                    Box(modifier = Modifier.fillMaxSize().testTag("narrow_viewport")) { content() }
                }
            }
        }
    }

    private fun assertWithinViewportWidth(tag: String, rootBounds: DpRect, scroll: Boolean = false) {
        val finder = if (scroll) rule.onNodeWithTag(tag).performScrollTo() else rule.onNodeWithTag(tag)
        val bounds = finder.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("$tag left ${bounds.left} clipped past ${rootBounds.left}", bounds.left >= rootBounds.left - 1.dp)
        assertTrue("$tag right ${bounds.right} clipped past ${rootBounds.right}", bounds.right <= rootBounds.right + 1.dp)
    }

    private fun assertNoTechnicalJargon() {
        val roots = rule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("Expected at least one semantics root", roots.isNotEmpty())
        fun walk(node: SemanticsNode) {
            val texts = buildList {
                node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { add(it) }
            }
            for (raw in texts) {
                val lower = raw.lowercase(Locale.ROOT)
                for (term in forbiddenJargon) {
                    assertFalse("UI must not expose technical jargon '$term' in \"$raw\"", lower.contains(term))
                }
            }
            node.children.forEach(::walk)
        }
        roots.forEach(::walk)
    }

    @Composable
    private fun RenderDetail(live: LiveInstanceStatus?, usbDevices: List<UsbDeviceUiInfo>, onOpenUsb: () -> Unit = {}) {
        InstanceDetailScreen(
            cfg = ubuntuCfg, live = live, driverProfiles = emptyList(), daemonConnected = true, busy = false,
            onBack = {}, onSetGpuMode = {}, onSetDriverProfile = {}, onSetSudoPolicy = {}, onCopySudoToken = {},
            onSetPowerProfile = {}, onToggleAutoStart = {}, onToggleOciCtl = {},
            onCreateCheckpoint = {}, onRollbackCheckpoint = {}, onCommitCheckpoint = {},
            onSendSafFile = {}, onTrim = {}, onExportBackup = {}, onDelete = {},
            usbDevices = usbDevices, onOpenUsbDevices = onOpenUsb,
        )
    }

    @Test
    fun zeroUnpluggedLeakageHidesAllThreeEntryPointsAndStoppedOrFrozenGuardHidesDetailRow() {
        val mode = mutableStateOf(0)
        setNarrowContent {
            when (mode.value) {
                0 -> TerminalToolbar(
                    sessionTargets = listOf(1 to "Ubuntu"), activeId = 1, fontSizeSp = 13,
                    imeVisible = false, selectionActive = false,
                    onSelectSession = {}, onDecreaseFont = {}, onIncreaseFont = {}, onPaste = {},
                    onToggleKeyboard = {}, onResetTty = {}, onReconnect = {}, onCloseSession = {},
                    onSelectionPaste = {}, onSelectionClear = {},
                    showUsbAction = false, usbAttachedCount = 0, usbEligibleCount = 0,
                )
                1 -> CompositionLocalProvider(LocalUsbHudBridge provides UsbHudBridge(eligibleCount = 0)) {
                    DesktopControlPanel(
                        desktop = DesktopUiState(desktopConnected = true), showImeBar = false,
                        onToggleFullscreen = {}, onToggleTouchpad = {}, onSelectPreset = {}, onToggleFps = {},
                        onToggleIme = {}, onPasteClipboard = {}, onToggleExternalMonitor = {}, onReconnect = {}, onCollapse = {},
                    )
                }
                2 -> RenderDetail(live = runningUbuntu, usbDevices = emptyList())
                3 -> RenderDetail(live = null, usbDevices = listOf(devAvailable))
                else -> RenderDetail(live = frozenUbuntu, usbDevices = listOf(devAvailable))
            }
        }

        // Terminal toolbar & overflow omit USB completely
        rule.onNodeWithTag("terminal_usb_btn").assertDoesNotExist()
        rule.onNodeWithTag("terminal_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_menu_usb_devices").assertDoesNotExist()

        // Desktop HUD overflow omits USB completely
        rule.runOnIdle { mode.value = 1 }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_usb").assertDoesNotExist()

        // Detail screen hides row when no devices are plugged in
        rule.runOnIdle { mode.value = 2 }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_usb_devices_row").assertDoesNotExist()

        // Detail screen hides row when instance is stopped even with devices plugged in
        rule.runOnIdle { mode.value = 3 }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_usb_devices_row").assertDoesNotExist()

        // Detail screen hides row when instance is frozen
        rule.runOnIdle { mode.value = 4 }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_usb_devices_row").assertDoesNotExist()
    }

    @Test
    fun allThreeConditionalEntryPointsRenderCleanlyAt360dp130PercentAndKeep48dpToolbarHeight() {
        val mode = mutableStateOf(0)
        var terminalOpens = 0
        var hudOpens = 0
        var hudCollapses = 0
        var detailOpens = 0

        setNarrowContent {
            when (mode.value) {
                0 -> TerminalToolbar(
                    sessionTargets = listOf(1 to "ubuntu-workstation"), activeId = 1, fontSizeSp = 13,
                    imeVisible = false, selectionActive = false,
                    onSelectSession = {}, onDecreaseFont = {}, onIncreaseFont = {}, onPaste = {},
                    onToggleKeyboard = {}, onResetTty = {}, onReconnect = {}, onCloseSession = {},
                    onSelectionPaste = {}, onSelectionClear = {},
                    showUsbAction = true, usbAttachedCount = 1, usbEligibleCount = 2,
                    onOpenUsbDevices = { terminalOpens++ },
                )
                1 -> CompositionLocalProvider(
                    LocalUsbHudBridge provides UsbHudBridge(eligibleCount = 2, attachedCount = 1, onOpenUsbDevices = { hudOpens++ }),
                ) {
                    DesktopControlPanel(
                        desktop = DesktopUiState(desktopConnected = true), showImeBar = false,
                        onToggleFullscreen = {}, onToggleTouchpad = {}, onSelectPreset = {}, onToggleFps = {},
                        onToggleIme = {}, onPasteClipboard = {}, onToggleExternalMonitor = {}, onReconnect = {},
                        onCollapse = { hudCollapses++ },
                    )
                }
                else -> RenderDetail(live = runningUbuntu, usbDevices = listOf(devAttached, devAvailable), onOpenUsb = { detailOpens++ })
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        // Entry point 1: Terminal toolbar (48dp fixed height + inline icon + overflow menu)
        val toolbarBounds = rule.onNodeWithTag("terminal_toolbar_host").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Toolbar must stay 48dp tall (was ${toolbarBounds.bottom - toolbarBounds.top})", abs((toolbarBounds.bottom - toolbarBounds.top).value - 48f) <= 1f)
        assertWithinViewportWidth("terminal_usb_btn", rootBounds)
        rule.onNodeWithTag("terminal_usb_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, terminalOpens)
        rule.onNodeWithTag("terminal_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_menu_usb_devices").assertIsDisplayed().assertTextContains("USB Devices (2)").performClick()
        rule.waitForIdle()
        assertEquals(2, terminalOpens)
        assertNoTechnicalJargon()

        // Entry point 2: Desktop HUD overflow menu (zero 3rd floating badge)
        rule.runOnIdle { mode.value = 1 }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_usb").assertIsDisplayed().assertTextContains("USB Devices (2)").performClick()
        rule.waitForIdle()
        assertEquals(1, hudOpens)
        assertEquals(1, hudCollapses)
        assertNoTechnicalJargon()

        // Entry point 3: Instance detail summary row
        rule.runOnIdle { mode.value = 2 }
        rule.waitForIdle()
        assertWithinViewportWidth("detail_usb_devices_row", rootBounds, scroll = true)
        rule.onNodeWithText("1 attached · /dev/ttyACM0").assertIsDisplayed()
        assertNoTechnicalJargon()
        rule.onNodeWithTag("detail_usb_devices_row").performClick()
        rule.waitForIdle()
        assertEquals(1, detailOpens)
    }

    @Test
    fun usbDevicesSheetRendersAllStatesCopyChipsAndActionsInDarkAndLightAt360dp130Percent() {
        verifySheetFlow(AegisThemeMode.DARK)
    }

    @Test
    fun usbDevicesSheetRendersCleanlyInLightModeAt360dp130Percent() {
        verifySheetFlow(AegisThemeMode.LIGHT)
    }

    private fun verifySheetFlow(themeMode: AegisThemeMode) {
        val usbState = mutableStateOf(UsbPassthroughUiState(devices = emptyList()))
        val attachedCalls = mutableListOf<String>()
        val detachedCalls = mutableListOf<Pair<Int, String>>()
        val copiedPaths = mutableListOf<String>()

        setNarrowContent(themeMode = themeMode) {
            UsbDevicesSheet(
                targetInstanceId = 1,
                usb = usbState.value,
                instanceNames = mapOf(1 to "Ubuntu", 2 to "Debian"),
                onAttach = { attachedCalls.add(it) },
                onDetach = { instId, sysfsId -> detachedCalls.add(instId to sysfsId) },
                onCopyPath = { copiedPaths.add(it) },
                onDismiss = {},
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        // Empty state
        assertWithinViewportWidth("usb_devices_empty", rootBounds)
        assertNoTechnicalJargon()

        // Populate Available + Attached + In-Use-By-Other
        rule.runOnIdle { usbState.value = UsbPassthroughUiState(devices = listOf(devAvailable, devAttached, devOther)) }
        rule.waitForIdle()

        // Available device (uses VID:PID fallback name) -> Attach click
        assertWithinViewportWidth("usb_device_card_1-1", rootBounds, scroll = true)
        rule.onNodeWithText("USB Device (303a:1001)").assertIsDisplayed()
        assertWithinViewportWidth("usb_attach_btn_1-1", rootBounds, scroll = true)
        rule.onNodeWithTag("usb_attach_btn_1-1").performClick()
        rule.waitForIdle()
        assertEquals(listOf("1-1"), attachedCalls)

        // Attached device -> copyable FlowRow chips fit within 360dp + click copies exact path + Detach click
        assertWithinViewportWidth("usb_device_card_3-2", rootBounds, scroll = true)
        assertWithinViewportWidth("usb_copy_path_3-2_0", rootBounds, scroll = true)
        assertWithinViewportWidth("usb_copy_path_3-2_1", rootBounds, scroll = true)
        rule.onNodeWithTag("usb_copy_path_3-2_0").performClick()
        rule.onNodeWithTag("usb_copy_path_3-2_1").performClick()
        rule.waitForIdle()
        assertEquals(listOf("/dev/ttyACM0", "/dev/bus/usb/003/002"), copiedPaths)
        rule.onNodeWithTag("usb_detach_btn_3-2").performScrollTo().performClick()
        rule.waitForIdle()

        // In-use-by-other ("In use by Debian") -> opens cross-host confirmation dialog instead of detaching silently
        assertWithinViewportWidth("usb_device_card_3-4", rootBounds, scroll = true)
        rule.onNodeWithText("In use by Debian").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("usb_detach_btn_3-4").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("Cross-host detach must NOT disconnect before confirmation", listOf(1 to "3-2"), detachedCalls)
        rule.onNodeWithTag("usb_cross_host_detach_dialog").assertIsDisplayed()
        rule.onNodeWithText("Disconnect from Debian?").assertIsDisplayed()
        rule.onNodeWithText("YubiKey 5C NFC is currently attached to Debian. Disconnect it from Debian now?").assertIsDisplayed()
        assertNoTechnicalJargon()

        // Cancel preserves Host 2 attachment
        rule.onNodeWithTag("usb_cross_host_detach_cancel_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("usb_cross_host_detach_dialog").assertDoesNotExist()
        assertEquals(listOf(1 to "3-2"), detachedCalls)

        // Confirm detaches from Host 2
        rule.onNodeWithTag("usb_detach_btn_3-4").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("usb_cross_host_detach_confirm_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("usb_cross_host_detach_dialog").assertDoesNotExist()
        assertEquals(listOf(1 to "3-2", 2 to "3-4"), detachedCalls)
        assertNoTechnicalJargon()

        // Busy state disables target device button
        rule.runOnIdle { usbState.value = usbState.value.copy(busySysfsId = "1-1") }
        rule.waitForIdle()
        rule.onNodeWithTag("usb_attach_btn_1-1").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun forceDetachDialogDisplaysHostNameAndHolderPidsAndHandlesConfirmCancelWithZeroJargon() {
        var dismissed = 0
        var confirmed = 0
        val prompt = UsbForceDetachPrompt(
            instanceId = 1,
            device = devAttached,
            holders = listOf(
                UsbActiveHolderUiInfo(pid = 12823, comm = "python3"),
                UsbActiveHolderUiInfo(pid = 4242, comm = "openocd"),
                UsbActiveHolderUiInfo(pid = 9001, comm = ""),
                UsbActiveHolderUiInfo(pid = 9999, comm = "extra_fourth"),
            ),
        )

        setNarrowContent(themeMode = AegisThemeMode.DARK) {
            UsbForceDetachDialog(
                prompt = prompt,
                ownerHostName = "Ubuntu",
                onDismiss = { dismissed++ },
                onConfirm = { confirmed++ },
            )
        }

        rule.onNodeWithTag("usb_force_detach_dialog").assertIsDisplayed()
        rule.onNodeWithText(
            "On Ubuntu, python3 (PID 12823), openocd (PID 4242), Linux (PID 9001) is still using this USB device. Force disconnect will stop it.",
        ).assertIsDisplayed()
        rule.onNodeWithText("extra_fourth", substring = true).assertDoesNotExist()
        assertNoTechnicalJargon()

        rule.onNodeWithTag("usb_force_detach_cancel_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, dismissed)

        rule.onNodeWithTag("usb_force_detach_confirm_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, confirmed)
    }
}
