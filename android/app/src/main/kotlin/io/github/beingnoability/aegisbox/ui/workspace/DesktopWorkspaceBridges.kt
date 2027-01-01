package io.github.beingnoability.aegisbox.ui.workspace

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.PersistableBundle
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import io.github.beingnoability.aegisbox.ui.AegisViewModel
import io.github.beingnoability.aegisbox.ui.UiText
import io.github.beingnoability.aegisbox.ui.linux.ExchangeExportPickerDialog
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.atomic.AtomicBoolean

private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
private const val MIME_TEXT_URI_LIST = "text/uri-list"
private const val REMOTE_CLIP_LABEL = "AegisBox Linux Clipboard"

internal data class AndroidClipMetadata(
    val timestampMs: Long,
    val isSensitive: Boolean,
    val isText: Boolean,
    val isAegisOrigin: Boolean,
)

internal fun inspectClipDescription(desc: ClipDescription): AndroidClipMetadata {
    val extras = desc.extras
    @Suppress("DEPRECATION")
    val isSensitive = extras?.let {
        it.getBoolean(EXTRA_IS_SENSITIVE, false) || (it.get(EXTRA_IS_SENSITIVE) as? Int) == 1
    } == true
    val isAegisOrigin = extras?.getBoolean(NativeDisplayBridge.CLIPBOARD_ORIGIN_EXTRA, false) == true
    val isText = (
        desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
        ) && !desc.hasMimeType(MIME_TEXT_URI_LIST)
    return AndroidClipMetadata(desc.timestamp, isSensitive, isText, isAegisOrigin)
}

private fun inspectCurrentClipboard(
    context: Context,
    onInspect: (Long, Boolean, Boolean, Boolean, () -> String?) -> Unit,
) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    val desc = runCatching { cm.primaryClipDescription }.getOrNull() ?: return
    val meta = inspectClipDescription(desc)
    onInspect(meta.timestampMs, meta.isSensitive, meta.isText, meta.isAegisOrigin) {
        runCatching {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull()
    }
}

/**
 * Foreground-gated Android <-> Linux clipboard bridge. Reads only [ClipDescription] metadata
 * until the caller invokes the lazy `readText` lambda, and stamps remote writes with
 * [NativeDisplayBridge.CLIPBOARD_ORIGIN_EXTRA] plus a re-entrancy guard.
 */
@Composable
internal fun DesktopClipboardSyncEffect(
    desktopVisible: Boolean,
    syncEnabled: Boolean,
    remoteClipEvents: Flow<String>,
    onActiveFocusChanged: (Boolean) -> Unit,
    onAndroidClipInspect: (
        timestampMs: Long,
        isSensitive: Boolean,
        isText: Boolean,
        isAegisOrigin: Boolean,
        readText: () -> String?,
    ) -> Unit,
    onAndroidClipWritten: (timestampMs: Long) -> Unit,
    resyncEpoch: Long = 0L,
) {
    val context = LocalContext.current
    val activeSync = desktopVisible && LocalWindowInfo.current.isWindowFocused && syncEnabled

    val currentActiveSync by rememberUpdatedState(activeSync)
    val currentOnFocusChanged by rememberUpdatedState(onActiveFocusChanged)
    val currentOnInspect by rememberUpdatedState(onAndroidClipInspect)
    val currentOnWritten by rememberUpdatedState(onAndroidClipWritten)
    val writingFromRemote = remember { AtomicBoolean(false) }

    LaunchedEffect(activeSync, resyncEpoch) {
        currentOnFocusChanged(activeSync)
        if (activeSync) inspectCurrentClipboard(context, currentOnInspect)
    }

    DisposableEffect(activeSync, context) {
        val cm = if (activeSync) context.getSystemService(ClipboardManager::class.java) else null
        if (cm == null) {
            onDispose {}
        } else {
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                if (!writingFromRemote.get()) inspectCurrentClipboard(context, currentOnInspect)
            }
            runCatching { cm.addPrimaryClipChangedListener(listener) }
            onDispose { runCatching { cm.removePrimaryClipChangedListener(listener) } }
        }
    }

    DisposableEffect(Unit) {
        onDispose { currentOnFocusChanged(false) }
    }

    LaunchedEffect(remoteClipEvents, context) {
        remoteClipEvents.collect { remoteText ->
            if (!currentActiveSync) return@collect
            val cm = context.getSystemService(ClipboardManager::class.java) ?: return@collect
            val clip = ClipData.newPlainText(REMOTE_CLIP_LABEL, remoteText).apply {
                description.extras = PersistableBundle().apply {
                    putBoolean(NativeDisplayBridge.CLIPBOARD_ORIGIN_EXTRA, true)
                }
            }
            var writtenTs: Long? = null
            writingFromRemote.set(true)
            try {
                runCatching {
                    cm.setPrimaryClip(clip)
                    writtenTs = cm.primaryClipDescription?.timestamp ?: 0L
                }
            } finally {
                writingFromRemote.set(false)
            }
            writtenTs?.let { currentOnWritten(it) }
        }
    }
}

