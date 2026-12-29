package io.github.beingnoability.aegisbox.ui.workspace

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Unified extra-key registry shared by both Terminal (`TermlibTerminalPane`) and Desktop
 * (`DesktopWorkspaceView`). Serialized by stable enum name in `vault/settings.json`.
 */
@Serializable
enum class ExtraKeyId(
    val label: String,
    val isModifier: Boolean = false,
) {
    // Modifiers
    CTRL("CTRL", isModifier = true),
    ALT("ALT", isModifier = true),
    SHIFT("SHIFT", isModifier = true),
    SUPER("WIN", isModifier = true),

    // Control & Navigation
    ESC("ESC"), TAB("TAB"), ENTER("↵"), BKSP("⌫"), DEL("DEL"), INS("INS"),
    UP("↑"), DOWN("↓"), LEFT("←"), RIGHT("→"),
    HOME("HOME"), END("END"), PGUP("PGUP"), PGDN("PGDN"),

    // Function Keys & Fn Layer
    F1("F1"), F2("F2"), F3("F3"), F4("F4"), F5("F5"), F6("F6"),
    F7("F7"), F8("F8"), F9("F9"), F10("F10"), F11("F11"), F12("F12"),
    FN("FN"),

    // Actions & Macros
    PASTE("PASTE"), KEYBOARD("⌨"),
    CTRL_C("^C"), CTRL_D("^D"), ALT_F4("A+F4"), ALT_TAB("A+Tab"),

    // Common Symbols
    SLASH("/"), BACKSLASH("\\"), MINUS("-"), UNDERSCORE("_"),
    PIPE("|"), TILDE("~"), EQUALS("="), COLON(":"),
    LBRACE("{"), RBRACE("}"), LBRACKET("["), RBRACKET("]"),
    LT("<"), GT(">"), DOLLAR("$"), QUOTE("\""), APOS("'"), GRAVE("`"),
}

/** Three-state modifier latch lifecycle: single tap toggles [LATCHED], double tap sets [LOCKED]. */
enum class ModifierLatchState {
    OFF,
    LATCHED,
    LOCKED,
    ;

    val isActive: Boolean get() = this != OFF
}

/** App-side modifier latch/lock state (never held asynchronously in X11 to eliminate stuck keys). */
data class ExtraKeyModifiers(
    val ctrl: ModifierLatchState = ModifierLatchState.OFF,
    val alt: ModifierLatchState = ModifierLatchState.OFF,
    val shift: ModifierLatchState = ModifierLatchState.OFF,
    val superKey: ModifierLatchState = ModifierLatchState.OFF,
) {
    val hasAny: Boolean
        get() = ctrl.isActive || alt.isActive || shift.isActive || superKey.isActive

    fun stateOf(key: ExtraKeyId): ModifierLatchState = when (key) {
        ExtraKeyId.CTRL -> ctrl
        ExtraKeyId.ALT -> alt
        ExtraKeyId.SHIFT -> shift
        ExtraKeyId.SUPER -> superKey
        else -> ModifierLatchState.OFF
    }

    fun tapModifier(key: ExtraKeyId): ExtraKeyModifiers {
        fun next(cur: ModifierLatchState): ModifierLatchState = when (cur) {
            ModifierLatchState.OFF -> ModifierLatchState.LATCHED
            ModifierLatchState.LATCHED -> ModifierLatchState.OFF
            ModifierLatchState.LOCKED -> ModifierLatchState.OFF
        }
        return when (key) {
            ExtraKeyId.CTRL -> copy(ctrl = next(ctrl))
            ExtraKeyId.ALT -> copy(alt = next(alt))
            ExtraKeyId.SHIFT -> copy(shift = next(shift))
            ExtraKeyId.SUPER -> copy(superKey = next(superKey))
            else -> this
        }
    }

    fun lockModifier(key: ExtraKeyId): ExtraKeyModifiers = when (key) {
        ExtraKeyId.CTRL -> copy(ctrl = ModifierLatchState.LOCKED)
        ExtraKeyId.ALT -> copy(alt = ModifierLatchState.LOCKED)
        ExtraKeyId.SHIFT -> copy(shift = ModifierLatchState.LOCKED)
        ExtraKeyId.SUPER -> copy(superKey = ModifierLatchState.LOCKED)
        else -> this
    }

    /** Clears one-shot [ModifierLatchState.LATCHED] modifiers while preserving [ModifierLatchState.LOCKED]. */
    fun consumeLatched(): ExtraKeyModifiers = copy(
        ctrl = if (ctrl == ModifierLatchState.LATCHED) ModifierLatchState.OFF else ctrl,
        alt = if (alt == ModifierLatchState.LATCHED) ModifierLatchState.OFF else alt,
        shift = if (shift == ModifierLatchState.LATCHED) ModifierLatchState.OFF else shift,
        superKey = if (superKey == ModifierLatchState.LATCHED) ModifierLatchState.OFF else superKey,
    )

    fun clearAll(): ExtraKeyModifiers = ExtraKeyModifiers()

    fun toActiveX11ModifierKeySyms(): List<Int> = buildList(4) {
        if (ctrl.isActive) add(XK_CONTROL_L)
        if (alt.isActive) add(XK_ALT_L)
        if (shift.isActive) add(XK_SHIFT_L)
        if (superKey.isActive) add(XK_SUPER_L)
    }
}

