package dev.terminal.designlab

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import kotlin.math.exp
import kotlin.math.max

/*
 * TERM Glow — the gradient style.
 *
 * A TERM gradient is not a blend between two colours; it is light. Each one is built from the same
 * four layers a real light source leaves on a dark screen or a lens:
 *  1. core   — a small, pale, almost-white centre (the source itself);
 *  2. halo   — the saturated body of the light, falling off on a gaussian curve, not linearly;
 *  3. fringe — at the rim the hue drifts (blue → aqua, red → amber), the halation of real optics;
 *  4. grain  — a ~3 % film grain that keeps low-alpha falloffs from banding on 8-bit panels.
 * Sources are elongated along the prompt's 135° flow and anchored to a corner or to the mark,
 * never floating mid-screen. Glow belongs only to screen backgrounds and the brand mark.
 */

/** Colours of one light: core, halo and fringe, plus its peak opacity. */
@Immutable
data class GlowTone(val core: Color, val halo: Color, val fringe: Color, val intensity: Float)

object GlowTones {
    fun key(dark: Boolean) = if (dark) GlowTone(TermKeys.Primary.tone(94), TermKeys.Primary.tone(64), TermKeys.Tertiary.tone(70), 0.38f)
    else GlowTone(TermKeys.Primary.tone(70), TermKeys.Primary.tone(78), TermKeys.Tertiary.tone(82), 0.32f)

    fun rim(dark: Boolean) = if (dark) GlowTone(TermKeys.Tertiary.tone(90), TermKeys.Tertiary.tone(62), TermKeys.Primary.tone(58), 0.22f)
    else GlowTone(TermKeys.Tertiary.tone(74), TermKeys.Tertiary.tone(82), TermKeys.Primary.tone(84), 0.22f)

    fun alert(dark: Boolean) = if (dark) GlowTone(TermKeys.Error.tone(94), TermKeys.Error.tone(62), TermKeys.Warning.tone(70), 0.38f)
    else GlowTone(TermKeys.Error.tone(68), TermKeys.Error.tone(78), TermKeys.Warning.tone(82), 0.30f)
}

/** Which layers to draw — the colour page toggles them to show the anatomy. */
@Immutable
data class GlowLayers(val core: Boolean = true, val halo: Boolean = true, val fringe: Boolean = true, val grain: Boolean = true)

/**
 * Radial stops for one light. Opacity follows exp(-3.4 x²) (a gaussian, so there is no visible edge);
 * colour runs core → halo by 12 % of the radius and halo → fringe from 40 % outwards, with the
 * fringe lifted so the hue shift reads at the rim.
 */
fun glowStops(tone: GlowTone, layers: GlowLayers = GlowLayers(), scale: Float = 1f): Array<Pair<Float, Color>> {
    val n = 16
    return Array(n + 1) { i ->
        val x = i / n.toFloat()
        val falloff = exp(-3.4f * x * x)
        val color = when {
            x < 0.12f -> if (layers.core) lerp(tone.core, tone.halo, x / 0.12f) else tone.halo
            x < 0.4f -> tone.halo
            else -> if (layers.fringe) lerp(tone.halo, tone.fringe, ((x - 0.4f) / 0.45f).coerceAtMost(1f)) else tone.halo
        }
        val lift = if (layers.fringe && x > 0.4f) 1f + 1.4f * (x - 0.4f) else 1f
        val coreBoost = if (layers.core && x < 0.12f) 1f + 0.5f * (1f - x / 0.12f) else 1f
        val haloOn = if (layers.halo) 1f else if (x < 0.12f) 1f else 0f
        val alpha = (tone.intensity * scale * falloff * lift * coreBoost * haloOn).coerceIn(0f, 1f)
        x to color.copy(alpha = if (i == n) 0f else alpha)
    }
}

/** One elongated light: centred at [center], [radius] along its long axis, stretched along [angle]. */
fun DrawScope.drawLight(center: Offset, radius: Float, tone: GlowTone, layers: GlowLayers = GlowLayers(),
                        stretch: Float = 1.45f, angle: Float = 45f, scale: Float = 1f) {
    val brush = Brush.radialGradient(*glowStops(tone, layers, scale), center = center, radius = radius / stretch)
    withTransform({ rotate(angle, center); scale(stretch, 1f, center) }) {
        drawCircle(brush, radius / stretch, center)
    }
}

