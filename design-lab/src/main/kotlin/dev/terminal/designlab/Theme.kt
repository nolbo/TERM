package dev.terminal.designlab

import android.content.Context
import android.graphics.fonts.Font as PlatformFont
import android.graphics.fonts.FontFamily as PlatformFontFamily
import android.graphics.fonts.FontStyle as PlatformFontStyle
import android.graphics.Typeface
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import kotlin.math.cos
import kotlin.math.sin

/*
 * TERM Cell design language — token layer.
 *
 * Layer 1 is unchanged Material 3 Expressive: the product's explicit dark colour scheme,
 * Google Sans type scale, default Shapes and MotionScheme.expressive().
 * Layer 2 (this file's Term* objects) adds what M3 does not know about TERM:
 * the icon's cell geometry, a small gradient vocabulary, and named cell motions.
 */

/** The shipping product's achromatic dark scheme, kept only to compare against the TERM palette. */
val LegacyDarkColors = darkColorScheme(
    primary = Color(0xFFF1F3F5), onPrimary = Color(0xFF111418),
    primaryContainer = Color(0xFF30343A), onPrimaryContainer = Color(0xFFF1F3F5),
    inversePrimary = Color(0xFF5F6368),
    secondary = Color(0xFFC5C7CC), onSecondary = Color(0xFF2E3035),
    secondaryContainer = Color(0xFF44474D), onSecondaryContainer = Color(0xFFE1E2E7),
    tertiary = Color(0xFFADC6FF), onTertiary = Color(0xFF002E69),
    tertiaryContainer = Color(0xFF234573), onTertiaryContainer = Color(0xFFD7E3FF),
    background = Color(0xFF0C0E11), onBackground = Color(0xFFE3E2E6),
    surface = Color(0xFF0C0E11), onSurface = Color(0xFFE3E2E6),
    surfaceVariant = Color(0xFF45474D), onSurfaceVariant = Color(0xFFC5C6CC),
    surfaceTint = Color(0xFFF1F3F5),
    inverseSurface = Color(0xFFE3E2E6), inverseOnSurface = Color(0xFF303034),
    surfaceContainer = Color(0xFF181C21), surfaceContainerHigh = Color(0xFF22272D),
    surfaceContainerHighest = Color(0xFF2D3238), surfaceContainerLow = Color(0xFF13171B),
    surfaceContainerLowest = Color(0xFF070A0D), surfaceBright = Color(0xFF353A40),
    surfaceDim = Color(0xFF0C0E11),
    outline = Color(0xFF8F9096), outlineVariant = Color(0xFF45474D),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    scrim = Color(0xFF000000),
)

/** Named colours outside the M3 roles. Blue stays reserved for meaningful state. */
object TermColors {
    val IconBackground = Color(0xFF0B0C0E)
    val Glyph = Color(0xFFE3E4E8)
    val StatusBlue = Color(0xFF8AB4F8)
    val StatusBlueContainer = Color(0xFF193B68)
    val Ice = Color(0xFFBFD3FF)
    val Aqua = Color(0xFF7DE2D1)
    val Phosphor = Color(0xFF00FFA1)
    val Ember = Color(0xFFFF8400)
    val Rose = Color(0xFFFF0062)
    val Violet = Color(0xFFB04DFF)
    val Coral = Color(0xFFFF8A65)
}

/**
 * Icon geometry, normalised to one cell (c = 1). Measured from art/app-icon.svg:
 * cell 11.38u, corner 2.28u (0.2c), diagonal pitch 10.24u (0.9c) which leaves a 0.1c
 * corner overlap, and 1.14u (0.1c) concave fillets where two cells meet.
 */
object TermCell {
    const val Corner = 0.2f
    const val Pitch = 0.9f
    const val Overlap = 0.1f
    const val Fillet = 0.1f
    /** A dot is a cell whose straight edges have retracted: the four corners meet. */
    const val Dot = Corner * 2f
    const val GlyphWidth = 5.8f
    const val GlyphHeight = 4.6f
    /** Chevron cells (column, row) in prompt order. */
    val Chevron = listOf(0 to 0, 1 to 1, 2 to 2, 1 to 3, 0 to 4)
}

/** Gradient vocabulary: screen backgrounds and brand marks only. Components stay solid. */
enum class TermGradient(val label: String, val stops: List<Color>, val role: String) {
    Prompt("Prompt", listOf(Color(0xFFF1F3F5), TermKeys.Primary.tone(86), TermKeys.Primary.tone(68)),
        "브랜드 마크 전용 — 실행 화면과 아이콘"),
    Signal("Signal", listOf(TermKeys.Primary.tone(70), TermKeys.Tertiary.tone(78)),
        "상태 — 진행 중인 화면의 ambient 배경 색"),
    Ember("Ember", listOf(TermKeys.Error.tone(78), TermKeys.Warning.tone(76)),
        "상태 — 오류 화면의 ambient 배경 색"),
    // Channel badges keep each channel's hue but drop its neon chroma: low-saturation,
    // near-equal lightness stops so a badge reads as a tint, not a highlight.
    Stable("Stable", listOf(Color(0xFFE3E4E8), Color(0xFFB4BAC3)), "정식 채널 아이콘 마크"),
    Debug("Debug", listOf(Color(0xFFA9D8C4), Color(0xFF8DB7C2)), "main/debug 채널 아이콘 마크"),
    Preview("Preview", listOf(Color(0xFFE6BE9C), Color(0xFFCB9E92)), "프리릴리즈 채널 아이콘 마크"),
    Dev("Dev", listOf(Color(0xFFDDA3B4), Color(0xFFA9A0CC)), "dev/debug 채널 아이콘 마크");

