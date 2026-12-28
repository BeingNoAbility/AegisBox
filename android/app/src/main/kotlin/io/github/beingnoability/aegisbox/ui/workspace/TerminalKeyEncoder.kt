package io.github.beingnoability.aegisbox.ui.workspace

/**
 * Standard mobile terminal extra keys emitted as exact VT100/xterm byte sequences.
 */
enum class TerminalExtraKey(val label: String) {
    ESC("ESC"),
    TAB("TAB"),
    UP("↑"),
    DOWN("↓"),
    LEFT("←"),
    RIGHT("→"),
    HOME("HOME"),
    END("END"),
    PGUP("PGUP"),
    PGDN("PGDN"),
    SLASH("/"),
    MINUS("-"),
    PIPE("|"),
    TILDE("~"),
}

/**
 * Sticky modifier flags controlled by the mobile extra-keys bar.
 */
data class TerminalModifierState(
    val ctrl: Boolean = false,
    val alt: Boolean = false,
) {
    val hasAny: Boolean get() = ctrl || alt

    fun toggleCtrl(): TerminalModifierState = copy(ctrl = !ctrl)
    fun toggleAlt(): TerminalModifierState = copy(alt = !alt)
    fun cleared(): TerminalModifierState = TerminalModifierState()
}

/**
 * Encoded VT100/xterm output payload alongside the post-key sticky modifier state.
 */
data class EncodedTerminalInput(
    val bytes: ByteArray,
    val nextModifiers: TerminalModifierState,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedTerminalInput) return false
        return bytes.contentEquals(other.bytes) && nextModifiers == other.nextModifiers
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + nextModifiers.hashCode()
}

/**
 * Pure-Kotlin VT100/xterm key and sticky-modifier encoder (100% JVM unit-testable).
 */
object TerminalKeyEncoder {
    private const val ESC_BYTE: Byte = 0x1B

    fun encodeExtraKey(
        key: TerminalExtraKey,
        modifiers: TerminalModifierState = TerminalModifierState(),
    ): EncodedTerminalInput {
        val modParam = xtermModifierParam(modifiers)
        val seq: ByteArray = when (key) {
            TerminalExtraKey.ESC -> byteArrayOf(ESC_BYTE)
            TerminalExtraKey.TAB -> if (modifiers.alt) byteArrayOf(ESC_BYTE, 0x09) else byteArrayOf(0x09)
            TerminalExtraKey.UP -> csiCursor('A', modParam)
            TerminalExtraKey.DOWN -> csiCursor('B', modParam)
            TerminalExtraKey.RIGHT -> csiCursor('C', modParam)
            TerminalExtraKey.LEFT -> csiCursor('D', modParam)
            TerminalExtraKey.HOME -> csiCursor('H', modParam)
            TerminalExtraKey.END -> csiCursor('F', modParam)
            TerminalExtraKey.PGUP -> csiTilde(5, modParam)
            TerminalExtraKey.PGDN -> csiTilde(6, modParam)
            TerminalExtraKey.SLASH -> return encodeChar('/', modifiers)
            TerminalExtraKey.MINUS -> return encodeChar('-', modifiers)
            TerminalExtraKey.PIPE -> return encodeChar('|', modifiers)
            TerminalExtraKey.TILDE -> return encodeChar('~', modifiers)
        }
        return EncodedTerminalInput(seq, modifiers.cleared())
    }

    fun encodeChar(
        ch: Char,
        modifiers: TerminalModifierState = TerminalModifierState(),
    ): EncodedTerminalInput = encodeInputBytes(ch.toString().toByteArray(Charsets.UTF_8), modifiers)

    fun encodeText(
        text: String,
        modifiers: TerminalModifierState = TerminalModifierState(),
    ): EncodedTerminalInput = encodeInputBytes(text.toByteArray(Charsets.UTF_8), modifiers)

    /**
     * Modulates outgoing keyboard bytes with sticky `CTRL` / `ALT` flags from the mobile
     * extra-keys bar and clears active sticky modifiers once consumed.
     */
    fun encodeInputBytes(
        rawBytes: ByteArray,
        modifiers: TerminalModifierState = TerminalModifierState(),
    ): EncodedTerminalInput {
        if (rawBytes.isEmpty()) return EncodedTerminalInput(rawBytes, modifiers)
        if (!modifiers.hasAny) return EncodedTerminalInput(rawBytes, modifiers)

        if (rawBytes.size == 1) {
            val raw = rawBytes[0].toInt() and 0xFF
            val transformed = if (modifiers.ctrl) applyCtrlByte(raw) else raw
            val out = if (modifiers.alt) {
                byteArrayOf(ESC_BYTE, transformed.toByte())
            } else {
                byteArrayOf(transformed.toByte())
            }
            return EncodedTerminalInput(out, modifiers.cleared())
        }

        // Multi-byte UTF-8 or already-encoded escape sequence from hardware/IME keyboard
        val out = if (modifiers.alt && rawBytes[0] != ESC_BYTE) {
            ByteArray(rawBytes.size + 1).also { buf ->
                buf[0] = ESC_BYTE
                rawBytes.copyInto(buf, destinationOffset = 1)
            }
        } else {
            rawBytes.copyOf()
        }
        return EncodedTerminalInput(out, modifiers.cleared())
    }

    private fun applyCtrlByte(b: Int): Int = when (b) {
        in 'a'.code..'z'.code -> b - 'a'.code + 1
        in 'A'.code..'Z'.code -> b - 'A'.code + 1
        '@'.code, ' '.code -> 0x00
        '['.code -> 0x1B
        '\\'.code -> 0x1C
        ']'.code -> 0x1D
        '^'.code, '~'.code -> 0x1E
        '_'.code, '/'.code, '-'.code -> 0x1F
        '?'.code -> 0x7F
        else -> b
    }

    private fun xtermModifierParam(modifiers: TerminalModifierState): Int? = when {
        modifiers.ctrl && modifiers.alt -> 7
        modifiers.ctrl -> 5
        modifiers.alt -> 3
        else -> null
    }

    private fun csiCursor(finalChar: Char, modParam: Int?): ByteArray =
        (if (modParam == null) "\u001B[$finalChar" else "\u001B[1;$modParam$finalChar")
            .toByteArray(Charsets.US_ASCII)

    private fun csiTilde(code: Int, modParam: Int?): ByteArray =
        (if (modParam == null) "\u001B[$code~" else "\u001B[$code;$modParam~")
            .toByteArray(Charsets.US_ASCII)
}