@Serializable
data class ExtraKeySlot(
    val primary: ExtraKeyId,
    val swipeUp: ExtraKeyId? = null,
)

@Serializable
data class ExtraKeyLayoutConfig(
    val rows: List<List<ExtraKeySlot>>,
)

/** Atomic X11 chord emitted as `Mods DOWN -> Main Key -> Mods UP` over FIFO DesktopInputController. */
data class DesktopX11Chord(
    val modifierKeySyms: List<Int>,
    val mainKeySym: Int,
)

enum class ExtraKeyPreset(
    val id: String,
    val config: ExtraKeyLayoutConfig,
) {
    COMPACT_1ROW("compact_1row", ExtraKeyDefaults.PRESET_COMPACT_1ROW),
    DEV_2ROW("dev_2row", ExtraKeyDefaults.PRESET_DEV_2ROW),
    DESKTOP_2ROW("desktop_2row", ExtraKeyDefaults.PRESET_DESKTOP_2ROW),
    FULL_3ROW("full_3row", ExtraKeyDefaults.PRESET_FULL_3ROW),
    ;

    companion object {
        fun fromId(id: String?): ExtraKeyPreset? = entries.firstOrNull { it.id == id }
    }
}

internal const val XK_SHIFT_L = 0xFFE1
internal const val XK_CONTROL_L = 0xFFE3
internal const val XK_ALT_L = 0xFFE9
internal const val XK_SUPER_L = 0xFFEB

object ExtraKeyDefaults {
    const val MAX_EXTRA_KEYS_JSON_BYTES = 16_384
    const val MIN_ROWS = 1
    const val MAX_ROWS = 3
    const val MIN_KEYS_PER_ROW = 1
    const val MAX_KEYS_PER_ROW = 12

    private fun s(primary: ExtraKeyId, swipeUp: ExtraKeyId? = null) = ExtraKeySlot(primary, swipeUp)

    val PRESET_COMPACT_1ROW = ExtraKeyLayoutConfig(
        rows = listOf(
            listOf(
                s(ExtraKeyId.ESC, ExtraKeyId.TILDE), s(ExtraKeyId.TAB), s(ExtraKeyId.CTRL), s(ExtraKeyId.ALT),
                s(ExtraKeyId.UP, ExtraKeyId.PGUP), s(ExtraKeyId.DOWN, ExtraKeyId.PGDN),
                s(ExtraKeyId.LEFT, ExtraKeyId.HOME), s(ExtraKeyId.RIGHT, ExtraKeyId.END),
                s(ExtraKeyId.SLASH, ExtraKeyId.BACKSLASH), s(ExtraKeyId.MINUS, ExtraKeyId.PIPE), s(ExtraKeyId.FN),
            ),
        ),
    )

    val PRESET_DEV_2ROW = ExtraKeyLayoutConfig(
        rows = listOf(
            listOf(
                s(ExtraKeyId.ESC, ExtraKeyId.TILDE), s(ExtraKeyId.SLASH, ExtraKeyId.BACKSLASH),
                s(ExtraKeyId.MINUS, ExtraKeyId.UNDERSCORE), s(ExtraKeyId.HOME, ExtraKeyId.INS),
                s(ExtraKeyId.UP, ExtraKeyId.PGUP), s(ExtraKeyId.END, ExtraKeyId.DEL),
                s(ExtraKeyId.PIPE, ExtraKeyId.GRAVE), s(ExtraKeyId.FN),
            ),
            listOf(
                s(ExtraKeyId.TAB, ExtraKeyId.EQUALS), s(ExtraKeyId.CTRL), s(ExtraKeyId.ALT),
                s(ExtraKeyId.LEFT, ExtraKeyId.LBRACKET), s(ExtraKeyId.DOWN, ExtraKeyId.PGDN),
                s(ExtraKeyId.RIGHT, ExtraKeyId.RBRACKET), s(ExtraKeyId.PASTE, ExtraKeyId.CTRL_C),
                s(ExtraKeyId.KEYBOARD, ExtraKeyId.CTRL_D),
            ),
        ),
    )

    val PRESET_DESKTOP_2ROW = ExtraKeyLayoutConfig(
        rows = listOf(
            listOf(
                s(ExtraKeyId.ESC, ExtraKeyId.TILDE), s(ExtraKeyId.SUPER), s(ExtraKeyId.SHIFT),
                s(ExtraKeyId.HOME, ExtraKeyId.INS), s(ExtraKeyId.UP, ExtraKeyId.PGUP),
                s(ExtraKeyId.END, ExtraKeyId.PGDN), s(ExtraKeyId.DEL, ExtraKeyId.BKSP), s(ExtraKeyId.FN),
            ),
            listOf(
                s(ExtraKeyId.TAB, ExtraKeyId.ALT_TAB), s(ExtraKeyId.CTRL), s(ExtraKeyId.ALT),
                s(ExtraKeyId.LEFT, ExtraKeyId.SLASH), s(ExtraKeyId.DOWN, ExtraKeyId.MINUS),
                s(ExtraKeyId.RIGHT, ExtraKeyId.PIPE), s(ExtraKeyId.PASTE, ExtraKeyId.ALT_F4),
                s(ExtraKeyId.KEYBOARD),
            ),
        ),
    )

