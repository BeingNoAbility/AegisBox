package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyId
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeySlot

private data class ExtraKeyCategory(
    val titleRes: Int,
    val keys: List<ExtraKeyId>,
)

private val EXTRA_KEY_CATEGORIES = listOf(
    ExtraKeyCategory(
        R.string.extra_key_cat_modifiers,
        listOf(ExtraKeyId.CTRL, ExtraKeyId.ALT, ExtraKeyId.SHIFT, ExtraKeyId.SUPER),
    ),
    ExtraKeyCategory(
        R.string.extra_key_cat_nav,
        listOf(
            ExtraKeyId.ESC, ExtraKeyId.TAB, ExtraKeyId.ENTER, ExtraKeyId.BKSP, ExtraKeyId.DEL, ExtraKeyId.INS,
            ExtraKeyId.UP, ExtraKeyId.DOWN, ExtraKeyId.LEFT, ExtraKeyId.RIGHT,
            ExtraKeyId.HOME, ExtraKeyId.END, ExtraKeyId.PGUP, ExtraKeyId.PGDN,
        ),
    ),
    ExtraKeyCategory(
        R.string.extra_key_cat_function,
        listOf(
            ExtraKeyId.FN,
            ExtraKeyId.F1, ExtraKeyId.F2, ExtraKeyId.F3, ExtraKeyId.F4, ExtraKeyId.F5, ExtraKeyId.F6,
            ExtraKeyId.F7, ExtraKeyId.F8, ExtraKeyId.F9, ExtraKeyId.F10, ExtraKeyId.F11, ExtraKeyId.F12,
        ),
    ),
    ExtraKeyCategory(
        R.string.extra_key_cat_actions,
        listOf(ExtraKeyId.PASTE, ExtraKeyId.KEYBOARD, ExtraKeyId.CTRL_C, ExtraKeyId.CTRL_D, ExtraKeyId.ALT_F4, ExtraKeyId.ALT_TAB),
    ),
    ExtraKeyCategory(
        R.string.extra_key_cat_symbols,
        listOf(
            ExtraKeyId.SLASH, ExtraKeyId.BACKSLASH, ExtraKeyId.MINUS, ExtraKeyId.UNDERSCORE,
            ExtraKeyId.PIPE, ExtraKeyId.TILDE, ExtraKeyId.EQUALS, ExtraKeyId.COLON,
            ExtraKeyId.LBRACE, ExtraKeyId.RBRACE, ExtraKeyId.LBRACKET, ExtraKeyId.RBRACKET,
            ExtraKeyId.LT, ExtraKeyId.GT, ExtraKeyId.DOLLAR, ExtraKeyId.QUOTE, ExtraKeyId.APOS, ExtraKeyId.GRAVE,
        ),
    ),
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ExtraKeyPickerDialog(
    initialSlot: ExtraKeySlot,
    canRemoveSlot: Boolean,
    onConfirm: (ExtraKeySlot) -> Unit,
    onRemoveSlot: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var selectedPrimary by remember(initialSlot) { mutableStateOf(initialSlot.primary) }
    var selectedSwipeUp by remember(initialSlot) { mutableStateOf(initialSlot.swipeUp) }
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Primary, 1 = Swipe-Up

    val segColors = SegmentedButtonDefaults.colors(
        activeContainerColor = cs.secondaryContainer,
        activeContentColor = cs.onSecondaryContainer,
        inactiveContainerColor = cs.surfaceContainerLow,
        inactiveContentColor = cs.onSurfaceVariant,
        activeBorderColor = cs.outlineVariant,
        inactiveBorderColor = cs.outlineVariant,
    )

    AlertDialog(
        modifier = Modifier.testTag("extra_key_picker_dialog"),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = {
            Text(
                text = stringResource(R.string.extra_key_picker_title),
                style = MaterialTheme.typography.titleMedium,
                color = cs.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    val tabs = listOf(
                        stringResource(R.string.extra_key_picker_primary, selectedPrimary.label),
                        stringResource(R.string.extra_key_picker_swipe_up, selectedSwipeUp?.label ?: "—"),
                    )
                    tabs.forEachIndexed { idx, label ->
                        SegmentedButton(
                            modifier = Modifier.testTag("extra_key_picker_tab_$idx"),
                            selected = activeTab == idx,
                            onClick = { activeTab = idx },
                            shape = SegmentedButtonDefaults.itemShape(idx, tabs.size),
                            colors = segColors,
                            icon = {},
                        ) {
                            Text(label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (activeTab == 1) {
                        val isNone = selectedSwipeUp == null
                        OutlinedButton(
                            onClick = { selectedSwipeUp = null },
                            modifier = Modifier.testTag("extra_key_pick_NONE"),
                            shape = RoundedCornerShape(AegisRadius.control),
                            border = BorderStroke(0.75.dp, if (isNone) cs.primary else cs.outlineVariant),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (isNone) cs.primary else cs.surfaceContainer,
                                contentColor = if (isNone) cs.onPrimary else cs.onSurface,
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.extra_key_picker_none), fontSize = 11.sp)
                        }
                    }
                    EXTRA_KEY_CATEGORIES.forEach { cat ->
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = stringResource(cat.titleRes),
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                                fontWeight = FontWeight.Medium,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                cat.keys.forEach { keyId ->
                                    val selected = if (activeTab == 0) selectedPrimary == keyId else selectedSwipeUp == keyId
                                    OutlinedButton(
                                        onClick = {
                                            if (activeTab == 0) selectedPrimary = keyId else selectedSwipeUp = keyId
                                        },
                                        modifier = Modifier.testTag("extra_key_pick_${keyId.name}"),
                                        shape = RoundedCornerShape(7.dp),
                                        border = BorderStroke(0.75.dp, if (selected) cs.primary else cs.outlineVariant),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = if (selected) cs.primary else cs.surfaceContainer,
                                            contentColor = if (selected) cs.onPrimary else cs.onSurface,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            text = keyId.label,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (canRemoveSlot) {
                    TextButton(
                        onClick = onRemoveSlot,
                        modifier = Modifier.testTag("extra_key_picker_remove"),
                    ) {
                        Text(stringResource(R.string.action_remove), color = cs.error)
                    }
                }
                TextButton(
                    onClick = { onConfirm(ExtraKeySlot(selectedPrimary, selectedSwipeUp)) },
                    modifier = Modifier.testTag("extra_key_picker_confirm"),
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel), color = cs.onSurfaceVariant)
            }
        },
    )
}
