package io.github.beingnoability.aegisbox.ui.workspace

private fun xtermModifierParam(mods: ExtraKeyModifiers): Int? {
    val param = 1 +
        (if (mods.shift.isActive) 1 else 0) +
        (if (mods.alt.isActive) 2 else 0) +
        (if (mods.ctrl.isActive) 4 else 0)
    return if (param == 1) null else param
}

private fun csiCursor(finalChar: Char, modParam: Int?): ByteArray =
    (if (modParam == null) "\u001B[$finalChar" else "\u001B[1;$modParam$finalChar").toByteArray(Charsets.US_ASCII)

private fun csiTilde(code: Int, modParam: Int?): ByteArray =
    (if (modParam == null) "\u001B[$code~" else "\u001B[$code;$modParam~").toByteArray(Charsets.US_ASCII)

private fun ss3OrCsiFunc(finalChar: Char, modParam: Int?): ByteArray =
    (if (modParam == null) "\u001BO$finalChar" else "\u001B[1;$modParam$finalChar").toByteArray(Charsets.US_ASCII)

private fun symbolCharFor(key: ExtraKeyId): Char? = when (key) {
    ExtraKeyId.SLASH -> '/'
    ExtraKeyId.BACKSLASH -> '\\'
    ExtraKeyId.MINUS -> '-'
    ExtraKeyId.UNDERSCORE -> '_'
    ExtraKeyId.PIPE -> '|'
    ExtraKeyId.TILDE -> '~'
    ExtraKeyId.EQUALS -> '='
    ExtraKeyId.COLON -> ':'
    ExtraKeyId.LBRACE -> '{'
    ExtraKeyId.RBRACE -> '}'
    ExtraKeyId.LBRACKET -> '['
    ExtraKeyId.RBRACKET -> ']'
    ExtraKeyId.LT -> '<'
    ExtraKeyId.GT -> '>'
    ExtraKeyId.DOLLAR -> '$'
    ExtraKeyId.QUOTE -> '"'
    ExtraKeyId.APOS -> '\''
    ExtraKeyId.GRAVE -> '`'
    else -> null
}

/**
 * Encodes an [ExtraKeyId] + active [ExtraKeyModifiers] into standard VT100/xterm bytes.
 * Returns `null` for UI-only actions (`PASTE`, `KEYBOARD`, `FN`, pure modifiers, desktop-only macros).
 */
fun encodeTerminalExtraKey(
    key: ExtraKeyId,
    mods: ExtraKeyModifiers = ExtraKeyModifiers(),
): ByteArray? {
    val modParam = xtermModifierParam(mods)
    symbolCharFor(key)?.let { ch ->
        val termMods = TerminalModifierState(ctrl = mods.ctrl.isActive, alt = mods.alt.isActive)
        return TerminalKeyEncoder.encodeChar(ch, termMods).bytes
    }
    return when (key) {
        ExtraKeyId.ESC -> byteArrayOf(0x1B)
        ExtraKeyId.TAB -> when {
            mods.shift.isActive -> "\u001B[Z".toByteArray(Charsets.US_ASCII)
            mods.alt.isActive -> byteArrayOf(0x1B, 0x09)
            else -> byteArrayOf(0x09)
        }
        ExtraKeyId.ENTER -> if (mods.alt.isActive) byteArrayOf(0x1B, 0x0D) else byteArrayOf(0x0D)
        ExtraKeyId.BKSP -> if (mods.alt.isActive) byteArrayOf(0x1B, 0x7F) else byteArrayOf(0x7F)
        ExtraKeyId.INS -> csiTilde(2, modParam)
        ExtraKeyId.DEL -> csiTilde(3, modParam)
        ExtraKeyId.UP -> csiCursor('A', modParam)
        ExtraKeyId.DOWN -> csiCursor('B', modParam)
        ExtraKeyId.RIGHT -> csiCursor('C', modParam)
        ExtraKeyId.LEFT -> csiCursor('D', modParam)
        ExtraKeyId.HOME -> csiCursor('H', modParam)
        ExtraKeyId.END -> csiCursor('F', modParam)
        ExtraKeyId.PGUP -> csiTilde(5, modParam)
        ExtraKeyId.PGDN -> csiTilde(6, modParam)
        ExtraKeyId.F1 -> ss3OrCsiFunc('P', modParam)
        ExtraKeyId.F2 -> ss3OrCsiFunc('Q', modParam)
        ExtraKeyId.F3 -> ss3OrCsiFunc('R', modParam)
        ExtraKeyId.F4 -> ss3OrCsiFunc('S', modParam)
        ExtraKeyId.F5 -> csiTilde(15, modParam)
        ExtraKeyId.F6 -> csiTilde(17, modParam)
        ExtraKeyId.F7 -> csiTilde(18, modParam)
        ExtraKeyId.F8 -> csiTilde(19, modParam)
        ExtraKeyId.F9 -> csiTilde(20, modParam)
        ExtraKeyId.F10 -> csiTilde(21, modParam)
        ExtraKeyId.F11 -> csiTilde(23, modParam)
        ExtraKeyId.F12 -> csiTilde(24, modParam)
        ExtraKeyId.CTRL_C -> byteArrayOf(0x03)
        ExtraKeyId.CTRL_D -> byteArrayOf(0x04)
        else -> null
    }
}

/**
 * Applies active terminal modifiers (`CTRL`/`ALT`) to raw keyboard bytes and consumes latched flags
 * while preserving [ModifierLatchState.LOCKED] modifiers.
 */
