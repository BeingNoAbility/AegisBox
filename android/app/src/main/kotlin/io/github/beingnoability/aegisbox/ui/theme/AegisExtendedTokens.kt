package io.github.beingnoability.aegisbox.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Low-saturation status accents & constant OLED-graphite workstation viewport tokens.
 * Interactive focus remains strictly bound to Material 3 `primary` (Mineral Slate-Blue),
 * keeping focus and running status semantically orthogonal.
 */
@Immutable
data class AegisSemanticColors(
    val statusRunning: Color,
    val statusPaused: Color,
    val statusDanger: Color,
    val terminalCanvas: Color,
    val terminalInk: Color,
    val terminalBorder: Color = Color(0xFF2B313B),
)

val AegisLightSemanticColors = AegisSemanticColors(
    statusRunning = Color(0xFF1F7A52),
    statusPaused = Color(0xFF9E5C0E),
    statusDanger = Color(0xFFC43E3E),
    terminalCanvas = Color(0xFF101215),
    terminalInk = Color(0xFFE5E7EB),
    terminalBorder = Color(0xFF2B313B),
)

val AegisDarkSemanticColors = AegisSemanticColors(
    statusRunning = Color(0xFF4DB884),
    statusPaused = Color(0xFFD99E44),
    statusDanger = Color(0xFFE06C6C),
    terminalCanvas = Color(0xFF101215),
    terminalInk = Color(0xFFE5E7EB),
    terminalBorder = Color(0xFF2B313B),
)

val LocalAegisSemanticColors = staticCompositionLocalOf { AegisDarkSemanticColors }

object AegisSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
}

object AegisRadius {
    val card = 20.dp
    val control = 12.dp
    val dialog = 24.dp
    val sheet = 28.dp
    val pill = 999.dp
}

val AegisShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(AegisRadius.control),
    medium = RoundedCornerShape(AegisRadius.card),
    large = RoundedCornerShape(AegisRadius.dialog),
    extraLarge = RoundedCornerShape(AegisRadius.sheet),
)

val AegisTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.15).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.15.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp,
    ),
)

/** Enables tabular lining numerals (`tnum`) so live RAM/port/FPS readouts never jitter horizontally. */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")
