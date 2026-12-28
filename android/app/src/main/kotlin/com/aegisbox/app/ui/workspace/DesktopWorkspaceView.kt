package com.aegisbox.app.ui.workspace

import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aegisbox.app.R
import com.aegisbox.app.core.NativeDisplayBridge
import com.aegisbox.app.ui.AegisUiState
import com.aegisbox.app.ui.AegisViewModel
import com.aegisbox.app.ui.components.EmptyStateCard
import com.aegisbox.app.ui.theme.AegisTheme
import com.aegisbox.app.ui.theme.aegisTextFieldColors
import kotlin.math.abs
import kotlin.math.hypot

@Composable
internal fun DesktopWorkspaceView(
    vm: AegisViewModel,
    state: AegisUiState,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val desktop by vm.desktopState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val density = LocalDensity.current
    val instId = desktop.desktopInstanceId
        ?: state.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
    var showImeInput by remember { mutableStateOf(false) }
    var imeText by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose {
            if (vm.desktopState.value.activeExternalDisplayId == null) {
                vm.detachDesktopSurface()
            }
        }
    }

    val shape = if (desktop.desktopFullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(10.dp)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .heightIn(min = 180.dp)
            .background(semantic.terminalCanvas, shape)
            .let { if (desktop.desktopFullscreen) it else it.border(1.dp, cs.outlineVariant, shape) },
    ) {
        val containerW = with(density) { maxWidth.toPx() }
        val containerH = with(density) { maxHeight.toPx() }

        when {
            instId == null -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyStateCard(
                        modifier = Modifier.padding(16.dp),
                        icon = Icons.Rounded.DesktopWindows,
                        title = stringResource(R.string.workspace_desktop),
                        body = stringResource(R.string.workspace_desktop_empty),
                    )
                }
            }
            desktop.activeExternalDisplayId != null -> {
                ExternalMonitorTrackpadSurface(
                    pointerX = desktop.pointerX,
                    pointerY = desktop.pointerY,
                    onRelativeMove = { dx, dy -> vm.sendPointerRelative(dx, dy) },
                    onClick = { btn -> vm.sendPointerClick(btn) },
                )
            }
            else -> {
                val aspect = (desktop.desktopWidth.toFloat() / desktop.desktopHeight.coerceAtLeast(1))
                    .coerceIn(0.45f, 2.6f)
                val fitW = if (maxWidth / aspect <= maxHeight) maxWidth else maxHeight * aspect
                val fitH = fitW / aspect
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    key(instId) {
                        AndroidView(
                            modifier = Modifier.size(fitW, fitH).testTag("desktop_surface_view"),
                            factory = { ctx ->
                                createDesktopSurfaceView(ctx, vm, instId)
                            },
                        )
                    }
                }
            }
        }

        if (desktop.x11Booting) {
            LinearProgressIndicator(
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
                color = cs.primary,
                trackColor = cs.surfaceContainerHigh,
            )
        }

        // External USB-C DP badge chip when external display is detected
        desktop.externalMonitors.firstOrNull()?.let { mon ->
            val active = desktop.activeExternalDisplayId == mon.displayId
            Button(
                onClick = { vm.toggleExternalMonitor(context, mon.displayId) },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .testTag("desktop_dp_badge"),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (active) semantic.statusPaused else cs.primary,
                    contentColor = cs.onPrimary,
                ),
            ) {
                Icon(Icons.Rounded.DesktopWindows, contentDescription = null, modifier = Modifier.size(14.dp))
                Text(
                    text = if (active) " " + stringResource(R.string.workspace_dp_active) else " DP ${mon.width}×${mon.height}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // Compact reconnect / start desktop action when standby
        if (instId != null && !desktop.desktopConnected && !desktop.x11Booting) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { vm.reconnectDesktopPresenter() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.action_reconnect), color = semantic.terminalInk, fontSize = 12.sp) }
                OutlinedButton(
                    onClick = { vm.launchRealX11Desktop(instId) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.workspace_start_desktop), color = semantic.terminalInk, fontSize = 12.sp) }
            }
        }

        if (instId != null) {
            DesktopFpsOverlayPill(desktop = desktop)

            DesktopFloatingControlBall(
                desktop = desktop,
                containerWidthPx = containerW,
                containerHeightPx = containerH,
                showImeBar = showImeInput,
                onToggleFullscreen = { vm.setDesktopFullscreen(!desktop.desktopFullscreen) },
                onToggleTouchpad = { vm.toggleTouchpadMode() },
                onSelectPreset = { vm.setDesktopResolutionPreset(it) },
                onToggleFps = { vm.toggleFpsOverlay() },
                onToggleIme = { showImeInput = !showImeInput },
                onPasteClipboard = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    if (!clip.isNullOrEmpty()) vm.sendDesktopText(clip)
                },
                onToggleExternalMonitor = { displayId -> vm.toggleExternalMonitor(context, displayId) },
                onReconnect = { vm.reconnectDesktopPresenter() },
            )
        }

        // On-demand IME input overlay bar (floats above keyboard without resizing SurfaceView swapchain)
        if (showImeInput && instId != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .imePadding()
                    .background(cs.surfaceContainerLow.copy(alpha = 0.96f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = imeText,
                    onValueChange = { imeText = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.workspace_ime_placeholder), fontSize = 12.sp) },
                    colors = aegisTextFieldColors(),
                )
                Button(
                    onClick = {
                        if (imeText.isNotEmpty()) {
                            vm.sendDesktopText(imeText + "\n")
                            imeText = ""
                        }
                    },
                    enabled = desktop.desktopConnected,
                ) { Text(stringResource(R.string.workspace_send), fontWeight = FontWeight.SemiBold) }
                IconButton(onClick = { showImeInput = false }) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close), tint = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ExternalMonitorTrackpadSurface(
    pointerX: Int,
    pointerY: Int,
    onRelativeMove: (Float, Float) -> Unit,
    onClick: (Int) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var maxPointers = 0
                    var downTimeMs = 0L
                    var totalDist = 0f
                    var scrollAccumY = 0f
                    var prevAvgX = 0f
                    var prevAvgY = 0f
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        val count = pressed.size
                        when (event.type) {
                            PointerEventType.Press -> {
                                if (maxPointers == 0) {
                                    downTimeMs = System.currentTimeMillis()
                                    totalDist = 0f
                                    scrollAccumY = 0f
                                }
                                if (count > maxPointers) maxPointers = count
                                if (count > 0) {
                                    prevAvgX = pressed.map { it.position.x }.average().toFloat()
                                    prevAvgY = pressed.map { it.position.y }.average().toFloat()
                                }
                            }
                            PointerEventType.Move -> {
                                if (count > 0) {
                                    val avgX = pressed.map { it.position.x }.average().toFloat()
                                    val avgY = pressed.map { it.position.y }.average().toFloat()
                                    val dx = avgX - prevAvgX
                                    val dy = avgY - prevAvgY
                                    prevAvgX = avgX
                                    prevAvgY = avgY
                                    totalDist += hypot(dx, dy)
                                    if (count >= 2) {
                                        scrollAccumY += dy
                                        while (abs(scrollAccumY) >= 28f) {
                                            if (scrollAccumY > 0f) {
                                                onClick(5)
                                                scrollAccumY -= 28f
                                            } else {
                                                onClick(4)
                                                scrollAccumY += 28f
                                            }
                                        }
                                    } else if (maxPointers == 1) {
                                        onRelativeMove(dx, dy)
                                    }
                                    pressed.forEach { it.consume() }
                                }
                            }
                            PointerEventType.Release -> {
                                if (count == 0) {
                                    val elapsed = System.currentTimeMillis() - downTimeMs
                                    if (elapsed < 260L && totalDist < 24f) {
                                        if (maxPointers >= 2) onClick(3) else onClick(1)
                                    }
                                    maxPointers = 0
                                }
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val semanticTrackpad = AegisTheme.semantic
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.workspace_external_active_title),
                color = semanticTrackpad.terminalInk,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
            )
            Text(
                text = stringResource(R.string.workspace_trackpad_hint),
                color = semanticTrackpad.terminalInk.copy(alpha = 0.72f),
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Text(
                text = stringResource(R.string.workspace_cursor_pos, pointerX, pointerY),
                color = semanticTrackpad.terminalInk.copy(alpha = 0.85f),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        }
    }
}

