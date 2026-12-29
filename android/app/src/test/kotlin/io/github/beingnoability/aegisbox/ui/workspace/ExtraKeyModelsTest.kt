package io.github.beingnoability.aegisbox.ui.workspace

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraKeyModelsTest {

    @Test
    fun allFourPresetsAndFnOverlaySatisfyLayoutBoundsAndContainCoreKeys() {
        val presets = listOf(
            ExtraKeyDefaults.PRESET_COMPACT_1ROW to 1,
            ExtraKeyDefaults.PRESET_DEV_2ROW to 2,
            ExtraKeyDefaults.PRESET_DESKTOP_2ROW to 2,
            ExtraKeyDefaults.PRESET_FULL_3ROW to 3,
        )
        for ((layout, expectedRows) in presets) {
            assertEquals(expectedRows, layout.rows.size)
            assertTrue(layout.rows.size in ExtraKeyDefaults.MIN_ROWS..ExtraKeyDefaults.MAX_ROWS)
            for (row in layout.rows) {
                assertTrue(row.size in ExtraKeyDefaults.MIN_KEYS_PER_ROW..ExtraKeyDefaults.MAX_KEYS_PER_ROW)
            }
        }

        // Desktop 2-row preset includes SUPER, SHIFT, CTRL, ALT, PASTE, KEYBOARD, FN
        val desktopKeys = ExtraKeyDefaults.PRESET_DESKTOP_2ROW.rows.flatten().map { it.primary }.toSet()
        assertTrue(
            desktopKeys.containsAll(
                listOf(
                    ExtraKeyId.ESC,
                    ExtraKeyId.SUPER,
                    ExtraKeyId.SHIFT,
                    ExtraKeyId.CTRL,
                    ExtraKeyId.ALT,
                    ExtraKeyId.PASTE,
                    ExtraKeyId.KEYBOARD,
                    ExtraKeyId.FN,
                ),
            ),
        )

        // FN overlay exposes all F1..F12 + ALT_F4 + ALT_TAB + FN
        val fnKeys = ExtraKeyDefaults.FN_OVERLAY_ROWS.flatten().map { it.primary }.toSet()
        val expectedFKeys = listOf(
            ExtraKeyId.F1, ExtraKeyId.F2, ExtraKeyId.F3, ExtraKeyId.F4,
            ExtraKeyId.F5, ExtraKeyId.F6, ExtraKeyId.F7, ExtraKeyId.F8,
            ExtraKeyId.F9, ExtraKeyId.F10, ExtraKeyId.F11, ExtraKeyId.F12,
            ExtraKeyId.ALT_F4, ExtraKeyId.ALT_TAB, ExtraKeyId.FN,
        )
        assertTrue(fnKeys.containsAll(expectedFKeys))
        assertEquals(ExtraKeyPreset.DESKTOP_2ROW, ExtraKeyPreset.fromId("desktop_2row"))
        assertNull(ExtraKeyPreset.fromId("nonexistent"))
    }

    @Test
    fun threeStateModifierLatchLockAndConsumeBehaviorIsExact() {
        var mods = ExtraKeyModifiers()
        assertFalse(mods.hasAny)

        // Single tap: OFF -> LATCHED -> OFF
        mods = mods.tapModifier(ExtraKeyId.CTRL)
        assertEquals(ModifierLatchState.LATCHED, mods.ctrl)
        assertTrue(mods.hasAny)
        assertEquals(ModifierLatchState.OFF, mods.tapModifier(ExtraKeyId.CTRL).ctrl)

        // Double tap lock: sets LOCKED; consumeLatched preserves LOCKED while clearing LATCHED
        mods = mods.lockModifier(ExtraKeyId.SHIFT).tapModifier(ExtraKeyId.ALT)
        assertEquals(ModifierLatchState.LATCHED, mods.ctrl)
        assertEquals(ModifierLatchState.LATCHED, mods.alt)
        assertEquals(ModifierLatchState.LOCKED, mods.shift)

        val afterConsume = mods.consumeLatched()
        assertEquals(ModifierLatchState.OFF, afterConsume.ctrl)
        assertEquals(ModifierLatchState.OFF, afterConsume.alt)
        assertEquals(ModifierLatchState.LOCKED, afterConsume.shift)

        // Tapping a LOCKED modifier unlocks to OFF; clearAll resets everything
        assertEquals(ModifierLatchState.OFF, afterConsume.tapModifier(ExtraKeyId.SHIFT).shift)
        assertEquals(ExtraKeyModifiers(), mods.clearAll())
    }

    @Test
    fun jsonExportAndImportRoundtripAndStrictValidationRejectsInvalidPayloads() {
        for (preset in ExtraKeyPreset.entries) {
            val exported = exportExtraKeyLayoutJson(preset.config)
            val parsed = parseExtraKeyLayoutJson(exported)
            assertTrue("Preset ${preset.id} failed roundtrip: ${parsed.exceptionOrNull()}", parsed.isSuccess)
            assertEquals(preset.config, parsed.getOrThrow())
        }

        // Reject > 16_384 bytes
        val hugePayload = " ".repeat(ExtraKeyDefaults.MAX_EXTRA_KEYS_JSON_BYTES + 10)
        assertTrue(parseExtraKeyLayoutJson(hugePayload).isFailure)

        // Reject 0 rows and 4 rows
        assertTrue(parseExtraKeyLayoutJson("""{"rows": []}""").isFailure)
        val fourRows = """{"rows": [[{"primary":"ESC"}],[{"primary":"TAB"}],[{"primary":"UP"}],[{"primary":"DOWN"}]]}"""
        assertTrue(parseExtraKeyLayoutJson(fourRows).isFailure)

        // Reject empty row and >12 keys per row
        assertTrue(parseExtraKeyLayoutJson("""{"rows": [[]]}""").isFailure)
        val thirteenKeys = (1..13).joinToString(",") { """{"primary":"ESC"}""" }
        assertTrue(parseExtraKeyLayoutJson("""{"rows": [[$thirteenKeys]]}""").isFailure)

        // Reject unknown key id and unknown JSON field
        assertTrue(parseExtraKeyLayoutJson("""{"rows": [[{"primary":"LAUNCH_NUKES"}]]}""").isFailure)
        assertTrue(parseExtraKeyLayoutJson("""{"rows": [[{"primary":"ESC","evil":true}]]}""").isFailure)
    }

    @Test
    fun terminalVt100XtermEncodingsCoverFunctionKeysModifiersAndMacros() {
        // F1..F12 exact standard sequences
        assertArrayEquals("\u001BOP".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F1))
        assertArrayEquals("\u001BOQ".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F2))
        assertArrayEquals("\u001BOR".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F3))
        assertArrayEquals("\u001BOS".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F4))
        assertArrayEquals("\u001B[15~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F5))
        assertArrayEquals("\u001B[17~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F6))
        assertArrayEquals("\u001B[18~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F7))
        assertArrayEquals("\u001B[19~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F8))
        assertArrayEquals("\u001B[20~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F9))
        assertArrayEquals("\u001B[21~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F10))
        assertArrayEquals("\u001B[23~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F11))
        assertArrayEquals("\u001B[24~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F12))

        // Modified F-keys & arrows & Shift+Tab
        val ctrl = ExtraKeyModifiers(ctrl = ModifierLatchState.LATCHED)
        val alt = ExtraKeyModifiers(alt = ModifierLatchState.LATCHED)
        val shift = ExtraKeyModifiers(shift = ModifierLatchState.LOCKED)
        val ctrlAlt = ExtraKeyModifiers(ctrl = ModifierLatchState.LATCHED, alt = ModifierLatchState.LATCHED)

        assertArrayEquals("\u001B[1;5P".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F1, ctrl))
        assertArrayEquals("\u001B[24;3~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.F12, alt))
        assertArrayEquals("\u001B[1;7A".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.UP, ctrlAlt))
        assertArrayEquals("\u001B[Z".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.TAB, shift))
        assertArrayEquals("\u001B[3~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.DEL))
        assertArrayEquals("\u001B[2~".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.INS))
        assertArrayEquals(byteArrayOf(0x03), encodeTerminalExtraKey(ExtraKeyId.CTRL_C))
        assertArrayEquals(byteArrayOf(0x04), encodeTerminalExtraKey(ExtraKeyId.CTRL_D))
        assertArrayEquals("\\".toByteArray(), encodeTerminalExtraKey(ExtraKeyId.BACKSLASH))

        // UI-only keys return null
        assertNull(encodeTerminalExtraKey(ExtraKeyId.PASTE))
        assertNull(encodeTerminalExtraKey(ExtraKeyId.KEYBOARD))
        assertNull(encodeTerminalExtraKey(ExtraKeyId.FN))
        assertNull(encodeTerminalExtraKey(ExtraKeyId.CTRL))

        // encodeTerminalInputBytes preserves LOCKED while consuming LATCHED
        val mixedMods = ExtraKeyModifiers(ctrl = ModifierLatchState.LOCKED, alt = ModifierLatchState.LATCHED)
        val (outBytes, nextMods) = encodeTerminalInputBytes("c".toByteArray(), mixedMods)
        assertArrayEquals(byteArrayOf(0x1B, 0x03), outBytes)
        assertEquals(ModifierLatchState.LOCKED, nextMods.ctrl)
        assertEquals(ModifierLatchState.OFF, nextMods.alt)
    }

    @Test
    fun desktopX11ChordNormalizesUppercaseUnderShiftAndEncodesMacrosAndFunctionKeys() {
        // Uppercase A..Z under explicit SHIFT normalizes to lowercase to prevent presenter_x11.cpp need_shift conflict
        val shiftA = resolveDesktopX11KeySymChord('A'.code, ExtraKeyModifiers(shift = ModifierLatchState.LATCHED))
        assertEquals(DesktopX11Chord(listOf(0xFFE1), 'a'.code), shiftA)

        val ctrlShiftZ = resolveDesktopX11KeySymChord(
            'Z'.code,
            ExtraKeyModifiers(ctrl = ModifierLatchState.LATCHED, shift = ModifierLatchState.LOCKED),
        )
        assertEquals(DesktopX11Chord(listOf(0xFFE3, 0xFFE1), 'z'.code), ctrlShiftZ)

        // Without SHIFT, uppercase stays untouched
        val plainA = resolveDesktopX11KeySymChord('A'.code, ExtraKeyModifiers())
        assertEquals(DesktopX11Chord(emptyList(), 'A'.code), plainA)

        // Macros: ALT_F4, ALT_TAB (+ Shift), CTRL_C, CTRL_D
        assertEquals(DesktopX11Chord(listOf(0xFFE9), 0xFFC1), resolveDesktopX11Chord(ExtraKeyId.ALT_F4))
        assertEquals(DesktopX11Chord(listOf(0xFFE9), 0xFF09), resolveDesktopX11Chord(ExtraKeyId.ALT_TAB))
        assertEquals(
            DesktopX11Chord(listOf(0xFFE9, 0xFFE1), 0xFF09),
            resolveDesktopX11Chord(ExtraKeyId.ALT_TAB, ExtraKeyModifiers(shift = ModifierLatchState.LATCHED)),
        )
        assertEquals(DesktopX11Chord(listOf(0xFFE3), 'c'.code), resolveDesktopX11Chord(ExtraKeyId.CTRL_C))
        assertEquals(DesktopX11Chord(listOf(0xFFE3), 'd'.code), resolveDesktopX11Chord(ExtraKeyId.CTRL_D))

        // F1..F12 + SUPER modifier
        val superMod = ExtraKeyModifiers(superKey = ModifierLatchState.LATCHED)
        assertEquals(DesktopX11Chord(listOf(0xFFEB), 0xFFBE), resolveDesktopX11Chord(ExtraKeyId.F1, superMod))
        assertEquals(DesktopX11Chord(listOf(0xFFEB), 0xFFC9), resolveDesktopX11Chord(ExtraKeyId.F12, superMod))

        // UI-only keys return null
        assertNull(resolveDesktopX11Chord(ExtraKeyId.PASTE))
        assertNull(resolveDesktopX11Chord(ExtraKeyId.KEYBOARD))
        assertNull(resolveDesktopX11Chord(ExtraKeyId.FN))
        assertNull(resolveDesktopX11Chord(ExtraKeyId.SUPER))
    }
}