@Immutable
internal data class DesktopExchangeActions(
    val onSendFile: (instId: Int) -> Unit,
    val onExportFile: (instId: Int) -> Unit,
)

/**
 * Hosts fullscreen-safe SAF pickers and reuses [ExchangeExportPickerDialog] for the desktop HUD.
 * Pending target state survives rotation and SAF handoffs via [rememberSaveable].
 */
@Composable
internal fun DesktopExchangeBridgeHost(
    exchangeFilesByInstance: Map<Int, List<ExchangeFileEntry>>,
    exchangeFilesLoadingInstanceId: Int?,
    exchangeFilesErrorByInstance: Map<Int, UiText>,
    onListExchangeFiles: (instId: Int) -> Unit,
    onSendFile: (instId: Int, uri: Uri) -> Unit,
    onExportFile: (instId: Int, filename: String, uri: Uri) -> Unit,
    content: @Composable (DesktopExchangeActions) -> Unit,
) {
    var pendingExchangeInstId by rememberSaveable { mutableStateOf<Int?>(null) }
    var pendingExportFilename by rememberSaveable { mutableStateOf<String?>(null) }
    var showExportDialog by rememberSaveable { mutableStateOf(false) }

    val currentOnList by rememberUpdatedState(onListExchangeFiles)
    val currentOnSend by rememberUpdatedState(onSendFile)
    val currentOnExport by rememberUpdatedState(onExportFile)

    val openDocumentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val instId = pendingExchangeInstId
        pendingExchangeInstId = null
        if (uri != null && instId != null) currentOnSend(instId, uri)
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val instId = pendingExchangeInstId
        val filename = pendingExportFilename
        pendingExchangeInstId = null
        pendingExportFilename = null
        if (uri != null && instId != null && !filename.isNullOrBlank()) currentOnExport(instId, filename, uri)
    }

    val actions = remember(openDocumentLauncher) {
        DesktopExchangeActions(
            onSendFile = { instId ->
                pendingExchangeInstId = instId
                pendingExportFilename = null
                showExportDialog = false
                runCatching { openDocumentLauncher.launch(arrayOf("*/*")) }
                    .onFailure { pendingExchangeInstId = null }
            },
            onExportFile = { instId ->
                pendingExchangeInstId = instId
                pendingExportFilename = null
                showExportDialog = true
                currentOnList(instId)
            },
        )
    }

    val dialogInstId = pendingExchangeInstId
    if (showExportDialog && dialogInstId != null) {
        ExchangeExportPickerDialog(
            files = exchangeFilesByInstance[dialogInstId].orEmpty(),
            loading = exchangeFilesLoadingInstanceId == dialogInstId,
            error = exchangeFilesErrorByInstance[dialogInstId],
            onRefresh = { currentOnList(dialogInstId) },
            onSelectFile = { entry ->
                pendingExportFilename = entry.name
                showExportDialog = false
                runCatching { createDocumentLauncher.launch(entry.name) }
                    .onFailure {
                        pendingExportFilename = null
                        pendingExchangeInstId = null
                    }
            },
            onDismiss = {
                showExportDialog = false
                pendingExchangeInstId = null
            },
        )
    }

    content(actions)
}

/**
 * Builds the [AegisDesktopSurfaceView.Callbacks] bridge connecting surface lifecycle, pointer,
 * keyboard, native XI2 multi-touch, smooth scroll, and stylus callbacks to [AegisViewModel].
 */
