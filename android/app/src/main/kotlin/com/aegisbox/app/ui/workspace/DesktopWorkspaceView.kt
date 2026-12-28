package com.aegisbox.app.ui.workspace

import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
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
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors

@Composable
internal fun DesktopWorkspaceView(
    vm: AegisViewModel,
    state: AegisUiState,
    modifier: Modifier = Modifier,
) {
    val desktop by vm.desktopState.collectAsStateWithLifecycle()
    val context = LocalContext.current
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

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (desktop.x11Booting) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = AegisColors.Cyan,
                trackColor = AegisColors.Surface,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusPill(
                text = if (desktop.desktopConnected) "${desktop.gpuTrackLabel} · ${desktop.desktopFps} FPS"
                else desktop.gpuTrackLabel,
                color = if (desktop.desktopConnected) AegisColors.Emerald else AegisColors.Amber,
            )
            OutlinedButton(
                onClick = { vm.toggleTouchpadMode() },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    if (desktop.touchpadMode) stringResource(R.string.workspace_touch_mode)
                    else stringResource(R.string.workspace_trackpad_mode),
                    fontSize = 12.sp,
                )
            }
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    if (!clip.isNullOrEmpty()) vm.sendDesktopText(clip)
                },
                enabled = desktop.desktopConnected,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text(stringResource(R.string.workspace_paste), fontSize = 12.sp) }
            OutlinedButton(
                onClick = { showImeInput = !showImeInput },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Icon(Icons.Rounded.Keyboard, null, modifier = Modifier.size(14.dp))
                Text(" " + stringResource(R.string.workspace_keyboard), fontSize = 12.sp)
            }
            desktop.externalMonitors.forEach { mon ->
                val active = desktop.activeExternalDisplayId == mon.displayId
                Button(
                    onClick = { vm.toggleExternalMonitor(context, mon.displayId) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) AegisColors.Amber else AegisColors.Cyan,
                        contentColor = AegisColors.Bg,
                    ),
                ) {
                    Text(
                        if (active) "Disconnect Display" else "Display ${mon.width}×${mon.height}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (!desktop.desktopConnected && instId != null) {
                OutlinedButton(
                    onClick = { vm.reconnectDesktopPresenter() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.action_reconnect), color = AegisColors.Amber, fontSize = 12.sp) }
                if (!desktop.x11Booting) {
                    OutlinedButton(
                        onClick = { vm.launchRealX11Desktop(instId) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) { Text(stringResource(R.string.workspace_start_desktop), color = AegisColors.Emerald, fontSize = 12.sp) }
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .heightIn(min = 180.dp)
                .background(AegisColors.TerminalBg, RoundedCornerShape(10.dp))
                .border(1.dp, AegisColors.Border, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (instId == null) {
                EmptyStateCard(
                    modifier = Modifier.padding(16.dp),
                    icon = Icons.Rounded.DesktopWindows,
                    title = stringResource(R.string.workspace_desktop),
                    body = stringResource(R.string.workspace_desktop_empty),
                )
            } else if (desktop.activeExternalDisplayId != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = { vm.sendPointerClick(1) }, onLongPress = { vm.sendPointerClick(3) })
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                vm.sendPointerRelative(dragAmount.x, dragAmount.y)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "External Display Active\nDrag to move cursor · Tap = Left Click · Long Press = Right Click\nCursor: (${desktop.pointerX}, ${desktop.pointerY})",
                        color = AegisColors.Cyan,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            } else {
                BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val aspect = 16f / 9f
                    val fitW = if (maxWidth / aspect <= maxHeight) maxWidth else maxHeight * aspect
                    val fitH = fitW / aspect
                    AndroidView(
                        modifier = Modifier.size(fitW, fitH),
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                isFocusable = true
                                isFocusableInTouchMode = true
                                var surfaceAttached = false
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(holder: SurfaceHolder) { surfaceAttached = false }
                                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                                        if (w <= 0 || h <= 0) return
                                        if (!surfaceAttached) {
                                            surfaceAttached = true
                                            vm.attachDesktopSurface(instId, holder.surface, 1280, 720, w, h, testPattern = false)
                                        } else {
                                            vm.updateDesktopSurfaceSize(w, h)
                                        }
                                    }
                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                        surfaceAttached = false
                                        vm.detachDesktopSurface()
                                    }
                                })
                                var lastX = 0f
                                var lastY = 0f
                                setOnTouchListener { v, ev ->
                                    v.requestFocus()
                                    val ds = vm.desktopState.value
                                    val vw = v.width.coerceAtLeast(1)
                                    val vh = v.height.coerceAtLeast(1)
                                    when (ev.actionMasked) {
                                        MotionEvent.ACTION_DOWN -> {
                                            lastX = ev.x; lastY = ev.y
                                            if (!ds.touchpadMode) {
                                                vm.sendPointerAbsolute((ev.x * ds.desktopWidth / vw).toInt(), (ev.y * ds.desktopHeight / vh).toInt())
                                                vm.sendPointerButton(1, true)
                                            }
                                        }
                                        MotionEvent.ACTION_MOVE -> {
                                            if (ds.touchpadMode) {
                                                vm.sendPointerRelative(ev.x - lastX, ev.y - lastY)
                                                lastX = ev.x; lastY = ev.y
                                            } else {
                                                vm.sendPointerAbsolute((ev.x * ds.desktopWidth / vw).toInt(), (ev.y * ds.desktopHeight / vh).toInt())
                                            }
                                        }
                                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                            if (!ds.touchpadMode) vm.sendPointerButton(1, false)
                                            else if (ev.eventTime - ev.downTime < 180) vm.sendPointerClick(1)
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
                                    } else false
                                }
                            }
                        },
                    )
                }
            }
        }

        if (showImeInput) {
            Row(
                modifier = Modifier.fillMaxWidth(),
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
                    onClick = { vm.sendDesktopText(imeText + "\n"); imeText = "" },
                    enabled = desktop.desktopConnected,
                    colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                ) { Text(stringResource(R.string.workspace_send), fontWeight = FontWeight.Bold) }
            }
        }
    }
}
