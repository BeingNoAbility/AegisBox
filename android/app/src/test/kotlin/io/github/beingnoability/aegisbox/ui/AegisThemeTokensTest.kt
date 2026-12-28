package io.github.beingnoability.aegisbox.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import io.github.beingnoability.aegisbox.core.AegisJson
import io.github.beingnoability.aegisbox.core.InstanceVault
import io.github.beingnoability.aegisbox.core.VaultPaths
import io.github.beingnoability.aegisbox.core.VaultSettings
import io.github.beingnoability.aegisbox.ui.theme.AegisDarkColorScheme
import io.github.beingnoability.aegisbox.ui.theme.AegisDarkSemanticColors
import io.github.beingnoability.aegisbox.ui.theme.AegisLightColorScheme
import io.github.beingnoability.aegisbox.ui.theme.AegisLightSemanticColors
import io.github.beingnoability.aegisbox.ui.theme.AegisSemanticColors
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class AegisThemeTokensTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    companion object {
        private val FORBIDDEN_M3_BASELINE_PURPLES: Set<Int> = setOf(
            0xFFD0BCFF.toInt(),
            0xFF4A4458.toInt(),
            0xFF4F378B.toInt(),
            0xFF6750A4.toInt(),
            0xFFE8DEF8.toInt(),
            0xFF211F26.toInt(),
            0xFF36343B.toInt(),
            0xFF633B48.toInt(),
            0xFF49454F.toInt(),
            0xFFCCC2DC.toInt(),
            0xFF381E72.toInt(),
            0xFF625B71.toInt(),
            0xFFEADDFF.toInt(),
            0xFF332D41.toInt(),
            0xFF7D5260.toInt(),
            0xFFFFD8E4.toInt(),
            0xFF492532.toInt(),
        )

        private const val WCAG_AA_NORMAL_TEXT = 4.5
        private const val NEUTRAL_CHROMA_CEILING = 20f / 255f + 1e-5f
    }

    private fun allColorRoles(cs: ColorScheme): List<Pair<String, Color>> = listOf(
        "primary" to cs.primary,
        "onPrimary" to cs.onPrimary,
        "primaryContainer" to cs.primaryContainer,
        "onPrimaryContainer" to cs.onPrimaryContainer,
        "inversePrimary" to cs.inversePrimary,
        "secondary" to cs.secondary,
        "onSecondary" to cs.onSecondary,
        "secondaryContainer" to cs.secondaryContainer,
        "onSecondaryContainer" to cs.onSecondaryContainer,
        "tertiary" to cs.tertiary,
        "onTertiary" to cs.onTertiary,
        "tertiaryContainer" to cs.tertiaryContainer,
        "onTertiaryContainer" to cs.onTertiaryContainer,
        "background" to cs.background,
        "onBackground" to cs.onBackground,
        "surface" to cs.surface,
        "onSurface" to cs.onSurface,
        "surfaceVariant" to cs.surfaceVariant,
        "onSurfaceVariant" to cs.onSurfaceVariant,
        "surfaceTint" to cs.surfaceTint,
        "inverseSurface" to cs.inverseSurface,
        "inverseOnSurface" to cs.inverseOnSurface,
        "error" to cs.error,
        "onError" to cs.onError,
        "errorContainer" to cs.errorContainer,
        "onErrorContainer" to cs.onErrorContainer,
        "outline" to cs.outline,
        "outlineVariant" to cs.outlineVariant,
        "scrim" to cs.scrim,
        "surfaceBright" to cs.surfaceBright,
        "surfaceDim" to cs.surfaceDim,
        "surfaceContainer" to cs.surfaceContainer,
        "surfaceContainerHigh" to cs.surfaceContainerHigh,
        "surfaceContainerHighest" to cs.surfaceContainerHighest,
        "surfaceContainerLow" to cs.surfaceContainerLow,
        "surfaceContainerLowest" to cs.surfaceContainerLowest,
        "primaryFixed" to cs.primaryFixed,
        "primaryFixedDim" to cs.primaryFixedDim,
        "onPrimaryFixed" to cs.onPrimaryFixed,
        "onPrimaryFixedVariant" to cs.onPrimaryFixedVariant,
        "secondaryFixed" to cs.secondaryFixed,
        "secondaryFixedDim" to cs.secondaryFixedDim,
        "onSecondaryFixed" to cs.onSecondaryFixed,
        "onSecondaryFixedVariant" to cs.onSecondaryFixedVariant,
        "tertiaryFixed" to cs.tertiaryFixed,
        "tertiaryFixedDim" to cs.tertiaryFixedDim,
        "onTertiaryFixed" to cs.onTertiaryFixed,
        "onTertiaryFixedVariant" to cs.onTertiaryFixedVariant,
    )

    private fun linearizeSrgb(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearizeSrgb(color.red) +
            0.7152 * linearizeSrgb(color.green) +
            0.0722 * linearizeSrgb(color.blue)

    private fun wcagContrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun assertZeroPurpleLeak(schemeName: String, cs: ColorScheme) {
        assertEquals("$schemeName.surfaceTint must be Color.Transparent", Color.Transparent, cs.surfaceTint)
        val roles = allColorRoles(cs)
        assertEquals("Expected all 48 M3 ColorScheme roles checked", 48, roles.size)
        for ((role, color) in roles) {
            val argb = color.toArgb()
            assertFalse(
                "$schemeName.$role leaked M3 baseline purple #${Integer.toHexString(argb).uppercase()}",
                argb in FORBIDDEN_M3_BASELINE_PURPLES,
            )
        }
    }

    private fun assertContrastMatrix(
        schemeName: String,
        cs: ColorScheme,
        semantic: AegisSemanticColors,
    ) {
        val pairs = listOf(
            "onBackground/background" to (cs.onBackground to cs.background),
            "onSurface/surface" to (cs.onSurface to cs.surface),
            "onSurfaceVariant/surfaceContainerLow" to (cs.onSurfaceVariant to cs.surfaceContainerLow),
            "onPrimary/primary" to (cs.onPrimary to cs.primary),
            "onPrimaryContainer/primaryContainer" to (cs.onPrimaryContainer to cs.primaryContainer),
            "onSecondary/secondary" to (cs.onSecondary to cs.secondary),
            "onSecondaryContainer/secondaryContainer" to (cs.onSecondaryContainer to cs.secondaryContainer),
            "onTertiary/tertiary" to (cs.onTertiary to cs.tertiary),
            "onTertiaryContainer/tertiaryContainer" to (cs.onTertiaryContainer to cs.tertiaryContainer),
            "onError/error" to (cs.onError to cs.error),
            "onErrorContainer/errorContainer" to (cs.onErrorContainer to cs.errorContainer),
            "inverseOnSurface/inverseSurface" to (cs.inverseOnSurface to cs.inverseSurface),
            "statusRunning/surface" to (semantic.statusRunning to cs.surface),
            "statusPaused/surface" to (semantic.statusPaused to cs.surface),
            "statusDanger/surface" to (semantic.statusDanger to cs.surface),
            "terminalInk/terminalCanvas" to (semantic.terminalInk to semantic.terminalCanvas),
        )
        for ((label, pair) in pairs) {
            val ratio = wcagContrastRatio(pair.first, pair.second)
            assertTrue(
                "$schemeName $label contrast %.2f:1 failed WCAG 2.1 AA (>= %.1f:1)".format(ratio, WCAG_AA_NORMAL_TEXT),
                ratio >= WCAG_AA_NORMAL_TEXT,
            )
        }
    }

    private fun assertNeutralChromaCeiling(schemeName: String, cs: ColorScheme) {
        val neutralTokens = listOf(
            "background" to cs.background,
            "surface" to cs.surface,
            "surfaceDim" to cs.surfaceDim,
            "surfaceBright" to cs.surfaceBright,
            "surfaceVariant" to cs.surfaceVariant,
            "surfaceContainerLowest" to cs.surfaceContainerLowest,
            "surfaceContainerLow" to cs.surfaceContainerLow,
            "surfaceContainer" to cs.surfaceContainer,
            "surfaceContainerHigh" to cs.surfaceContainerHigh,
            "surfaceContainerHighest" to cs.surfaceContainerHighest,
            "secondaryContainer" to cs.secondaryContainer,
            "outline" to cs.outline,
            "outlineVariant" to cs.outlineVariant,
            "inverseSurface" to cs.inverseSurface,
        )
        for ((role, color) in neutralTokens) {
            val chroma = max(color.red, max(color.green, color.blue)) - min(color.red, min(color.green, color.blue))
            assertTrue(
                "$schemeName.$role chroma %.4f exceeded neutral ceiling (20/255)".format(chroma),
                chroma <= NEUTRAL_CHROMA_CEILING,
            )
        }
    }

    @Test
    fun lightAndDarkSchemesContainZeroM3BaselinePurple() {
        assertZeroPurpleLeak("Light", AegisLightColorScheme)
        assertZeroPurpleLeak("Dark", AegisDarkColorScheme)
    }

    @Test
    fun lightAndDarkCriticalPairsPassWcag21AA() {
        assertContrastMatrix("Light", AegisLightColorScheme, AegisLightSemanticColors)
        assertContrastMatrix("Dark", AegisDarkColorScheme, AegisDarkSemanticColors)
    }

    @Test
    fun lightAndDarkNeutralSurfacesRespectChromaCeiling() {
        assertNeutralChromaCeiling("Light", AegisLightColorScheme)
        assertNeutralChromaCeiling("Dark", AegisDarkColorScheme)
    }

    @Test
    fun themeModeWireCodecAndVaultSettingsRoundtripCleanly() {
        assertEquals(AegisThemeMode.SYSTEM, AegisThemeMode.fromWire("system"))
        assertEquals(AegisThemeMode.LIGHT, AegisThemeMode.fromWire("light"))
        assertEquals(AegisThemeMode.DARK, AegisThemeMode.fromWire("dark"))
        assertEquals(AegisThemeMode.SYSTEM, AegisThemeMode.fromWire(null))
        assertEquals(AegisThemeMode.SYSTEM, AegisThemeMode.fromWire("neon_cyberpunk"))

        for (mode in AegisThemeMode.entries) {
            val settings = VaultSettings(
                screenOffFreezeDelaySec = 120,
                bootAutoStartEnabled = true,
                themeMode = mode.wireValue,
            )
            val encoded = AegisJson.encodeToString(settings)
            assertTrue("Expected themeMode serialized in JSON", encoded.contains("\"themeMode\""))
            assertEquals(settings, AegisJson.decodeFromString<VaultSettings>(encoded))
        }

        // Legacy settings.json without themeMode field defaults cleanly to "system"
        val legacy = AegisJson.decodeFromString<VaultSettings>(
            """{"screenOffFreezeDelaySec": 300, "bootAutoStartEnabled": false}""",
        )
        assertEquals("system", legacy.themeMode)

        // InstanceVault persistence across reloads
        val paths = VaultPaths(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
        val vault1 = InstanceVault(paths)
        assertEquals("system", vault1.getThemeMode())
        vault1.setThemeMode("light")
        assertEquals("light", InstanceVault(paths).getThemeMode())
        vault1.setThemeMode("dark")
        assertEquals("dark", InstanceVault(paths).getThemeMode())
        vault1.setThemeMode("invalid_value")
        assertEquals("system", InstanceVault(paths).getThemeMode())
    }
}