fun encodeTerminalInputBytes(
    rawBytes: ByteArray,
    mods: ExtraKeyModifiers = ExtraKeyModifiers(),
): Pair<ByteArray, ExtraKeyModifiers> {
    if (rawBytes.isEmpty()) return rawBytes to mods
    val termMods = TerminalModifierState(ctrl = mods.ctrl.isActive, alt = mods.alt.isActive)
    val encoded = TerminalKeyEncoder.encodeInputBytes(rawBytes, termMods)
    return encoded.bytes to mods.consumeLatched()
}

/**
 * Resolves a raw X11 keysym + [ExtraKeyModifiers] into an atomic [DesktopX11Chord], normalizing
 * uppercase ASCII `A..Z` to lowercase base keysym when `XK_Shift_L` is present so `presenter_x11.cpp`
 * does not emit a conflicting nested `need_shift` release.
 */
fun resolveDesktopX11KeySymChord(
    keySym: Int,
    mods: ExtraKeyModifiers = ExtraKeyModifiers(),
): DesktopX11Chord {
    val modSyms = mods.toActiveX11ModifierKeySyms()
    val hasShift = XK_SHIFT_L in modSyms
    val normalizedMain = if (hasShift && keySym in 'A'.code..'Z'.code) {
        keySym - 'A'.code + 'a'.code
    } else {
        keySym
    }
    return DesktopX11Chord(modifierKeySyms = modSyms, mainKeySym = normalizedMain)
}

/**
 * Resolves an [ExtraKeyId] + [ExtraKeyModifiers] into an atomic [DesktopX11Chord].
 * Returns `null` for UI-only controls (`PASTE`, `KEYBOARD`, `FN`, pure modifiers).
 */
fun resolveDesktopX11Chord(
    key: ExtraKeyId,
    mods: ExtraKeyModifiers = ExtraKeyModifiers(),
): DesktopX11Chord? {
    symbolCharFor(key)?.let { ch ->
        return resolveDesktopX11KeySymChord(ch.code, mods)
    }
    return when (key) {
        ExtraKeyId.CTRL_C -> resolveDesktopX11KeySymChord('c'.code, mods.copy(ctrl = ModifierLatchState.LATCHED))
        ExtraKeyId.CTRL_D -> resolveDesktopX11KeySymChord('d'.code, mods.copy(ctrl = ModifierLatchState.LATCHED))
        ExtraKeyId.ALT_F4 -> resolveDesktopX11KeySymChord(0xFFC1, mods.copy(alt = ModifierLatchState.LATCHED))
        ExtraKeyId.ALT_TAB -> resolveDesktopX11KeySymChord(0xFF09, mods.copy(alt = ModifierLatchState.LATCHED))
        ExtraKeyId.ESC -> resolveDesktopX11KeySymChord(0xFF1B, mods)
        ExtraKeyId.TAB -> resolveDesktopX11KeySymChord(0xFF09, mods)
        ExtraKeyId.ENTER -> resolveDesktopX11KeySymChord(0xFF0D, mods)
        ExtraKeyId.BKSP -> resolveDesktopX11KeySymChord(0xFF08, mods)
        ExtraKeyId.DEL -> resolveDesktopX11KeySymChord(0xFFFF, mods)
        ExtraKeyId.INS -> resolveDesktopX11KeySymChord(0xFF63, mods)
        ExtraKeyId.LEFT -> resolveDesktopX11KeySymChord(0xFF51, mods)
        ExtraKeyId.UP -> resolveDesktopX11KeySymChord(0xFF52, mods)
        ExtraKeyId.RIGHT -> resolveDesktopX11KeySymChord(0xFF53, mods)
        ExtraKeyId.DOWN -> resolveDesktopX11KeySymChord(0xFF54, mods)
        ExtraKeyId.HOME -> resolveDesktopX11KeySymChord(0xFF50, mods)
        ExtraKeyId.END -> resolveDesktopX11KeySymChord(0xFF57, mods)
        ExtraKeyId.PGUP -> resolveDesktopX11KeySymChord(0xFF55, mods)
        ExtraKeyId.PGDN -> resolveDesktopX11KeySymChord(0xFF56, mods)
        ExtraKeyId.F1 -> resolveDesktopX11KeySymChord(0xFFBE, mods)
        ExtraKeyId.F2 -> resolveDesktopX11KeySymChord(0xFFBF, mods)
        ExtraKeyId.F3 -> resolveDesktopX11KeySymChord(0xFFC0, mods)
        ExtraKeyId.F4 -> resolveDesktopX11KeySymChord(0xFFC1, mods)
        ExtraKeyId.F5 -> resolveDesktopX11KeySymChord(0xFFC2, mods)
        ExtraKeyId.F6 -> resolveDesktopX11KeySymChord(0xFFC3, mods)
        ExtraKeyId.F7 -> resolveDesktopX11KeySymChord(0xFFC4, mods)
        ExtraKeyId.F8 -> resolveDesktopX11KeySymChord(0xFFC5, mods)
        ExtraKeyId.F9 -> resolveDesktopX11KeySymChord(0xFFC6, mods)
        ExtraKeyId.F10 -> resolveDesktopX11KeySymChord(0xFFC7, mods)
        ExtraKeyId.F11 -> resolveDesktopX11KeySymChord(0xFFC8, mods)
        ExtraKeyId.F12 -> resolveDesktopX11KeySymChord(0xFFC9, mods)
        else -> null
    }
}
