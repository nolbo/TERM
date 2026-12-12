package dev.terminal.designlab

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.materialkolor.hct.Hct

/*
 * TERM palette — a blue-primary scheme built directly in HCT.
 *
 * Material's tonal-spot schemes derive secondary, neutral and container tones at low chroma,
 * which is what made the old scheme read as grey. Here every key keeps an explicit, high chroma
 * and every role is sampled from it with Hct.from(hue, chroma, tone): the colour solver then
 * returns the most saturated colour that exists at that tone (gamut-limited, never desaturated
 * on purpose). Where the gamut caps chroma at the conventional tone, TERM moves the tone rather
 * than accept a pastel, and holds legibility by tone distance: every text pair is verified
 * (TermPaletteTest) at >= 4.5:1, and on-colour pairs land at >= 6:1.
 */

/** A palette key: hue and the chroma requested at every tone. */
@Immutable
data class PaletteKey(val name: String, val hue: Double, val chroma: Double) {
    fun tone(t: Double): Color = Color(Hct.from(hue, chroma, t).toInt())
    fun tone(t: Int): Color = tone(t.toDouble())
}

object TermKeys {
    /** Signature TERM blue (HCT hue 268): where blue keeps the most chroma at both tone 40 and 72. */
    val Primary = PaletteKey("Primary", 268.0, 80.0)
    /** A neighbouring, slightly greener blue: secondary surfaces (nav indicator, tonal buttons) stay blue-family. */
    val Secondary = PaletteKey("Secondary", 248.0, 48.0)
    /** Aqua, the terminal accent; distinct enough from blue to mark a second meaning. */
    val Tertiary = PaletteKey("Tertiary", 190.0, 52.0)
    val Error = PaletteKey("Error", 25.0, 84.0)
    /** Neutrals are tinted with the primary hue — surfaces read blue-black / blue-white, not grey. */
    val Neutral = PaletteKey("Neutral", 266.0, 10.0)
    val NeutralVariant = PaletteKey("Neutral variant", 266.0, 18.0)
    /** Extended semantic keys outside Material's roles. */
    val Success = PaletteKey("Success", 150.0, 56.0)
    val Warning = PaletteKey("Warning", 75.0, 64.0)

    val Core = listOf(Primary, Secondary, Tertiary, Error, Neutral, NeutralVariant)
    val Extended = listOf(Success, Warning)
    val Tones = listOf(0, 4, 10, 20, 30, 40, 50, 60, 70, 80, 90, 95, 99, 100)
}

private val P = TermKeys.Primary
private val S = TermKeys.Secondary
private val T = TermKeys.Tertiary
private val E = TermKeys.Error
private val N = TermKeys.Neutral
private val NV = TermKeys.NeutralVariant

/**
 * Dark: in sRGB every blue tops out near chroma 35 at tone 80, the usual dark-theme accent tone,
 * which is why dark blues look pastel. TERM lowers the accents to tone 72-76 (chroma ~48-50) and
 * darkens on-accent text to tone 15 so contrast stays above 6:1. Containers sit at tone 30, where
 * blue holds chroma ~53, with tone-92 text on them (>= 7:1).
 */
val TermDarkScheme: ColorScheme = darkColorScheme(
    primary = P.tone(72), onPrimary = P.tone(15), primaryContainer = P.tone(30), onPrimaryContainer = P.tone(92),
    inversePrimary = P.tone(40),
    secondary = S.tone(76), onSecondary = S.tone(15), secondaryContainer = S.tone(30), onSecondaryContainer = S.tone(92),
    tertiary = T.tone(80), onTertiary = T.tone(15), tertiaryContainer = T.tone(30), onTertiaryContainer = T.tone(92),
    error = E.tone(80), onError = E.tone(20), errorContainer = E.tone(30), onErrorContainer = E.tone(92),
    background = N.tone(6), onBackground = N.tone(92),
    surface = N.tone(6), onSurface = N.tone(92), surfaceVariant = NV.tone(30), onSurfaceVariant = NV.tone(82),
    surfaceTint = P.tone(72), inverseSurface = N.tone(90), inverseOnSurface = N.tone(20),
    surfaceDim = N.tone(6), surfaceBright = N.tone(24),
    surfaceContainerLowest = N.tone(4), surfaceContainerLow = N.tone(10), surfaceContainer = N.tone(12),
    surfaceContainerHigh = N.tone(17), surfaceContainerHighest = N.tone(22),
    outline = NV.tone(62), outlineVariant = NV.tone(30), scrim = Color.Black,
)

/**
 * Light: accents at tone 40, where blue reaches its most saturated sRGB colour (chroma ~62).
 * Blue containers move from Material's tone 90 (chroma ~23, nearly white) to tone 80-82
 * (chroma ~35-39) so they read as colour, with tone-15 text keeping >= 8:1.
 */