/** Tileable film grain, generated once per process. */
private object Grain {
    val bitmap: ImageBitmap by lazy {
        val size = 128
        val rnd = java.util.Random(0x7E12)
        val pixels = IntArray(size * size) {
            val v = if (rnd.nextBoolean()) 255 else 0
            val a = rnd.nextInt(256)
            (a shl 24) or (v shl 16) or (v shl 8) or v
        }
        Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
}

fun DrawScope.drawGrain(alpha: Float) {
    drawRect(ShaderBrush(ImageShader(Grain.bitmap, TileMode.Repeated, TileMode.Repeated)), alpha = alpha)
}

/**
 * The screen light field: a key light bleeding in from the top-start corner and a faint aqua rim
 * light from the bottom-end, plus grain. [key] defaults to the idle blue; state swaps it.
 */
fun DrawScope.drawGlowField(key: GlowTone, rim: GlowTone, layers: GlowLayers = GlowLayers(), strength: Float = 1f, dark: Boolean = true) {
    val d = max(size.width, size.height)
    // Key light just inside the top-start corner so its pale core is glimpsed; rim light from the bottom-end.
    drawLight(Offset(size.width * 0.14f, size.height * 0.03f), d * 1.05f, key, layers, scale = strength)
    drawLight(Offset(size.width * 0.96f, size.height * 1.0f), d * 0.72f, rim, layers, scale = strength)
    if (layers.grain) drawGrain(if (dark) 0.035f else 0.025f)
}

/**
 * Screen background glow. Use on a screen root only, never on a component. [state] swaps the key
 * light's colour (blue idle/active, red-amber error) and only animates when the state changes.
 */
@Composable
fun Modifier.glowBackground(state: SurfaceState = SurfaceState.Idle, dark: Boolean = LocalTermDark.current): Modifier {
    val target = if (state == SurfaceState.Error) GlowTones.alert(dark) else GlowTones.key(dark)
    val core by animateColorAsState(target.core, TermMotion.tint(), label = "glowCore")
    val halo by animateColorAsState(target.halo, TermMotion.tint(), label = "glowHalo")
    val fringe by animateColorAsState(target.fringe, TermMotion.tint(), label = "glowFringe")
    val strength by animateFloatAsState(if (state == SurfaceState.Idle) 0.75f else 1.15f, TermMotion.tint(), label = "glowStrength")
    val rim = GlowTones.rim(dark)
    return drawBehind {
        drawGlowField(GlowTone(core, halo, fringe, target.intensity), rim, strength = strength, dark = dark)
    }
}

/**
 * Brand-mark bloom: the mark's light bleeds past its edges. Two blurred copies sit under the sharp
 * glyph — blue nudged towards top-start, aqua towards bottom-end — so the bleed carries the same
 * halation fringe as the screen light. [intensity] 0..1 lets the light come on as cells join.
 */
@Composable
fun BloomGlyph(
    modifier: Modifier,
    state: GlyphState,
    intensity: Float = 1f,
    drawScale: Float = 1f,
    content: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier) {
        Canvas(
            Modifier.matchParentSize().graphicsLayer {
                val r = size.minDimension * 0.07f
                renderEffect = BlurEffect(r, r, TileMode.Decal)
                alpha = intensity.coerceIn(0f, 1f)
            },
        ) {
            val layout = glyphLayout(1.0f)
            val nudge = layout.unit * 0.12f
            withTransform({ scale(drawScale, drawScale, center) }) {
                translate(-nudge, -nudge) { drawPromptGlyph(state, SolidColor(TermKeys.Primary.tone(70).copy(alpha = 0.9f)), layout) }
                translate(nudge, nudge) { drawPromptGlyph(state, SolidColor(TermKeys.Tertiary.tone(76).copy(alpha = 0.55f)), layout) }
            }
        }
        Canvas(Modifier.matchParentSize()) {
            val layout = glyphLayout(1.0f)
            withTransform({ scale(drawScale, drawScale, center) }) {
                drawPromptGlyph(state, TermGradient.Prompt.brush(layout.size, origin = layout.origin), layout)
            }
        }
        content()
    }
}

/** Plain gradients with the same colours, for the comparison on the colour page. */
fun plainLinear(size: Size, tone: GlowTone): Brush =
    Brush.linearGradient(listOf(tone.halo.copy(alpha = tone.intensity), Color.Transparent), Offset.Zero, Offset(size.width, size.height))

fun plainRadial(size: Size, tone: GlowTone): Brush =
    Brush.radialGradient(listOf(tone.halo.copy(alpha = tone.intensity), Color.Transparent), Offset(size.width * 0.08f, 0f), max(size.width, size.height) * 0.85f)
