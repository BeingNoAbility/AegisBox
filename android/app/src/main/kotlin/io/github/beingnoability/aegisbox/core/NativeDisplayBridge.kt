package io.github.beingnoability.aegisbox.core

import android.view.KeyEvent
import android.view.Surface
import androidx.annotation.Keep

@Keep
interface DisplaySessionCallback {
    @Keep
    fun onGpuStatus(trackId: Int, hasDmabuf: Boolean, gpuName: String)
    @Keep
    fun onFrameStats(fps: Int, totalFrames: Int)
    @Keep
    fun onError(message: String)
    @Keep
    fun onRemoteClipboardChanged(utf8Bytes: ByteArray) {}
    @Keep
    fun onRemoteCursorPos(x: Int, y: Int) {}
    @Keep
    fun onExternalInputReleased(reason: Int) {}
}

object NativeDisplayBridge {
    const val MAX_CLIPBOARD_BYTES: Int = 256 * 1024
    const val CLIPBOARD_ORIGIN_EXTRA: String = "io.github.beingnoability.aegisbox.CLIP_ORIGIN"
    const val TOUCH_PHASE_BEGIN: Int = 0
    const val TOUCH_PHASE_UPDATE: Int = 1
    const val TOUCH_PHASE_END: Int = 2
    const val TOUCH_PHASE_CANCEL_ALL: Int = 3
    const val STYLUS_FLAG_IN_RANGE: Int = 0x01
    const val STYLUS_FLAG_ERASER: Int = 0x02
    const val STYLUS_FLAG_TIP: Int = 0x04
    const val STYLUS_FLAG_BTN1: Int = 0x08
    const val STYLUS_FLAG_BTN2: Int = 0x10
    const val EVDEV_RELEASE_APP: Int = 0
    const val EVDEV_RELEASE_HOTKEY: Int = 1
    const val EVDEV_RELEASE_UNPLUG: Int = 2

    init {
        System.loadLibrary("aegis_ipc")
    }

    @JvmStatic
    external fun nativeCreateSession(
        surface: Surface,
        sockPath: String,
        token: String,
        width: Int,
        height: Int,
        viewWidth: Int,
        viewHeight: Int,
        allowCpuFallback: Boolean,
        callback: DisplaySessionCallback,
    ): Long

    @JvmStatic
    external fun nativeUpdateSurfaceSize(handle: Long, viewWidth: Int, viewHeight: Int)

    @JvmStatic
    external fun nativeUpdateViewport(
        handle: Long,
        cropL: Int,
        cropT: Int,
        cropR: Int,
        cropB: Int,
        scaleX: Float,
        scaleY: Float,
        posX: Int,
        posY: Int,
    )

    @JvmStatic
    external fun nativeSendPointerMove(handle: Long, x: Int, y: Int)

    @JvmStatic
    external fun nativeSendPointerButton(handle: Long, button: Int, pressed: Boolean)

    @JvmStatic
    external fun nativeSendKeyEvent(handle: Long, code: Int, pressed: Boolean, isKeysym: Boolean)

    @JvmStatic
    external fun nativeSendSmoothScroll(handle: Long, dx1000: Int, dy1000: Int)

    @JvmStatic
    external fun nativeSendTouchEvent(handle: Long, touchId: Int, phase: Int, xFp16: Int, yFp16: Int)

    @JvmStatic
    external fun nativeSendStylusEvent(
        handle: Long,
        flags: Int,
        pressure: Int,
        tiltX: Int,
        tiltY: Int,
        rotation: Int,
        xFp16: Int,
        yFp16: Int,
    )

    @JvmStatic
    private external fun nativeSetClipboard(handle: Long, utf8Bytes: ByteArray): Boolean

    @JvmStatic
    private external fun nativeSetClipboardSyncEnabled(handle: Long, enabled: Boolean): Boolean

    @JvmStatic
    external fun nativeDestroySession(handle: Long)