val TermLightScheme: ColorScheme = lightColorScheme(
    primary = P.tone(40), onPrimary = P.tone(100), primaryContainer = P.tone(80), onPrimaryContainer = P.tone(15),
    inversePrimary = P.tone(80),
    secondary = S.tone(40), onSecondary = S.tone(100), secondaryContainer = S.tone(82), onSecondaryContainer = S.tone(15),
    tertiary = T.tone(38), onTertiary = T.tone(100), tertiaryContainer = T.tone(86), onTertiaryContainer = T.tone(15),
    error = E.tone(40), onError = E.tone(100), errorContainer = E.tone(88), onErrorContainer = E.tone(18),
    background = N.tone(98), onBackground = N.tone(10),
    surface = N.tone(98), onSurface = N.tone(10), surfaceVariant = NV.tone(90), onSurfaceVariant = NV.tone(30),
    surfaceTint = P.tone(40), inverseSurface = N.tone(20), inverseOnSurface = N.tone(95),
    surfaceDim = N.tone(87), surfaceBright = N.tone(98),
    surfaceContainerLowest = N.tone(100), surfaceContainerLow = N.tone(96), surfaceContainer = N.tone(94),
    surfaceContainerHigh = N.tone(92), surfaceContainerHighest = N.tone(90),
    outline = NV.tone(48), outlineVariant = NV.tone(80), scrim = Color.Black,
)

/** Semantic roles Material does not define, mirrored for both themes. */
@Immutable
data class TermSemanticColors(
    val success: Color, val onSuccess: Color, val successContainer: Color, val onSuccessContainer: Color,
    val warning: Color, val onWarning: Color, val warningContainer: Color, val onWarningContainer: Color,
)

val TermDarkSemantic = TermSemanticColors(
    TermKeys.Success.tone(78), TermKeys.Success.tone(15), TermKeys.Success.tone(30), TermKeys.Success.tone(92),
    TermKeys.Warning.tone(80), TermKeys.Warning.tone(15), TermKeys.Warning.tone(30), TermKeys.Warning.tone(92),
)

val TermLightSemantic = TermSemanticColors(
    TermKeys.Success.tone(38), TermKeys.Success.tone(100), TermKeys.Success.tone(84), TermKeys.Success.tone(15),
    TermKeys.Warning.tone(42), TermKeys.Warning.tone(100), TermKeys.Warning.tone(84), TermKeys.Warning.tone(15),
)

val LocalTermSemantic = staticCompositionLocalOf { TermDarkSemantic }
val LocalTermDark = staticCompositionLocalOf { true }

/** WCAG 2.x contrast ratio. */
fun contrast(a: Color, b: Color): Double {
    val la = a.luminance().toDouble(); val lb = b.luminance().toDouble()
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}

/** Measured HCT chroma of a resolved colour, used to show that saturation survives each role. */
fun chromaOf(c: Color): Double = Hct.fromInt(
    (((c.alpha * 255).toInt() shl 24) or ((c.red * 255).toInt() shl 16) or ((c.green * 255).toInt() shl 8) or (c.blue * 255).toInt()),
).chroma

/** Foreground/background pairs that carry text, with the contrast each must meet. */
data class RolePair(val name: String, val fg: (ColorScheme) -> Color, val bg: (ColorScheme) -> Color, val min: Double = 4.5)

val TextRolePairs = listOf(
    RolePair("onPrimary / primary", { it.onPrimary }, { it.primary }),
    RolePair("onPrimaryContainer / primaryContainer", { it.onPrimaryContainer }, { it.primaryContainer }),
    RolePair("onSecondary / secondary", { it.onSecondary }, { it.secondary }),
    RolePair("onSecondaryContainer / secondaryContainer", { it.onSecondaryContainer }, { it.secondaryContainer }),
    RolePair("onTertiary / tertiary", { it.onTertiary }, { it.tertiary }),
    RolePair("onTertiaryContainer / tertiaryContainer", { it.onTertiaryContainer }, { it.tertiaryContainer }),
    RolePair("onError / error", { it.onError }, { it.error }),
    RolePair("onErrorContainer / errorContainer", { it.onErrorContainer }, { it.errorContainer }),
    RolePair("onSurface / surface", { it.onSurface }, { it.surface }),
    RolePair("onSurface / surfaceContainerHighest", { it.onSurface }, { it.surfaceContainerHighest }),
    RolePair("onSurfaceVariant / surfaceContainerHigh", { it.onSurfaceVariant }, { it.surfaceContainerHigh }),
    RolePair("primary / surface (텍스트·아이콘)", { it.primary }, { it.surface }),
    RolePair("primary / surfaceContainerHigh", { it.primary }, { it.surfaceContainerHigh }),
    RolePair("tertiary / surface", { it.tertiary }, { it.surface }),
    RolePair("error / surface", { it.error }, { it.surface }),
    RolePair("outline / surface (비텍스트)", { it.outline }, { it.surface }, min = 3.0),
)