    /** Gradients run along the prompt's flow: 135° (top-start to bottom-end) by default. */
    fun brush(size: Size, angleDegrees: Float = 135f, origin: Offset = Offset.Zero): Brush {
        val radians = Math.toRadians((angleDegrees - 90f).toDouble())
        val dx = cos(radians).toFloat(); val dy = sin(radians).toFloat()
        val half = (kotlin.math.abs(dx * size.width) + kotlin.math.abs(dy * size.height)) / 2f
        val center = origin + Offset(size.width / 2f, size.height / 2f)
        return Brush.linearGradient(stops, center - Offset(dx * half, dy * half), center + Offset(dx * half, dy * half))
    }

    fun horizontal(): Brush = Brush.horizontalGradient(stops)
}

/** Ambient wash: the only gradient allowed on large surfaces, capped at 8 % alpha. */
fun ambientWash(size: Size, color: Color = TermKeys.Primary.tone(70), alpha: Float = 0.08f): Brush =
    Brush.radialGradient(
        listOf(color.copy(alpha = alpha.coerceAtMost(0.08f)), Color.Transparent),
        center = Offset(size.width * 0.15f, 0f),
        radius = size.maxDimension * 0.9f,
    )

/**
 * Named cell motions. Values are Material 3 Expressive spring tokens
 * (spatial: 0.8/380 default, 0.6/800 fast, 0.8/200 slow; effects: critically damped),
 * chosen per gesture so the brand motion never invents a parallel physics.
 */
object TermMotion {
    /** Cells approach and fuse: default spatial, a slight settle when the joint closes. */
    fun <T> link(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.8f, stiffness = 380f)
    /** A joint releases: fast spatial, decisive. */
    fun <T> breakApart(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.6f, stiffness = 800f)
    /** Dot to cell: corners part and edges grow; a soft settle (≈2 % overshoot), never a bounce. */
    fun <T> bloom(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.78f, stiffness = 300f)
    /** Cell to dot: edges retract and the corners meet; critically damped, slightly quicker than bloom. */
    fun <T> collapse(): FiniteAnimationSpec<T> = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)
    /** Colour and gradient changes: default effects. */
    fun <T> tint(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 1600f)
    /** Delay between neighbouring cells along the prompt path. */
    const val StaggerMillis = 35
}

val LocalMonoFamily = staticCompositionLocalOf<FontFamily> { FontFamily.Monospace }

private object LabFonts {
    private var sans: Typeface? = null

    @Synchronized
    fun sans(context: Context): Typeface = sans ?: run {
        fun family(res: Int, weights: IntProgression): PlatformFontFamily {
            val base = PlatformFont.Builder(context.resources, res).build()
            val fonts = weights.map { w ->
                PlatformFont.Builder(base).setWeight(w).setSlant(PlatformFontStyle.FONT_SLANT_UPRIGHT)
                    .setFontVariationSettings("'wght' $w").build()
            }
            return PlatformFontFamily.Builder(fonts.first()).apply { fonts.drop(1).forEach(::addFont) }.build()
        }
        Typeface.CustomFallbackBuilder(family(R.font.google_sans_regular, 400..700 step 100))
            .addCustomFallback(family(R.font.pretendard_variable, 400..700 step 100))
            .setStyle(PlatformFontStyle(400, PlatformFontStyle.FONT_SLANT_UPRIGHT))
            .setSystemFallback("sans-serif")
            .build().also { sans = it }
    }
}

private class LabSansFont(override val weight: FontWeight) : AndroidFont(
    loadingStrategy = FontLoadingStrategy.Blocking,
    typefaceLoader = object : TypefaceLoader {
        override fun loadBlocking(context: Context, font: AndroidFont): Typeface =
            Typeface.create(LabFonts.sans(context), font.weight.weight, false)
        override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface = loadBlocking(context, font)
    },
    variationSettings = FontVariation.Settings(),
) {
    override val style: FontStyle = FontStyle.Normal
}

private val LabSansFamily = FontFamily((400..700 step 100).map { LabSansFont(FontWeight(it)) })

private val LabMonoFamily = FontFamily((300..800 step 100).map {
    Font(resId = R.font.google_sans_code_regular, weight = FontWeight(it), style = FontStyle.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(it)))
})

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LabTheme(dark: Boolean = true, content: @Composable () -> Unit) {
    val typography = remember { Typography(fontFamily = LabSansFamily) }
    CompositionLocalProvider(
        LocalMonoFamily provides LabMonoFamily,
        LocalTermDark provides dark,
        LocalTermSemantic provides if (dark) TermDarkSemantic else TermLightSemantic,
    ) {
        MaterialExpressiveTheme(
            colorScheme = if (dark) TermDarkScheme else TermLightScheme,
            motionScheme = MotionScheme.expressive(),
            typography = typography,
            shapes = Shapes(),
            content = content,
        )
    }
}

/** Terminal chrome follows the canvas, which is dark regardless of the app theme (as in the product). */
@Composable
fun TerminalChromeTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TermDarkScheme, typography = MaterialTheme.typography, content = content)
}
