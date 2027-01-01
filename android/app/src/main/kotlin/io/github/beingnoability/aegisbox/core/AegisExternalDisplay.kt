package io.github.beingnoability.aegisbox.core

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ExternalMonitorInfo(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshHz: Float,
)

/**
 * Full-screen Android Presentation for USB-C DisplayPort Alt Mode external monitors
 * (e.g. RedMagic 8S Pro 2K/4K DP Alt Mode). Hosts the zero-copy ASurfaceControl SurfaceView
 * directly on the external display while the phone screen acts as a precision trackpad.
 */
class AegisExternalPresentation(
    context: Context,
    display: Display,
    private val onSurfaceReady: (Surface, Int, Int) -> Unit,
    private val onSurfaceSizeChanged: (Int, Int) -> Unit,
    private val onSurfaceDestroyed: () -> Unit,
) : Presentation(context, display) {

    private var surfaceAttached = false
    private var lastWidth = 0
    private var lastHeight = 0
    @Volatile private var surfaceView: SurfaceView? = null
    @Volatile private var hideSystemCursor: Boolean = false

    fun setHideSystemCursor(hide: Boolean) {
        if (hideSystemCursor == hide) return
        hideSystemCursor = hide
        val sv = surfaceView ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyCursorIcon(sv, hide)
        } else {
            sv.post { applyCursorIcon(sv, hideSystemCursor) }
        }
    }

    private fun applyCursorIcon(sv: SurfaceView, hide: Boolean) {
        sv.pointerIcon = if (hide) PointerIcon.getSystemIcon(sv.context, PointerIcon.TYPE_NULL) else null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        val sv = SurfaceView(context)
        surfaceView = sv
        applyCursorIcon(sv, hideSystemCursor)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                // Wait for the authoritative surfaceChanged(width, height) callback so we attach ONCE!
                surfaceAttached = false
                lastWidth = 0
                lastHeight = 0
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (width <= 0 || height <= 0) return
                if (!surfaceAttached) {
                    surfaceAttached = true
                    lastWidth = width
                    lastHeight = height
                    onSurfaceReady(holder.surface, width, height)
                } else if (width != lastWidth || height != lastHeight) {
                    lastWidth = width
                    lastHeight = height
                    onSurfaceSizeChanged(width, height)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceAttached = false
                lastWidth = 0
                lastHeight = 0
                onSurfaceDestroyed()
            }
        })
        container.addView(
            sv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        )
        setContentView(container)
    }
}

class ExternalDisplayManager(private val context: Context) {
    private val dm = context.getSystemService(DisplayManager::class.java)
    private val _monitors = MutableStateFlow<List<ExternalMonitorInfo>>(emptyList())
    val monitors: StateFlow<List<ExternalMonitorInfo>> = _monitors.asStateFlow()

    @Volatile private var activePresentation: AegisExternalPresentation? = null
    @Volatile private var hideSystemCursor: Boolean = false

    fun setHideSystemCursor(hide: Boolean) {
        if (hideSystemCursor == hide) return
        hideSystemCursor = hide
        activePresentation?.setHideSystemCursor(hide)
    }

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) {
            if (activePresentation?.display?.displayId == displayId) {
                dismiss()
            }
            refresh()
        }

        override fun onDisplayChanged(displayId: Int) = refresh()
    }

    fun startWatching() {
        refresh()
        dm?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
    }

    fun stopWatching() {
        runCatching { dm?.unregisterDisplayListener(listener) }
        dismiss()
    }

    fun refresh() {
        val list = dm?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            ?.map { d ->
                val mode = d.mode
                ExternalMonitorInfo(
                    displayId = d.displayId,
                    name = d.name ?: "External Display #${d.displayId}",
                    width = mode?.physicalWidth ?: 1920,
                    height = mode?.physicalHeight ?: 1080,
                    refreshHz = mode?.refreshRate ?: 60f,
                )
            } ?: emptyList()
        _monitors.value = list
    }

    fun showOnDisplay(
        activityContext: Context,
        displayId: Int,
        onSurfaceReady: (Surface, Int, Int) -> Unit,
        onSurfaceSizeChanged: (Int, Int) -> Unit,
        onSurfaceDestroyed: () -> Unit,
    ): Boolean {
        dismiss()
        val display = dm?.getDisplay(displayId) ?: return false
        val pres = AegisExternalPresentation(
            activityContext,
            display,
            onSurfaceReady,
            onSurfaceSizeChanged,
            onSurfaceDestroyed,
        )
        pres.setHideSystemCursor(hideSystemCursor)
        pres.show()
        activePresentation = pres
        return true
    }

    fun dismiss() {
        runCatching { activePresentation?.dismiss() }
        activePresentation = null
    }
}