    /**
     * Safely sync UTF-8 text to the X11 desktop clipboard (`CLIPBOARD` + `PRIMARY`) over
     * the privileged presenter socket. Enforces a 256 KiB cap and returns `false` if detached.
     */
    fun setClipboardText(handle: Long, text: String): Boolean {
        if (handle == 0L) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_CLIPBOARD_BYTES) return false
        return runCatching { nativeSetClipboard(handle, bytes) }.getOrDefault(false)
    }

    /**
     * Toggle live Linux `CLIPBOARD` -> Android plain-text sync in `aegis-presenter`.
     * Presenter starts with sync disabled (`false`) on every connect/reconnect.
     */
    fun setClipboardSyncEnabled(handle: Long, enabled: Boolean): Boolean {
        if (handle == 0L) return false
        return runCatching { nativeSetClipboardSyncEnabled(handle, enabled) }.getOrDefault(false)
    }

    /** Map Android KeyCodes & Unicode chars (including CJK / non-ASCII via 0x01000000 | codepoint) to X11 KeySyms. */
    fun androidKeyToX11KeySym(event: KeyEvent): Int? {
        return when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0xFF0D
            KeyEvent.KEYCODE_DEL -> 0xFF08
            KeyEvent.KEYCODE_FORWARD_DEL -> 0xFFFF
            KeyEvent.KEYCODE_INSERT -> 0xFF63
            KeyEvent.KEYCODE_TAB -> 0xFF09
            KeyEvent.KEYCODE_ESCAPE -> 0xFF1B
            KeyEvent.KEYCODE_DPAD_LEFT -> 0xFF51
            KeyEvent.KEYCODE_DPAD_UP -> 0xFF52
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0xFF53
            KeyEvent.KEYCODE_DPAD_DOWN -> 0xFF54
            KeyEvent.KEYCODE_MOVE_HOME -> 0xFF50
            KeyEvent.KEYCODE_MOVE_END -> 0xFF57
            KeyEvent.KEYCODE_PAGE_UP -> 0xFF55
            KeyEvent.KEYCODE_PAGE_DOWN -> 0xFF56
            KeyEvent.KEYCODE_CTRL_LEFT -> 0xFFE3
            KeyEvent.KEYCODE_CTRL_RIGHT -> 0xFFE4
            KeyEvent.KEYCODE_ALT_LEFT -> 0xFFE9
            KeyEvent.KEYCODE_ALT_RIGHT -> 0xFFEA
            KeyEvent.KEYCODE_SHIFT_LEFT -> 0xFFE1
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xFFE2
            KeyEvent.KEYCODE_META_LEFT -> 0xFFEB
            KeyEvent.KEYCODE_META_RIGHT -> 0xFFEC
            KeyEvent.KEYCODE_F1 -> 0xFFBE
            KeyEvent.KEYCODE_F2 -> 0xFFBF
            KeyEvent.KEYCODE_F3 -> 0xFFC0
            KeyEvent.KEYCODE_F4 -> 0xFFC1
            KeyEvent.KEYCODE_F5 -> 0xFFC2
            KeyEvent.KEYCODE_F6 -> 0xFFC3
            KeyEvent.KEYCODE_F7 -> 0xFFC4
            KeyEvent.KEYCODE_F8 -> 0xFFC5
            KeyEvent.KEYCODE_F9 -> 0xFFC6
            KeyEvent.KEYCODE_F10 -> 0xFFC7
            KeyEvent.KEYCODE_F11 -> 0xFFC8
            KeyEvent.KEYCODE_F12 -> 0xFFC9
            else -> {
                val u = event.unicodeChar
                when {
                    u in 0x20..0x7E -> u
                    u >= 0x100 && u <= 0x10FFFF -> 0x01000000 or u
                    else -> null
                }
            }
        }
    }

    /** Convert any Unicode codepoint (ASCII + CJK / IME) to standard X11 KeySym. */
    fun codePointToX11KeySym(cp: Int): Int? = when {
        cp == '\n'.code -> 0xFF0D
        cp == '\t'.code -> 0xFF09
        cp in 0x20..0x7E -> cp
        cp in 0xA0..0xFF -> cp // Latin-1 direct X11 KeySyms
        cp in 0x100..0x10FFFF -> 0x01000000 or cp
        else -> null
    }
}

object NativeAudioBridge {
    init {
        System.loadLibrary("aegis_ipc")
    }

    @JvmStatic
    external fun nativeStartServer(sockPath: String, token: String): Long

    @JvmStatic
    external fun nativeBytesPlayed(handle: Long): Long

    @JvmStatic
    external fun nativeStopServer(handle: Long)
}
