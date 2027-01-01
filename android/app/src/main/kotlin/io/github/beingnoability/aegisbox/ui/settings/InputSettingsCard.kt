package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.KeyboardCommandKey
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonColors
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.tabular
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopTouchPinchMode
import io.github.beingnoability.aegisbox.ui.workspace.MAX_TERM_FONT_SP
import io.github.beingnoability.aegisbox.ui.workspace.MIN_TERM_FONT_SP
import io.github.beingnoability.aegisbox.ui.workspace.ThreeFingerTapAction
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InputSettingsScreen(
    state: AegisUiState,
    onBack: () -> Unit,
    onOpenExtraKeyEditor: (String) -> Unit = {},
    onSetTerminalFontSizeSp: (Int) -> Unit = {},
    onSetDesktopInputMode: (String) -> Unit = {},
    onSetDesktopTouchSensitivity: (Float) -> Unit = {},
    onSetDesktopNaturalScroll: (Boolean) -> Unit = {},
    onSetDesktopZeroLatencyTap: (Boolean) -> Unit = {},
    onSetDesktopThreeFingerTap: (String) -> Unit = {},
    onSetDesktopTouchPinchMode: (String) -> Unit = {},
    onSetDesktopAutoCaptureExternalInput: (Boolean) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val segColors = aegisSegmentedButtonColors()

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_input_terminal_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            // Card 1: Extra Keys Layout + Default Terminal Font Size
            GroupedSettingsCard {
                SettingsGroupRow(
                    icon = Icons.Rounded.KeyboardCommandKey,
                    title = stringResource(R.string.settings_extra_keys_title),
                    subtitle = stringResource(R.string.settings_extra_keys_subtitle),
                    trailingText = null,
                    modifier = Modifier.testTag("settings_extra_keys_row"),
                    onClick = { onOpenExtraKeyEditor("terminal") },
                )
                SettingsHairlineDivider()
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    var sliderFont by remember(state.terminalFontSizeSp) {
                        mutableFloatStateOf(
                            state.terminalFontSizeSp.coerceIn(MIN_TERM_FONT_SP, MAX_TERM_FONT_SP).toFloat(),
                        )
                    }
                    val displaySp = sliderFont.roundToInt().coerceIn(MIN_TERM_FONT_SP, MAX_TERM_FONT_SP)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            text = stringResource(R.string.settings_terminal_font_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.onSurfaceVariant,
                        )
                        Text(
                            text = "${displaySp}sp",
                            modifier = Modifier.testTag("settings_terminal_font_value"),
                            style = MaterialTheme.typography.labelMedium.tabular(),
                            color = cs.onSurface,
                        )
                    }
                    Slider(
                        modifier = Modifier.testTag("settings_terminal_font_slider"),
                        value = sliderFont,
                        onValueChange = { sliderFont = it },
                        onValueChangeFinished = {
                            onSetTerminalFontSizeSp(sliderFont.roundToInt().coerceIn(MIN_TERM_FONT_SP, MAX_TERM_FONT_SP))
                        },
                        valueRange = MIN_TERM_FONT_SP.toFloat()..MAX_TERM_FONT_SP.toFloat(),
                        steps = MAX_TERM_FONT_SP - MIN_TERM_FONT_SP - 1,
                    )
                    Text(
                        text = stringResource(R.string.settings_terminal_font_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }

            // Card 2: Desktop Touch & Trackpad controls
            DesktopTouchSettingsCard(
                state = state,
                segColors = segColors,
                onSetDesktopInputMode = onSetDesktopInputMode,
                onSetDesktopTouchSensitivity = onSetDesktopTouchSensitivity,
                onSetDesktopNaturalScroll = onSetDesktopNaturalScroll,
                onSetDesktopZeroLatencyTap = onSetDesktopZeroLatencyTap,
                onSetDesktopThreeFingerTap = onSetDesktopThreeFingerTap,
                onSetDesktopTouchPinchMode = onSetDesktopTouchPinchMode,
                onSetDesktopAutoCaptureExternalInput = onSetDesktopAutoCaptureExternalInput,
            )

            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DesktopTouchSettingsCard(
    state: AegisUiState,
    segColors: SegmentedButtonColors,
    onSetDesktopInputMode: (String) -> Unit,
    onSetDesktopTouchSensitivity: (Float) -> Unit,
    onSetDesktopNaturalScroll: (Boolean) -> Unit,
    onSetDesktopZeroLatencyTap: (Boolean) -> Unit,
    onSetDesktopThreeFingerTap: (String) -> Unit,
    onSetDesktopTouchPinchMode: (String) -> Unit = {},
    onSetDesktopAutoCaptureExternalInput: (Boolean) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current

    GroupedSettingsCard(title = stringResource(R.string.workspace_desktop)) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_input_mode_label),
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
            val modes = listOf(
                DesktopInputMode.TRACKPAD.id to stringResource(R.string.workspace_trackpad_mode),
                DesktopInputMode.DIRECT_TOUCH.id to stringResource(R.string.workspace_touch_mode),
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { idx, (id, label) ->
                    SegmentedButton(
                        modifier = Modifier.testTag("settings_input_$id"),
                        selected = state.desktopInputMode == id,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSetDesktopInputMode(id)
                        },
                        shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                        colors = segColors,
                        icon = {},
                    ) { Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        SettingsHairlineDivider()

        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            var sliderSens by remember(state.desktopTouchSensitivity) {
                mutableFloatStateOf(state.desktopTouchSensitivity.coerceIn(0.5f, 2.0f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = stringResource(R.string.settings_sensitivity_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                )
                Text(
                    text = String.format(Locale.US, "%.1fx", sliderSens),
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = cs.onSurface,
                )
            }
            Slider(
                value = sliderSens,
                onValueChange = { sliderSens = it },
                onValueChangeFinished = { onSetDesktopTouchSensitivity(sliderSens) },
                valueRange = 0.5f..2.0f,
                steps = 14,
            )
        }
        SettingsHairlineDivider()

        InputSwitchRow(
            title = stringResource(R.string.settings_natural_scroll_title),
            subtitle = stringResource(R.string.settings_natural_scroll_desc),
            checked = state.desktopNaturalScroll,
            onCheckedChange = onSetDesktopNaturalScroll,
        )
        SettingsHairlineDivider()
        InputSwitchRow(
            title = stringResource(R.string.settings_zero_latency_tap_title),
            subtitle = stringResource(R.string.settings_zero_latency_tap_desc),
            checked = state.desktopZeroLatencyTap,
            onCheckedChange = onSetDesktopZeroLatencyTap,
        )
        SettingsHairlineDivider()

        val selectedThreeFinger = ThreeFingerTapAction.fromId(state.desktopThreeFingerTap)
        DesktopDisplayChipSection(
            title = stringResource(R.string.settings_three_finger_label),
            options = listOf(
                Triple(ThreeFingerTapAction.MIDDLE_CLICK, stringResource(R.string.settings_three_finger_middle), "settings_three_finger_middle_click"),
                Triple(ThreeFingerTapAction.OPEN_HUD, stringResource(R.string.settings_three_finger_open_hud), "settings_three_finger_open_hud"),
                Triple(ThreeFingerTapAction.DISABLED, stringResource(R.string.settings_freeze_off), "settings_three_finger_disabled"),
            ),
            selectedValue = selectedThreeFinger,
            onSelect = { onSetDesktopThreeFingerTap(it.id) },
        )
        SettingsHairlineDivider()

        val selectedTouchPinch = DesktopTouchPinchMode.fromId(state.desktopTouchPinchMode)
        DesktopDisplayChipSection(
            title = stringResource(R.string.settings_touch_pinch_label),
            subtitle = stringResource(R.string.settings_touch_pinch_desc),
            options = listOf(
                Triple(DesktopTouchPinchMode.DESKTOP, stringResource(R.string.settings_touch_pinch_desktop), "settings_touch_pinch_desktop"),
                Triple(DesktopTouchPinchMode.MULTITOUCH, stringResource(R.string.settings_touch_pinch_multitouch), "settings_touch_pinch_multitouch"),
            ),
            selectedValue = selectedTouchPinch,
            onSelect = { onSetDesktopTouchPinchMode(it.id) },
        )
        SettingsHairlineDivider()
        InputSwitchRow(
            title = stringResource(R.string.settings_auto_capture_ext_input_title),
            subtitle = stringResource(R.string.settings_auto_capture_ext_input_desc),
            checked = state.desktopAutoCaptureExternalInput,
            onCheckedChange = onSetDesktopAutoCaptureExternalInput,
            switchTag = "settings_auto_capture_ext_input_switch",
        )
    }
}

@Composable
private fun InputSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTag: String? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = cs.onSurface, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        Switch(
            modifier = if (switchTag != null) Modifier.testTag(switchTag) else Modifier,
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
