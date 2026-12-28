package io.github.beingnoability.aegisbox.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Calm Precision 92 / 6 / 2 Material 3 color schemes (Warm Porcelain Matte Light &
 * Anodized Matte Graphite Dark).
 *
 * Explicitly overrides ALL 48 Material 3 [ColorScheme] roles (36 core roles + 12 fixed
 * accent roles) with `surfaceTint = Color.Transparent` so zero baseline M3 purple leaks
 * into navigation bars, segmented controls, chips, switches, or dialogs.
 */
private val AegisPrimaryFixed = Color(0xFFDCE7F3)
private val AegisPrimaryFixedDim = Color(0xFF7FA7D6)
private val AegisOnPrimaryFixed = Color(0xFF101D2C)
private val AegisOnPrimaryFixedVariant = Color(0xFF163352)
private val AegisSecondaryFixed = Color(0xFFE8ECF0)
private val AegisSecondaryFixedDim = Color(0xFFBDC6D1)
private val AegisOnSecondaryFixed = Color(0xFF151C24)
private val AegisOnSecondaryFixedVariant = Color(0xFF394452)
private val AegisTertiaryFixed = Color(0xFFE2EBE6)
private val AegisTertiaryFixedDim = Color(0xFF8BB59E)
private val AegisOnTertiaryFixed = Color(0xFF12231B)
private val AegisOnTertiaryFixedVariant = Color(0xFF2B4639)

val AegisLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF2C5B8A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE7F3),
    onPrimaryContainer = Color(0xFF163352),
    inversePrimary = Color(0xFF7FA7D6),
    secondary = Color(0xFF536070),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8ECF0),
    onSecondaryContainer = Color(0xFF1C242E),
    tertiary = Color(0xFF4C6658),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE2EBE6),
    onTertiaryContainer = Color(0xFF1B3126),
    background = Color(0xFFF4F5F7),
    onBackground = Color(0xFF12151A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF12151A),
    surfaceVariant = Color(0xFFECEFF2),
    onSurfaceVariant = Color(0xFF5E6673),
    surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFF1D2127),
    inverseOnSurface = Color(0xFFF2F4F7),
    error = Color(0xFFC43E3E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFBEAEA),
    onErrorContainer = Color(0xFF6E1E1E),
    outline = Color(0xFFC5CCD6),
    outlineVariant = Color(0xFFE4E8EE),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFEAECEF),
    surfaceContainerLowest = Color(0xFFF4F5F7),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFECEFF2),
    surfaceContainerHigh = Color(0xFFE4E8EE),
    surfaceContainerHighest = Color(0xFFDCE1E8),
    primaryFixed = AegisPrimaryFixed,
    primaryFixedDim = AegisPrimaryFixedDim,
    onPrimaryFixed = AegisOnPrimaryFixed,
    onPrimaryFixedVariant = AegisOnPrimaryFixedVariant,
    secondaryFixed = AegisSecondaryFixed,
    secondaryFixedDim = AegisSecondaryFixedDim,
    onSecondaryFixed = AegisOnSecondaryFixed,
    onSecondaryFixedVariant = AegisOnSecondaryFixedVariant,
    tertiaryFixed = AegisTertiaryFixed,
    tertiaryFixedDim = AegisTertiaryFixedDim,
    onTertiaryFixed = AegisOnTertiaryFixed,
    onTertiaryFixedVariant = AegisOnTertiaryFixedVariant,
)

val AegisDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF7FA7D6),
    onPrimary = Color(0xFF101214),
    primaryContainer = Color(0xFF1E354D),
    onPrimaryContainer = Color(0xFFD5E5F7),
    inversePrimary = Color(0xFF2C5B8A),
    secondary = Color(0xFF9AA4B2),
    onSecondary = Color(0xFF101214),
    secondaryContainer = Color(0xFF23272E),
    onSecondaryContainer = Color(0xFFE2E7EE),
    tertiary = Color(0xFF8BB59E),
    onTertiary = Color(0xFF101214),
    tertiaryContainer = Color(0xFF1D3026),
    onTertiaryContainer = Color(0xFFD2E8DC),
    background = Color(0xFF101214),
    onBackground = Color(0xFFECEFF3),
    surface = Color(0xFF181B1F),
    onSurface = Color(0xFFECEFF3),
    surfaceVariant = Color(0xFF21252B),
    onSurfaceVariant = Color(0xFF8E96A3),
    surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFFE8ECF1),
    inverseOnSurface = Color(0xFF15181C),
    error = Color(0xFFE06C6C),
    onError = Color(0xFF101214),
    errorContainer = Color(0xFF3A1F21),
    onErrorContainer = Color(0xFFF8D0D0),
    outline = Color(0xFF3D4450),
    outlineVariant = Color(0xFF242930),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF2B3038),
    surfaceDim = Color(0xFF101214),
    surfaceContainerLowest = Color(0xFF101214),
    surfaceContainerLow = Color(0xFF181B1F),
    surfaceContainer = Color(0xFF21252B),
    surfaceContainerHigh = Color(0xFF282D35),
    surfaceContainerHighest = Color(0xFF313741),
    primaryFixed = AegisPrimaryFixed,
    primaryFixedDim = AegisPrimaryFixedDim,
    onPrimaryFixed = AegisOnPrimaryFixed,
    onPrimaryFixedVariant = AegisOnPrimaryFixedVariant,
    secondaryFixed = AegisSecondaryFixed,
    secondaryFixedDim = AegisSecondaryFixedDim,
    onSecondaryFixed = AegisOnSecondaryFixed,
    onSecondaryFixedVariant = AegisOnSecondaryFixedVariant,
    tertiaryFixed = AegisTertiaryFixed,
    tertiaryFixedDim = AegisTertiaryFixedDim,
    onTertiaryFixed = AegisOnTertiaryFixed,
    onTertiaryFixedVariant = AegisOnTertiaryFixedVariant,
)
