package io.github.beingnoability.aegisbox.ui.workspace

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R

private const val MODIFIER_DOUBLE_TAP_WINDOW_MS = 300L
private val KEY_ROW_HEIGHT = 36.dp
private val SWIPE_UP_THRESHOLD = 18.dp

/**
 * Shared Calm Precision monochrome multi-row extra-keys bar used by both Terminal and Desktop.
 *
 * Supports `1..3` compact rows (`36dp`), temporary `FN` overlay (`F1..F12` + desktop macros),
 * Termux-style swipe-up (`> 18dp`) secondary keys with subtle corner glyph, 3-state modifier
 * latch/lock (`OFF -> LATCHED -> LOCKED` with `4dp` dot), optional customize/collapse controls,
 * and automatic [WindowInsets.displayCutout] padding.
 */
@Composable
fun AegisExtraKeysBar(
    layout: ExtraKeyLayoutConfig,
    modifiers: ExtraKeyModifiers,
    onModifiersChange: (ExtraKeyModifiers) -> Unit,
    onKeyTriggered: (ExtraKeyId) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    respectCutout: Boolean = true,
    onOpenCustomize: (() -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    var fnLayerState by remember { mutableStateOf(ModifierLatchState.OFF) }
    val lastModTapTimes = remember { mutableStateMapOf<ExtraKeyId, Long>() }
    val latestEnabled by rememberUpdatedState(enabled)
    val latestModifiers by rememberUpdatedState(modifiers)
    val latestOnModifiersChange by rememberUpdatedState(onModifiersChange)
    val latestOnKeyTriggered by rememberUpdatedState(onKeyTriggered)

    val displayedRows = if (fnLayerState.isActive) {
        ExtraKeyDefaults.FN_OVERLAY_ROWS
    } else {
        layout.rows.ifEmpty { ExtraKeyDefaults.PRESET_COMPACT_1ROW.rows }
    }

    fun nextLatchOnTap(keyId: ExtraKeyId, cur: ModifierLatchState): ModifierLatchState {
        val now = SystemClock.uptimeMillis()
        val prevTap = lastModTapTimes[keyId] ?: 0L
        return when {
            cur == ModifierLatchState.LOCKED -> {
                lastModTapTimes[keyId] = 0L
                ModifierLatchState.OFF
            }
            cur == ModifierLatchState.LATCHED && (now - prevTap) < MODIFIER_DOUBLE_TAP_WINDOW_MS -> {
                lastModTapTimes[keyId] = 0L
                ModifierLatchState.LOCKED
            }
            cur == ModifierLatchState.LATCHED -> {
                lastModTapTimes[keyId] = 0L
                ModifierLatchState.OFF
            }
            else -> {
                lastModTapTimes[keyId] = now
                ModifierLatchState.LATCHED
            }
        }
    }

    fun handleKeyActivation(keyId: ExtraKeyId) {
        if (!latestEnabled) return
        if (keyId == ExtraKeyId.FN) {
            fnLayerState = nextLatchOnTap(ExtraKeyId.FN, fnLayerState)
            return
        }
        if (keyId.isModifier) {
            val nextState = nextLatchOnTap(keyId, latestModifiers.stateOf(keyId))
            val updated = when (nextState) {
                ModifierLatchState.LOCKED -> latestModifiers.lockModifier(keyId)
                ModifierLatchState.LATCHED -> latestModifiers.tapModifier(keyId)
                ModifierLatchState.OFF -> latestModifiers.tapModifier(keyId)
            }
            latestOnModifiersChange(updated)
            return
        }
        latestOnKeyTriggered(keyId)
        if (fnLayerState == ModifierLatchState.LATCHED) fnLayerState = ModifierLatchState.OFF
    }

    val cutoutModifier = if (respectCutout) {
        Modifier.windowInsetsPadding(
            WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
        )
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(cs.surfaceContainerLow)
            .border(0.75.dp, cs.outlineVariant)
            .then(cutoutModifier)
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .testTag("aegis_extra_keys_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            val availWidth = maxWidth
            val minCellWidth = 34.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val scrollCellWidth = 38.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                displayedRows.forEachIndexed { rowIdx, rowSlots ->
                    val useScroll = rowSlots.isNotEmpty() && (availWidth / rowSlots.size) < minCellWidth
                    val rowMod = Modifier
                        .fillMaxWidth()
                        .height(KEY_ROW_HEIGHT)
                        .let { if (useScroll) it.horizontalScroll(rememberScrollState()) else it }
                        .testTag("extra_keys_row_$rowIdx")
                    Row(
                        modifier = rowMod,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        rowSlots.forEach { slot ->
                            val latchState = when {
                                slot.primary == ExtraKeyId.FN -> fnLayerState
                                slot.primary.isModifier -> modifiers.stateOf(slot.primary)
                                else -> ModifierLatchState.OFF
                            }
                            ExtraKeyCell(
                                slot = slot,
                                latchState = latchState,
                                enabled = enabled,
                                onActivate = { handleKeyActivation(it) },
                                modifier = if (useScroll) Modifier.width(scrollCellWidth) else Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        if (onOpenCustomize != null || onCollapse != null) {
            val singleRowBoth = displayedRows.size == 1 && onOpenCustomize != null && onCollapse != null
            if (singleRowBoth) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    ExtraKeysSideButtons(onOpenCustomize = onOpenCustomize, onCollapse = onCollapse)
                }
            } else {
                Column(
                    modifier = Modifier.width(30.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    ExtraKeysSideButtons(onOpenCustomize = onOpenCustomize, onCollapse = onCollapse)
                }
            }
        }
    }
}

@Composable
private fun ExtraKeysSideButtons(
    onOpenCustomize: (() -> Unit)?,
    onCollapse: (() -> Unit)?,
) {
    val cs = MaterialTheme.colorScheme
    val noFocus = Modifier.focusProperties { canFocus = false }
    if (onOpenCustomize != null) {
        IconButton(onClick = onOpenCustomize, modifier = noFocus.size(30.dp).testTag("extra_keys_customize_btn")) {
            Icon(
                Icons.Rounded.Tune,
                contentDescription = stringResource(R.string.extra_keys_customize_cd),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
    }
    if (onCollapse != null) {
        IconButton(onClick = onCollapse, modifier = noFocus.size(30.dp).testTag("extra_keys_collapse_btn")) {
            Icon(
                Icons.Rounded.KeyboardArrowDown,
                contentDescription = stringResource(R.string.extra_keys_collapse_cd),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun ExtraKeyCell(
    slot: ExtraKeySlot,
    latchState: ModifierLatchState,
    enabled: Boolean,
    onActivate: (ExtraKeyId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val swipeUpPx = with(LocalDensity.current) { SWIPE_UP_THRESHOLD.toPx() }
    val latestSlot by rememberUpdatedState(slot)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnActivate by rememberUpdatedState(onActivate)

    var pressed by remember { mutableStateOf(false) }
    var swipeUpPreview by remember { mutableStateOf(false) }

    val active = latchState.isActive
    val locked = latchState == ModifierLatchState.LOCKED
    val shape = RoundedCornerShape(7.dp)

    val containerColor = when {
        !enabled -> cs.surfaceContainer.copy(alpha = 0.55f)
        active -> cs.primary
        swipeUpPreview -> cs.surfaceContainerHighest
        pressed -> cs.surfaceContainerHigh
        else -> cs.surfaceContainer
    }
    val borderColor = when {
        !enabled -> cs.outlineVariant.copy(alpha = 0.55f)
        active -> cs.primary
        swipeUpPreview || pressed -> cs.outline
        else -> cs.outlineVariant
    }
    val primaryTextColor = when {
        !enabled -> cs.onSurface.copy(alpha = 0.45f)
        active -> cs.onPrimary
        swipeUpPreview -> cs.onSurfaceVariant.copy(alpha = 0.55f)
        else -> cs.onSurface
    }
    val secondaryTextColor = when {
        !enabled -> cs.onSurfaceVariant.copy(alpha = 0.35f)
        swipeUpPreview -> cs.primary
        active -> cs.onPrimary.copy(alpha = 0.78f)
        else -> cs.onSurfaceVariant.copy(alpha = 0.72f)
    }

    val keyContentDescription = slot.swipeUp?.let { alt ->
        stringResource(R.string.extra_keys_swipe_up_cd_fmt, slot.primary.label, alt.label)
    } ?: slot.primary.label

    Box(
        modifier = modifier
            .focusProperties { canFocus = false }
            .height(KEY_ROW_HEIGHT)
            .clip(shape)
            .background(containerColor, shape)
            .border(0.75.dp, borderColor, shape)
            .testTag("extra_key_${slot.primary.name}")
            .semantics {
                role = Role.Button
                contentDescription = keyContentDescription
                onClick {
                    if (latestEnabled) {
                        latestOnActivate(latestSlot.primary)
                        true
                    } else {
                        false
                    }
                }
            }
            .pointerInput(slot.primary, slot.swipeUp, enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downY = down.position.y
                    pressed = true
                    swipeUpPreview = false
                    var cancelled = false
                    var triggeredSwipe = false
                    try {
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Main)
                            val change = ev.changes.firstOrNull { it.id == down.id }
                            if (change == null || change.isConsumed) {
                                cancelled = true
                                break
                            }
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            triggeredSwipe = latestSlot.swipeUp != null && (change.position.y - downY) < -swipeUpPx
                            swipeUpPreview = triggeredSwipe
                        }
                    } finally {
                        pressed = false
                        swipeUpPreview = false
                    }
                    if (!cancelled && latestEnabled) {
                        latestOnActivate(if (triggeredSwipe && latestSlot.swipeUp != null) latestSlot.swipeUp!! else latestSlot.primary)
                    }
                }
            },
    ) {
        slot.swipeUp?.let { secondary ->
            Text(
                text = secondary.label,
                color = secondaryTextColor,
                fontFamily = FontFamily.Monospace,
                fontSize = if (swipeUpPreview) 9.sp else 8.sp,
                lineHeight = 9.sp,
                fontWeight = if (swipeUpPreview) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 1.dp, end = 3.dp),
            )
        }
        Text(
            text = slot.primary.label,
            color = primaryTextColor,
            fontFamily = FontFamily.Monospace,
            fontSize = if (slot.primary.label.length >= 4) 10.sp else 11.sp,
            lineHeight = 12.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 2.dp),
        )
        if (locked) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 3.dp)
                    .size(4.dp)
                    .background(cs.onPrimary, CircleShape)
                    .testTag("extra_key_lock_dot_${slot.primary.name}"),
            )
        }
    }
}
