package io.github.beingnoability.aegisbox.ui.workspace

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AegisDesktopSurfaceViewTest {

    private class RecordingCallbacks(
        var currentModifiers: ExtraKeyModifiers = ExtraKeyModifiers(),
    ) : AegisDesktopSurfaceView.Callbacks {
        val rawKeys = mutableListOf<Pair<Int, Boolean>>()
        val chords = mutableListOf<Pair<List<Int>, Int>>()
        val pointerButtons = mutableListOf<Pair<Int, Boolean>>()
        val sentTexts = mutableListOf<String>()
        var hudSummons = 0

        override fun onSurfaceReady(surface: Surface, width: Int, height: Int) {}
        override fun onSurfaceResized(width: Int, height: Int, imeVisible: Boolean) {}
        override fun onSurfaceDestroyed(surface: Surface) {}
        override fun onPointerAbsolute(x: Int, y: Int) {}
        override fun onPointerMoveExact(dx: Float, dy: Float) {}
        override fun onPointerButton(button: Int, pressed: Boolean) {
            pointerButtons += button to pressed
        }
        override fun onAtomicPointerClick(modifierKeySyms: List<Int>, button: Int) {}
        override fun onAtomicScroll(modifierKeySyms: List<Int>, button: Int) {}
        override fun onAtomicChord(modifierKeySyms: List<Int>, mainKeySym: Int) {
            chords += modifierKeySyms to mainKeySym
        }
        override fun onRawKeySym(keySym: Int, pressed: Boolean) {
            rawKeys += keySym to pressed
        }
        override fun onSendText(text: String) {
            sentTexts += text
        }
        override fun onViewportChange(next: DesktopViewportState) {}
        override fun onLongPressFeedback(screenX: Float, screenY: Float) {}
        override fun onSummonHud() { hudSummons++ }
        override fun getModifiers(): ExtraKeyModifiers = currentModifiers
        override fun onConsumeLatchedModifiers() {
            currentModifiers = currentModifiers.consumeLatched()
        }
        override fun getPointerPos(): Pair<Int, Int> = 0 to 0
    }

    private fun testKeySymResolver(event: KeyEvent): Int? = when (event.keyCode) {
        KeyEvent.KEYCODE_C -> if ((event.metaState and KeyEvent.META_SHIFT_ON) != 0) 'C'.code else 'c'.code
        KeyEvent.KEYCODE_A -> if ((event.metaState and KeyEvent.META_SHIFT_ON) != 0) 'A'.code else 'a'.code
        KeyEvent.KEYCODE_1 -> if ((event.metaState and KeyEvent.META_SHIFT_ON) != 0) '!'.code else '1'.code
        KeyEvent.KEYCODE_DEL -> 0xFF08
        else -> null
    }

    @Test
    fun hardwareKeyRepeatAfterLatchedModifierDoesNotStickRawKey() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val view = AegisDesktopSurfaceView(ctx, ::testKeySymResolver)
        val cb = RecordingCallbacks(currentModifiers = ExtraKeyModifiers(ctrl = ModifierLatchState.LATCHED))
        view.callbacks = cb

        val down0 = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0)
        val repeat1 = KeyEvent(0L, 450L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 1)
        val up = KeyEvent(0L, 500L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C, 0)

        assertTrue(view.onKeyDown(KeyEvent.KEYCODE_C, down0))
        assertTrue(view.onKeyDown(KeyEvent.KEYCODE_C, repeat1))
        assertTrue(view.onKeyUp(KeyEvent.KEYCODE_C, up))

        // Only one atomic Ctrl+C chord fired; zero leaked raw KeyPress/KeyRelease.
        assertEquals(1, cb.chords.size)
        assertEquals(listOf(0xFFE3), cb.chords[0].first)
        assertEquals('c'.code, cb.chords[0].second)
        assertTrue(cb.rawKeys.isEmpty())
        assertEquals(ModifierLatchState.OFF, cb.currentModifiers.ctrl)
    }

    @Test
    fun shiftReleasedFirstAndWindowFocusLossNeverLeaveKeysOrStylusStuck() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val view = AegisDesktopSurfaceView(ctx, ::testKeySymResolver)
        val cb = RecordingCallbacks()
        view.callbacks = cb

        // Press Shift+1 ('!'), then release without Shift meta -> must release original '!' keysym.
        val shiftedDown = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_1, 0, KeyEvent.META_SHIFT_ON)
        val unshiftedUp = KeyEvent(0L, 100L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_1, 0, 0)
        view.onKeyDown(KeyEvent.KEYCODE_1, shiftedDown)
        view.onKeyUp(KeyEvent.KEYCODE_1, unshiftedUp)
        assertEquals(listOf('!'.code to true, '!'.code to false), cb.rawKeys)

        // Hold 'a' without KeyUp, then lose window focus -> must auto-release 'a'.
        cb.rawKeys.clear()
        view.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(0L, 200L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0))
        view.onWindowFocusChanged(false)
        assertEquals(listOf('a'.code to true, 'a'.code to false), cb.rawKeys)

        // Stylus down with barrel button (Button 3), release barrel before pen lift -> must release Button 3.
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_STYLUS
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            x = 100f
            y = 100f
        })
        val stylusDown = MotionEvent.obtain(
            0L, 300L, MotionEvent.ACTION_DOWN, 1, props, coords,
            0, MotionEvent.BUTTON_STYLUS_PRIMARY, 1f, 1f, 0, 0,
            android.view.InputDevice.SOURCE_STYLUS, 0,
        )
        val stylusUpNoBarrel = MotionEvent.obtain(
            0L, 350L, MotionEvent.ACTION_UP, 1, props, coords,
            0, 0, 1f, 1f, 0, 0,
            android.view.InputDevice.SOURCE_STYLUS, 0,
        )
        view.onTouchEvent(stylusDown)
        view.onTouchEvent(stylusUpNoBarrel)
        stylusDown.recycle()
        stylusUpNoBarrel.recycle()
        assertEquals(listOf(3 to true, 3 to false), cb.pointerButtons)
    }

    @Test
    fun composingBackspaceDeletesLocallyWithoutLeakingX11Backspace() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val view = AegisDesktopSurfaceView(ctx, ::testKeySymResolver)
        val cb = RecordingCallbacks()
        view.callbacks = cb

        val ic = view.onCreateInputConnection(EditorInfo())
        ic.setComposingText("ni", 1)
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
        assertTrue(cb.rawKeys.isEmpty())
        assertTrue(cb.chords.isEmpty())

        ic.commitText("你", 1)
        assertEquals(listOf("你"), cb.sentTexts)
    }

    @Test
    fun surfaceViewDispatchesFourFingerSummonAndClearsKeepScreenOnOnDetach() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val view = AegisDesktopSurfaceView(ctx, ::testKeySymResolver)
        val cb = RecordingCallbacks()
        view.callbacks = cb

        fun makeEvent(action: Int, t: Long, vararg pts: Pair<Float, Float>): MotionEvent {
            val props = Array(pts.size) { i ->
                MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
            }
            val coords = Array(pts.size) { i ->
                MotionEvent.PointerCoords().apply { x = pts[i].first; y = pts[i].second }
            }
            return MotionEvent.obtain(0L, t, action, pts.size, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }

        val events = listOf(
            makeEvent(MotionEvent.ACTION_DOWN, 10L, 100f to 200f),
            makeEvent(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 20L, 100f to 200f, 200f to 200f),
            makeEvent(MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 30L, 100f to 200f, 200f to 200f, 300f to 200f),
            makeEvent(MotionEvent.ACTION_POINTER_DOWN or (3 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 40L, 100f to 200f, 200f to 200f, 300f to 200f, 400f to 200f),
            makeEvent(MotionEvent.ACTION_UP, 90L, 100f to 200f),
        )
        events.forEach { ev ->
            view.onTouchEvent(ev)
            ev.recycle()
        }
        assertEquals(1, cb.hudSummons)

        view.keepScreenOn = true
        assertTrue(view.keepScreenOn)
        val detach = android.view.View::class.java.getDeclaredMethod("onDetachedFromWindow").apply { isAccessible = true }
        detach.invoke(view)
        assertFalse("keepScreenOn must reset to false on detach", view.keepScreenOn)
    }
}
