package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardCommandKey
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonColors
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import io.github.beingnoability.aegisbox.ui.theme.tabular
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.ThreeFingerTapAction
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InputAndTouchSettingsCard(
    state: AegisUiState,
    segColors: SegmentedButtonColors,
    onOpenExtraKeyEditor: (String) -> Unit,
    onSetDesktopInputMode: (String) -> Unit,
    onSetDesktopTouchSensitivity: (Float) -> Unit,
    onSetDesktopNaturalScroll: (Boolean) -> Unit,
    onSetDesktopZeroLatencyTap: (Boolean) -> Unit,
    onSetDesktopThreeFingerTap: (String) -> Unit,
    onSetDesktopCutoutSafeArea: (Boolean) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current

    GroupedSettingsCard(title = stringResource(R.string.settings_input_title)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_extra_keys_row")
                .clickable { onOpenExtraKeyEditor("terminal") }
                .padding(horizontal = 14.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.KeyboardCommandKey, contentDescription = null, tint = cs.onSurfaceVariant)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.settings_extra_keys_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.settings_extra_keys_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
        }
        SettingsHairlineDivider()

        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.settings_input_mode_label), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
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
                Text(stringResource(R.string.settings_sensitivity_label), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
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

        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.settings_three_finger_label), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            val actions = listOf(
                ThreeFingerTapAction.MIDDLE_CLICK.id to stringResource(R.string.settings_three_finger_middle),
                ThreeFingerTapAction.DISABLED.id to stringResource(R.string.settings_freeze_off),
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                actions.forEachIndexed { idx, (id, label) ->
                    SegmentedButton(
                        selected = state.desktopThreeFingerTap == id,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSetDesktopThreeFingerTap(id)
                        },
                        shape = SegmentedButtonDefaults.itemShape(idx, actions.size),
                        colors = segColors,
                        icon = {},
                    ) { Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        SettingsHairlineDivider()
        InputSwitchRow(
            title = stringResource(R.string.settings_cutout_safe_title),
            subtitle = stringResource(R.string.settings_cutout_safe_desc),
            checked = state.desktopCutoutSafeArea,
            onCheckedChange = onSetDesktopCutoutSafeArea,
        )
    }
}

@Composable
private fun InputSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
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
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