private fun createDesktopSurfaceView(
    ctx: Context,
    vm: AegisViewModel,
    instId: Int,
): SurfaceView = SurfaceView(ctx).apply {
    isFocusable = true
    isFocusableInTouchMode = true
    var surfaceAttached = false
    holder.addCallback(object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceAttached = false
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            if (!surfaceAttached) {
                surfaceAttached = true
                vm.attachDesktopSurfaceAdaptive(instId, holder.surface, w, h)
            } else {
                vm.updateDesktopSurfaceSize(w, h)
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceAttached = false
            vm.detachDesktopSurface(expectedSurface = holder.surface)
        }
    })

    // Multi-touch gesture tracker: 1-finger tap/drag, 2-finger tap -> right click, 2-finger drag -> wheel
    var lastX = 0f
    var lastY = 0f
    var maxPointers = 0
    var totalDist = 0f
    var scrollAccumY = 0f
    var directLeftDown = false

    setOnTouchListener { v, ev ->
        v.requestFocus()
        val ds = vm.desktopState.value
        val vw = v.width.coerceAtLeast(1)
        val vh = v.height.coerceAtLeast(1)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = ev.x
                lastY = ev.y
                maxPointers = 1
                totalDist = 0f
                scrollAccumY = 0f
                if (!ds.touchpadMode) {
                    vm.sendPointerAbsolute((ev.x * ds.desktopWidth / vw).toInt(), (ev.y * ds.desktopHeight / vh).toInt())
                    vm.sendPointerButton(1, true)
                    directLeftDown = true
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount > maxPointers) maxPointers = ev.pointerCount
                if (directLeftDown) {
                    vm.sendPointerButton(1, false)
                    directLeftDown = false
                }
                if (ev.pointerCount >= 2) {
                    lastX = (ev.getX(0) + ev.getX(1)) * 0.5f
                    lastY = (ev.getY(0) + ev.getY(1)) * 0.5f
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount >= 2) {
                    val midX = (ev.getX(0) + ev.getX(1)) * 0.5f
                    val midY = (ev.getY(0) + ev.getY(1)) * 0.5f
                    val dx = midX - lastX
                    val dy = midY - lastY
                    lastX = midX
                    lastY = midY
                    totalDist += hypot(dx, dy)
                    scrollAccumY += dy
                    while (abs(scrollAccumY) >= 28f) {
                        if (scrollAccumY > 0f) {
                            vm.sendPointerClick(5)
                            scrollAccumY -= 28f
                        } else {
                            vm.sendPointerClick(4)
                            scrollAccumY += 28f
                        }
                    }
                } else if (maxPointers == 1) {
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    totalDist += hypot(dx, dy)
                    if (ds.touchpadMode) {
                        vm.sendPointerRelative(dx, dy)
                        lastX = ev.x
                        lastY = ev.y
                    } else {
                        vm.sendPointerAbsolute((ev.x * ds.desktopWidth / vw).toInt(), (ev.y * ds.desktopHeight / vh).toInt())
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (directLeftDown) {
                    vm.sendPointerButton(1, false)
                    directLeftDown = false
                }
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    val elapsed = ev.eventTime - ev.downTime
                    if (maxPointers >= 2 && elapsed < 260L && totalDist < 24f) {
                        vm.sendPointerClick(3) // 2-finger tap -> right click
                    } else if (ds.touchpadMode && maxPointers == 1 && elapsed < 200L && totalDist < 18f) {
                        vm.sendPointerClick(1) // 1-finger tap -> left click
                    }
                }
                maxPointers = 0
                scrollAccumY = 0f
            }
        }
        true
    }
    setOnCapturedPointerListener { _, ev ->
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> vm.sendPointerRelative(ev.x, ev.y)
            MotionEvent.ACTION_BUTTON_PRESS -> vm.sendPointerButton(1, true)
            MotionEvent.ACTION_BUTTON_RELEASE -> vm.sendPointerButton(1, false)
        }
        true
    }
    setOnKeyListener { _, _, keyEvent ->
        val sym = NativeDisplayBridge.androidKeyToX11KeySym(keyEvent)
        if (sym != null) {
            when (keyEvent.action) {
                KeyEvent.ACTION_DOWN -> vm.sendX11KeySym(sym, true)
                KeyEvent.ACTION_UP -> vm.sendX11KeySym(sym, false)
            }
            true
        } else {
            false
        }
    }
}
