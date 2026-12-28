package com.aegisbox.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object AegisColors {
    val Bg = Color(0xFF0B0F14)
    val Surface = Color(0xFF121821)
    val SurfaceVariant = Color(0xFF1A2230)
    val TerminalBg = Color(0xFF070B10)
    val Border = Color(0xFF243041)
    val Cyan = Color(0xFF22D3EE)
    val Emerald = Color(0xFF34D399)
    val Amber = Color(0xFFFBBF24)
    val Red = Color(0xFFF87171)
    val DangerSurface = Color(0xFF221216)
    val OnSurface = Color(0xFFE2E8F0)
    val Muted = Color(0xFF94A3B8)
}

private val AegisDarkColorScheme = darkColorScheme(
    primary = AegisColors.Emerald,
    onPrimary = AegisColors.Bg,
    secondary = AegisColors.Cyan,
    onSecondary = AegisColors.Bg,
    tertiary = AegisColors.Amber,
    onTertiary = AegisColors.Bg,
    error = AegisColors.Red,
    onError = AegisColors.Bg,
    background = AegisColors.Bg,
    onBackground = AegisColors.OnSurface,
    surface = AegisColors.Surface,
    onSurface = AegisColors.OnSurface,
    surfaceVariant = AegisColors.SurfaceVariant,
    onSurfaceVariant = AegisColors.Muted,
    inverseSurface = AegisColors.SurfaceVariant,
    inverseOnSurface = AegisColors.OnSurface,
    inversePrimary = AegisColors.Cyan,
    outline = AegisColors.Border,
)

@Composable
fun AegisBoxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AegisDarkColorScheme,
        content = content,
    )
}

@Composable
fun aegisTextFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = AegisColors.OnSurface,
    unfocusedTextColor = AegisColors.OnSurface,
    disabledTextColor = AegisColors.Muted,
    focusedLabelColor = AegisColors.Cyan,
    unfocusedLabelColor = AegisColors.Muted,
    focusedBorderColor = AegisColors.Cyan,
    unfocusedBorderColor = AegisColors.Border,
    focusedPlaceholderColor = AegisColors.Muted,
    unfocusedPlaceholderColor = AegisColors.Muted,
    cursorColor = AegisColors.Cyan,
    focusedContainerColor = AegisColors.TerminalBg.copy(alpha = 0.6f),
    unfocusedContainerColor = AegisColors.TerminalBg.copy(alpha = 0.4f),
)
