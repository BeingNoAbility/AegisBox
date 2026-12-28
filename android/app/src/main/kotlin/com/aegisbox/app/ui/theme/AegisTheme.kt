package com.aegisbox.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

enum class AegisThemeMode(val wireValue: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        fun fromWire(v: String?): AegisThemeMode = entries.firstOrNull { it.wireValue == v } ?: SYSTEM
    }
}

object AegisTheme {
    val semantic: AegisSemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalAegisSemanticColors.current
}

/**
 * Temporary Phase U1 compilation bridge for untouched Phase U2 screens.
 * Remapped to Calm Precision graphite/slate values; completely deleted in Phase U2.
 */
object AegisColors {
    val Bg = Color(0xFF101214)
    val Surface = Color(0xFF181B1F)
    val SurfaceVariant = Color(0xFF21252B)
    val TerminalBg = Color(0xFF101215)
    val Border = Color(0xFF2E343E)
    val Cyan = Color(0xFF7FA7D6)
    val Emerald = Color(0xFF4DB884)
    val Amber = Color(0xFFD99E44)
    val Red = Color(0xFFE06C6C)
    val DangerSurface = Color(0xFF281B1D)
    val OnSurface = Color(0xFFECEFF3)
    val Muted = Color(0xFF8E96A3)
}

@Composable
fun AegisBoxTheme(
    themeMode: AegisThemeMode = AegisThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        AegisThemeMode.SYSTEM -> isSystemInDarkTheme()
        AegisThemeMode.LIGHT -> false
        AegisThemeMode.DARK -> true
    }
    val colorScheme = if (darkTheme) AegisDarkColorScheme else AegisLightColorScheme
    val semanticColors = if (darkTheme) AegisDarkSemanticColors else AegisLightSemanticColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivityWindow()
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(LocalAegisSemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = AegisShapes,
            typography = AegisTypography,
            content = content,
        )
    }
}

@Composable
fun aegisTextFieldColors(): TextFieldColors {
    val cs = MaterialTheme.colorScheme
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = cs.onSurface,
        unfocusedTextColor = cs.onSurface,
        disabledTextColor = cs.onSurfaceVariant,
        errorTextColor = cs.onSurface,
        focusedLabelColor = cs.primary,
        unfocusedLabelColor = cs.onSurfaceVariant,
        disabledLabelColor = cs.onSurfaceVariant,
        errorLabelColor = cs.error,
        focusedBorderColor = cs.primary,
        unfocusedBorderColor = cs.outline,
        disabledBorderColor = cs.outlineVariant,
        errorBorderColor = cs.error,
        focusedPlaceholderColor = cs.onSurfaceVariant,
        unfocusedPlaceholderColor = cs.onSurfaceVariant,
        cursorColor = cs.primary,
        errorCursorColor = cs.error,
        focusedContainerColor = cs.surfaceContainer,
        unfocusedContainerColor = cs.surfaceContainer.copy(alpha = 0.72f),
        disabledContainerColor = cs.surfaceContainer.copy(alpha = 0.45f),
        errorContainerColor = cs.errorContainer.copy(alpha = 0.35f),
    )
}

private fun Context.findActivityWindow(): Window? {
    var cur: Context? = this
    while (cur is ContextWrapper) {
        if (cur is Activity) return cur.window
        cur = cur.baseContext
    }
    return (cur as? Activity)?.window
}