internal fun createDesktopSurfaceCallbacks(
    ctx: Context,
    surfaceView: AegisDesktopSurfaceView,
    instId: Int,
    vm: AegisViewModel,
    latestCutoutSafeArea: () -> Boolean,
    latestFullscreen: () -> Boolean,
    latestCanvas: () -> DesktopCanvasOrientation,
    latestFullscreenOrientation: () -> DesktopOrientationMode,
    onSummonHudAction: () -> Unit,
    onLongPressFeedbackAction: (Float, Float) -> Unit,
    modifiersProvider: () -> ExtraKeyModifiers,
    consumeLatchedModifiersAction: () -> Unit,
): AegisDesktopSurfaceView.Callbacks {
    var pendingAttach: Runnable? = null
    var pendingTarget: Triple<Surface, Int, Int>? = null
    fun cancelPendingAttach() {
        pendingAttach?.let(surfaceView::removeCallbacks)
        pendingAttach = null; pendingTarget = null
    }
    return object : AegisDesktopSurfaceView.Callbacks {
        override fun onSurfaceReady(surface: Surface, width: Int, height: Int) {
            cancelPendingAttach()
            val (refL, refS) = resolveReferenceDisplayBounds(ctx, latestCutoutSafeArea())
            vm.updateReferenceDisplayBounds(refL, refS)
            if (shouldDeferSurfaceAttach(width, height, latestFullscreen(), latestCanvas(), latestFullscreenOrientation())) {
                pendingTarget = Triple(surface, width, height)
                val task = Runnable {
                    val target = pendingTarget; pendingAttach = null; pendingTarget = null
                    if (target != null && target.first.isValid) {
                        val (tRefL, tRefS) = resolveReferenceDisplayBounds(ctx, latestCutoutSafeArea())
                        vm.updateReferenceDisplayBounds(tRefL, tRefS)
                        vm.attachDesktopSurfaceAdaptive(instId, target.first, target.second, target.third)
                    }
                }
                pendingAttach = task
                surfaceView.postDelayed(task, 250L)
            } else {
                vm.attachDesktopSurfaceAdaptive(instId, surface, width, height)
            }
        }

        override fun onSurfaceResized(width: Int, height: Int, imeVisible: Boolean) {
            val (refL, refS) = resolveReferenceDisplayBounds(ctx, latestCutoutSafeArea())
            vm.updateReferenceDisplayBounds(refL, refS)
            if (pendingAttach != null) {
                val s = surfaceView.holder.surface
                if (shouldDeferSurfaceAttach(width, height, latestFullscreen(), latestCanvas(), latestFullscreenOrientation())) {
                    pendingTarget = Triple(s, width, height)
                } else {
                    cancelPendingAttach()
                    if (s.isValid) vm.attachDesktopSurfaceAdaptive(instId, s, width, height)
                }
            } else {
                vm.updateDesktopSurfaceSize(width, height, imeVisible)
            }
        }

        override fun onSurfaceDestroyed(surface: Surface) {
            cancelPendingAttach()
            vm.detachDesktopSurface(expectedSurface = surface)
        }

        override fun onGestureStrokeStart() = vm.resetPointerSubpixelRemainder()
        override fun onSummonHud() = onSummonHudAction()
        override fun onPointerAbsolute(x: Int, y: Int) = vm.sendPointerAbsolute(x, y)
        override fun onPointerMoveExact(dx: Float, dy: Float) = vm.sendPointerMoveExact(dx, dy)
        override fun onPointerButton(button: Int, pressed: Boolean) = vm.sendPointerButton(button, pressed)
        override fun onAtomicPointerClick(modifierKeySyms: List<Int>, button: Int) = vm.sendAtomicPointerClick(modifierKeySyms, button)
        override fun onAtomicScroll(modifierKeySyms: List<Int>, button: Int) = vm.sendAtomicScroll(modifierKeySyms, button)
        override fun onSmoothScroll(dx1000: Int, dy1000: Int) = vm.sendSmoothScroll(dx1000, dy1000)
        override fun onTouchEvent(touchId: Int, phase: Int, xFp16: Int, yFp16: Int) = vm.sendTouchEvent(touchId, phase, xFp16, yFp16)
        override fun onTouchCancelAll() = vm.sendTouchCancelAll()
        override fun onStylusEvent(flags: Int, pressure: Int, tiltX: Int, tiltY: Int, rotation: Int, xFp16: Int, yFp16: Int) =
            vm.sendStylusEvent(flags, pressure, tiltX, tiltY, rotation, xFp16, yFp16)
        override fun onAtomicChord(modifierKeySyms: List<Int>, mainKeySym: Int) = vm.sendAtomicChord(modifierKeySyms, mainKeySym)
        override fun onRawKeySym(keySym: Int, pressed: Boolean) = vm.sendX11KeySym(keySym, pressed)
        override fun onSendText(text: String) = vm.sendDesktopText(text)
        override fun onViewportChange(next: DesktopViewportState) = vm.updateDesktopViewport(next)
        override fun onLongPressFeedback(screenX: Float, screenY: Float) = onLongPressFeedbackAction(screenX, screenY)
        override fun getModifiers(): ExtraKeyModifiers = modifiersProvider()
        override fun onConsumeLatchedModifiers() = consumeLatchedModifiersAction()
        override fun getPointerPos(): Pair<Int, Int> = vm.desktopState.value.let { it.pointerX to it.pointerY }
    }
}