    val PRESET_FULL_3ROW = ExtraKeyLayoutConfig(
        rows = listOf(
            listOf(
                s(ExtraKeyId.F1, ExtraKeyId.F7), s(ExtraKeyId.F2, ExtraKeyId.F8),
                s(ExtraKeyId.F3, ExtraKeyId.F9), s(ExtraKeyId.F4, ExtraKeyId.F10),
                s(ExtraKeyId.F5, ExtraKeyId.F11), s(ExtraKeyId.F6, ExtraKeyId.F12),
                s(ExtraKeyId.CTRL_C, ExtraKeyId.CTRL_D), s(ExtraKeyId.ALT_F4, ExtraKeyId.ALT_TAB),
            ),
            listOf(
                s(ExtraKeyId.ESC, ExtraKeyId.TILDE), s(ExtraKeyId.SUPER), s(ExtraKeyId.SHIFT),
                s(ExtraKeyId.HOME, ExtraKeyId.INS), s(ExtraKeyId.UP, ExtraKeyId.PGUP),
                s(ExtraKeyId.END, ExtraKeyId.PGDN), s(ExtraKeyId.DEL, ExtraKeyId.BKSP), s(ExtraKeyId.FN),
            ),
            listOf(
                s(ExtraKeyId.TAB, ExtraKeyId.SLASH), s(ExtraKeyId.CTRL), s(ExtraKeyId.ALT),
                s(ExtraKeyId.LEFT, ExtraKeyId.LBRACE), s(ExtraKeyId.DOWN, ExtraKeyId.MINUS),
                s(ExtraKeyId.RIGHT, ExtraKeyId.RBRACE), s(ExtraKeyId.PASTE, ExtraKeyId.PIPE),
                s(ExtraKeyId.KEYBOARD),
            ),
        ),
    )

    val FN_OVERLAY_ROWS: List<List<ExtraKeySlot>> = listOf(
        listOf(
            s(ExtraKeyId.F1), s(ExtraKeyId.F2), s(ExtraKeyId.F3), s(ExtraKeyId.F4),
            s(ExtraKeyId.F5), s(ExtraKeyId.F6), s(ExtraKeyId.ALT_F4), s(ExtraKeyId.INS),
        ),
        listOf(
            s(ExtraKeyId.F7), s(ExtraKeyId.F8), s(ExtraKeyId.F9), s(ExtraKeyId.F10),
            s(ExtraKeyId.F11), s(ExtraKeyId.F12), s(ExtraKeyId.ALT_TAB), s(ExtraKeyId.FN),
        ),
    )
}

private val StrictExtraKeyJson = Json {
    ignoreUnknownKeys = false
    isLenient = false
    prettyPrint = true
    encodeDefaults = false
}

fun exportExtraKeyLayoutJson(config: ExtraKeyLayoutConfig): String =
    StrictExtraKeyJson.encodeToString(config)

/**
 * Strictly validates and parses a user-supplied JSON extra-keys layout.
 * Enforces `<= 16_384` UTF-8 bytes, `1..3` rows, `1..12` keys per row, and valid [ExtraKeyId] names.
 */
fun parseExtraKeyLayoutJson(raw: String): Result<ExtraKeyLayoutConfig> = runCatching {
    val bytes = raw.toByteArray(Charsets.UTF_8)
    require(bytes.size <= ExtraKeyDefaults.MAX_EXTRA_KEYS_JSON_BYTES) {
        "Extra-keys JSON exceeds ${ExtraKeyDefaults.MAX_EXTRA_KEYS_JSON_BYTES} bytes"
    }
    val parsed = StrictExtraKeyJson.decodeFromString<ExtraKeyLayoutConfig>(raw)
    require(parsed.rows.size in ExtraKeyDefaults.MIN_ROWS..ExtraKeyDefaults.MAX_ROWS) {
        "Extra-keys layout must contain ${ExtraKeyDefaults.MIN_ROWS}..${ExtraKeyDefaults.MAX_ROWS} rows"
    }
    parsed.rows.forEachIndexed { idx, row ->
        require(row.size in ExtraKeyDefaults.MIN_KEYS_PER_ROW..ExtraKeyDefaults.MAX_KEYS_PER_ROW) {
            "Row ${idx + 1} must contain ${ExtraKeyDefaults.MIN_KEYS_PER_ROW}..${ExtraKeyDefaults.MAX_KEYS_PER_ROW} keys"
        }
    }
    parsed
}
