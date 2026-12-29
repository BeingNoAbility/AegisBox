package io.github.beingnoability.aegisbox.ui.theme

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

@Composable
fun isAegisDarkTheme(themeMode: AegisThemeMode): Boolean = when (themeMode) {
    AegisThemeMode.SYSTEM -> isSystemInDarkTheme()
    AegisThemeMode.LIGHT -> false
    AegisThemeMode.DARK -> true
}

@Composable
fun AegisBoxTheme(
    themeMode: AegisThemeMode = AegisThemeMode.SYSTEM,
    immersive: Boolean = false,
    content: @Composable () -> Unit,
) {
    val darkTheme = isAegisDarkTheme(themeMode)
    val colorScheme = if (darkTheme) AegisDarkColorScheme else AegisLightColorScheme
    val semanticColors = if (darkTheme) AegisDarkSemanticColors else AegisLightSemanticColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivityWindow()
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                val lightBars = if (immersive) false else !darkTheme
                controller.isAppearanceLightStatusBars = lightBars
                controller.isAppearanceLightNavigationBars = lightBars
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
