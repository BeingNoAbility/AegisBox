package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.core.VaultSettings
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.ui.workspace.DesktopAspectMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudStyle
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopTouchPinchMode
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyLayoutConfig
import io.github.beingnoability.aegisbox.ui.workspace.MAX_TERM_FONT_SP
import io.github.beingnoability.aegisbox.ui.workspace.MIN_TERM_FONT_SP
import io.github.beingnoability.aegisbox.ui.workspace.ThreeFingerTapAction
import io.github.beingnoability.aegisbox.ui.workspace.exportExtraKeyLayoutJson
import io.github.beingnoability.aegisbox.ui.workspace.parseExtraKeyLayoutJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Owns persistence and live synchronization of workstation display, touch-gesture, and
 * customizable extra-keys preferences in `vault/settings.json` for [AegisViewModel].
 */
internal class WorkstationPrefsController(
    private val vault: VaultStore,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val desktopController: DesktopSessionController,
) {
    fun syncFromVault() {
        applyToState(vault.getVaultSettings(), triggerReconfigure = false)
    }

    fun setDesktopAspectMode(modeId: String) {
        val safe = DesktopAspectMode.fromId(modeId).id
        val saved = vault.updateVaultSettings { it.copy(desktopAspectMode = safe) }
        applyToState(saved, triggerReconfigure = true)
    }

    fun setDesktopDisplayScale(scaleId: String) {
        val safe = DesktopDisplayScale.fromId(scaleId).id
        val saved = vault.updateVaultSettings { it.copy(desktopDisplayScale = safe) }
        applyToState(saved, triggerReconfigure = true)
    }

    fun setDesktopInputMode(modeId: String) {
        val safe = DesktopInputMode.fromId(modeId).id
        val saved = vault.updateVaultSettings { it.copy(desktopInputMode = safe) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun toggleDesktopInputMode(): DesktopInputMode {
        val cur = DesktopInputMode.fromId(stateFlow.value.desktopInputMode)
        val next = if (cur == DesktopInputMode.TRACKPAD) DesktopInputMode.DIRECT_TOUCH else DesktopInputMode.TRACKPAD
        setDesktopInputMode(next.id)
        return next
    }

    fun setDesktopTouchSensitivity(sensitivity: Float) {
        val safe = if (sensitivity.isFinite()) sensitivity.coerceIn(0.4f, 2.5f) else 1.0f
        val saved = vault.updateVaultSettings { it.copy(desktopTouchSensitivity = safe) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopNaturalScroll(enabled: Boolean) {
        val saved = vault.updateVaultSettings { it.copy(desktopNaturalScroll = enabled) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopZeroLatencyTap(enabled: Boolean) {
        val saved = vault.updateVaultSettings { it.copy(desktopZeroLatencyTap = enabled) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopThreeFingerTap(actionId: String) {
        val safe = ThreeFingerTapAction.fromId(actionId).id
        val saved = vault.updateVaultSettings { it.copy(desktopThreeFingerTap = safe) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopTouchPinchMode(modeId: String) {
        val safe = DesktopTouchPinchMode.fromId(modeId).id
        val saved = vault.updateVaultSettings { it.copy(desktopTouchPinchMode = safe) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopAutoCaptureExternalInput(enabled: Boolean) {
        val saved = vault.updateVaultSettings { it.copy(desktopAutoCaptureExternalInput = enabled) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopCutoutSafeArea(enabled: Boolean) {
        val saved = vault.updateVaultSettings { it.copy(desktopCutoutSafeArea = enabled) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopAutoFullscreen(enabled: Boolean) {
        val saved = vault.updateVaultSettings { it.copy(desktopAutoFullscreen = enabled) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopCanvasOrientation(orientationId: String) {
        val safe = DesktopCanvasOrientation.fromId(orientationId).id
        val saved = vault.updateVaultSettings { it.copy(desktopCanvasOrientation = safe) }
        applyToState(saved, triggerReconfigure = true)
    }

    fun toggleDesktopCanvasOrientation(currentlyPortrait: Boolean = false): DesktopCanvasOrientation {
        val cur = DesktopCanvasOrientation.fromId(stateFlow.value.desktopCanvasOrientation)
        val next = when (cur) {
            DesktopCanvasOrientation.PORTRAIT -> DesktopCanvasOrientation.LANDSCAPE
            DesktopCanvasOrientation.LANDSCAPE -> DesktopCanvasOrientation.PORTRAIT
            DesktopCanvasOrientation.MATCH_WINDOW -> if (currentlyPortrait) {
                DesktopCanvasOrientation.LANDSCAPE
            } else {
                DesktopCanvasOrientation.PORTRAIT
            }
        }
        setDesktopCanvasOrientation(next.id)
        return next
    }

    fun setDesktopFullscreenOrientation(modeId: String) {
        val safe = DesktopOrientationMode.fromId(modeId, DesktopOrientationMode.LANDSCAPE).id
        val saved = vault.updateVaultSettings { it.copy(desktopFullscreenOrientation = safe) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopKeepScreenOn(enabled: Boolean) {
        val saved = vault.updateVaultSettings { it.copy(desktopKeepScreenOn = enabled) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopHudStyle(styleId: String) {
        val safe = DesktopHudStyle.fromId(styleId).id
        val saved = vault.updateVaultSettings { it.copy(desktopHudStyle = safe) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setDesktopHudAnchor(edge: String, yFraction: Float) {
        val safeEdge = DesktopHudPolicy.normalizeAnchorEdge(edge)
        val safeY = DesktopHudPolicy.normalizeAnchorY(yFraction)
        val saved = vault.updateVaultSettings {
            it.copy(desktopHudAnchorEdge = safeEdge, desktopHudAnchorYFraction = safeY)
        }
        applyToState(saved, triggerReconfigure = false)
    }

    fun resetDesktopHudAnchor() {
        setDesktopHudAnchor(DesktopHudPolicy.DEFAULT_ANCHOR_EDGE, DesktopHudPolicy.DEFAULT_ANCHOR_Y_FRACTION)
    }

    fun toggleDesktopHudQuickAction(actionId: String): Boolean {
        val next = DesktopHudPolicy.toggleQuickAction(stateFlow.value.desktopHudQuickActions, actionId)
            ?: return false
        val saved = vault.updateVaultSettings { it.copy(desktopHudQuickActions = next) }
        applyToState(saved, triggerReconfigure = false)
        return true
    }

    fun resetDesktopHudQuickActions() {
        val saved = vault.updateVaultSettings { it.copy(desktopHudQuickActions = emptyList()) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun setTerminalFontSizeSp(sizeSp: Int) {
        val safe = sizeSp.coerceIn(MIN_TERM_FONT_SP, MAX_TERM_FONT_SP)
        val saved = vault.updateVaultSettings { it.copy(terminalFontSizeSp = safe) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun saveExtraKeysLayout(target: String, layout: ExtraKeyLayoutConfig) {
        val raw = exportExtraKeyLayoutJson(layout)
        val saved = vault.updateVaultSettings { cur ->
            if (cur.shareExtraKeysLayout || target != "desktop") {
                cur.copy(terminalExtraKeysJson = raw)
            } else {
                cur.copy(desktopExtraKeysJson = raw)
            }
        }
        applyToState(saved, triggerReconfigure = false)
    }

    fun saveExtraKeysRawJson(target: String, rawJson: String): Result<ExtraKeyLayoutConfig> {
        val trimmed = rawJson.trim()
        val parsed = parseExtraKeyLayoutJson(trimmed)
        parsed.onSuccess { cfg -> saveExtraKeysLayout(target, cfg) }
        return parsed
    }

    fun setShareExtraKeysLayout(shared: Boolean) {
        val saved = vault.updateVaultSettings { it.copy(shareExtraKeysLayout = shared) }
        applyToState(saved, triggerReconfigure = false)
    }

    fun resetExtraKeysLayout(target: String) {
        val saved = vault.updateVaultSettings { cur ->
            if (cur.shareExtraKeysLayout || target != "desktop") {
                cur.copy(terminalExtraKeysJson = "")
            } else {
                cur.copy(desktopExtraKeysJson = "")
            }
        }
        applyToState(saved, triggerReconfigure = false)
    }

    private fun applyToState(s: VaultSettings, triggerReconfigure: Boolean) {
        val aspect = DesktopAspectMode.fromId(s.desktopAspectMode).id
        val scale = DesktopDisplayScale.fromId(s.desktopDisplayScale).id
        val input = DesktopInputMode.fromId(s.desktopInputMode).id
        val threeFinger = ThreeFingerTapAction.fromId(s.desktopThreeFingerTap).id
        val touchPinch = DesktopTouchPinchMode.fromId(s.desktopTouchPinchMode).id
        val canvas = DesktopCanvasOrientation.fromId(s.desktopCanvasOrientation).id
        val fullscreenOri = DesktopOrientationMode.fromId(
            s.desktopFullscreenOrientation,
            DesktopOrientationMode.LANDSCAPE,
        ).id
        val hudStyle = DesktopHudStyle.fromId(s.desktopHudStyle).id
        val hudEdge = DesktopHudPolicy.normalizeAnchorEdge(s.desktopHudAnchorEdge)
        val hudY = DesktopHudPolicy.normalizeAnchorY(s.desktopHudAnchorYFraction)
        val resolvedQuick = DesktopHudPolicy.resolveQuickActions(s.desktopHudQuickActions)
        val hudQuickIds = if (resolvedQuick == DesktopHudPolicy.DEFAULT_QUICK_ACTIONS) emptyList() else resolvedQuick.map { it.id }
        val termFont = s.terminalFontSizeSp.coerceIn(MIN_TERM_FONT_SP, MAX_TERM_FONT_SP)
        val sens = s.desktopTouchSensitivity.takeIf { it.isFinite() }?.coerceIn(0.4f, 2.5f) ?: 1.0f

        stateFlow.update {
            it.copy(
                desktopAspectMode = aspect,
                desktopDisplayScale = scale,
                desktopInputMode = input,
                desktopTouchSensitivity = sens,
                desktopNaturalScroll = s.desktopNaturalScroll,
                desktopZeroLatencyTap = s.desktopZeroLatencyTap,
                desktopThreeFingerTap = threeFinger,
                desktopTouchPinchMode = touchPinch,
                desktopAutoCaptureExternalInput = s.desktopAutoCaptureExternalInput,
                desktopCutoutSafeArea = s.desktopCutoutSafeArea,
                desktopAutoFullscreen = s.desktopAutoFullscreen,
                desktopCanvasOrientation = canvas,
                desktopFullscreenOrientation = fullscreenOri,
                desktopKeepScreenOn = s.desktopKeepScreenOn,
                desktopHudStyle = hudStyle,
                desktopHudAnchorEdge = hudEdge,
                desktopHudAnchorYFraction = hudY,
                desktopHudQuickActions = hudQuickIds,
                terminalFontSizeSp = termFont,
                terminalExtraKeysJson = s.terminalExtraKeysJson,
                desktopExtraKeysJson = s.desktopExtraKeysJson,
                shareExtraKeysLayout = s.shareExtraKeysLayout,
            )
        }
        desktopController.applyWorkstationPrefs(
            aspectMode = aspect,
            displayScale = scale,
            inputMode = input,
            cutoutSafeArea = s.desktopCutoutSafeArea,
            autoFullscreen = s.desktopAutoFullscreen,
            canvasOrientation = canvas,
            keepScreenOn = s.desktopKeepScreenOn,
            reconfigureIfChanged = triggerReconfigure,
        )
    }
}
