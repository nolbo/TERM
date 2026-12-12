package dev.terminal.designlab

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import com.materialkolor.hct.Hct
import kotlin.math.exp
import kotlin.math.max

/*
 * TERM Glow — the gradient style.
 *
 * A TERM gradient is light, not a two-colour blend: one continuous field with no visible rings.
 * It is described as four qualities, but they are blended functions, never separate zones:
 *  - inner lift: the centre is the same hue a few tones brighter, fading on a wide gaussian;
 *  - halo: the body of the light, opacity exp(-3x²) so it has no edge;
 *  - fringe: towards the rim the hue drifts to a neighbour of the main hue (about -22°),
 *    derived from the main colour so it always belongs to it;
 *  - grain: ~3 % film grain against banding.
 * Every colour comes from a single (hue, chroma) key, so any main colour yields a harmonious light.
 * Glow is reserved for moments meant to leave an impression (launch, a completed install,
 * first run). It never sits behind ordinary cards or ordinary screens.
 */

/** A light derived from one hue/chroma key. */
@Immutable
data class GlowLight(val hue: Double, val chroma: Double, val intensity: Float, val fringeShift: Double = -22.0) {
    private fun c(h: Double, ch: Double, t: Double) = Color(Hct.from(h, ch, t).toInt())
    fun halo(dark: Boolean) = c(hue, chroma, if (dark) 62.0 else 80.0)
    fun lift(dark: Boolean) = c(hue, chroma * 0.8, 74.0)
    fun fringe(dark: Boolean) = c(hue + fringeShift, chroma, if (dark) 64.0 else 84.0)
}

object GlowLights {
    /** The brand light: TERM blue. */
    val Brand = GlowLight(TermKeys.Primary.hue, 64.0, 0.34f)
    /** A completed task: the brand light's neighbour towards azure, still one family. */
    val Complete = GlowLight(TermKeys.Secondary.hue, 52.0, 0.32f)
    /** The rim light that pairs with a key light: the same key pushed further along its fringe. */
    fun rimOf(key: GlowLight) = GlowLight(key.hue + key.fringeShift * 1.6, key.chroma * 0.85, key.intensity * 0.55f, key.fringeShift)
}

/** Qualities to include — the colour page switches them off one at a time to explain the field. */
@Immutable
data class GlowLayers(val lift: Boolean = true, val halo: Boolean = true, val fringe: Boolean = true, val grain: Boolean = true)

/**
 * Radial stops sampled densely from continuous functions, so no boundary is ever visible:
 * opacity exp(-3x²); colour = halo, lifted towards a brighter same-hue tone by exp(-x²/0.09) at the
 * centre, and drifting to the fringe hue by smoothstep(0.2, 1, x) towards the rim.
 */
fun glowStops(light: GlowLight, dark: Boolean, layers: GlowLayers = GlowLayers(), scale: Float = 1f): Array<Pair<Float, Color>> {
    val n = 40
    val halo = light.halo(dark); val lift = light.lift(dark); val fringe = light.fringe(dark)
    return Array(n + 1) { i ->
        val x = i / n.toFloat()
        val inner = if (layers.lift) exp(-x * x / 0.09f) else 0f
        val drift = if (layers.fringe) smoothstep(0.2f, 1f, x) else 0f
        val color = lerp(lerp(halo, lift, inner * 0.7f), fringe, drift)
        val body = if (layers.halo) exp(-3f * x * x) else exp(-x * x / 0.05f)
        val alpha = light.intensity * scale * body * (1f + 0.25f * inner)
        x to color.copy(alpha = if (i == n) 0f else alpha.coerceIn(0f, 1f))
    }
}

/** One elongated light at [center], [radius] along its long axis, stretched along [angle]. */
fun DrawScope.drawLight(center: Offset, radius: Float, light: GlowLight, dark: Boolean, layers: GlowLayers = GlowLayers(),
                        stretch: Float = 1.45f, angle: Float = 45f, scale: Float = 1f) {
    val brush = Brush.radialGradient(*glowStops(light, dark, layers, scale), center = center, radius = radius / stretch)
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
            (rnd.nextInt(256) shl 24) or (v shl 16) or (v shl 8) or v
        }
        Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
}

fun DrawScope.drawGrain(alpha: Float) {
    drawRect(ShaderBrush(ImageShader(Grain.bitmap, TileMode.Repeated, TileMode.Repeated)), alpha = alpha)
}

/** The light field: a key light bleeding in from the top-start corner and its rim light from the bottom-end. */
fun DrawScope.drawGlowField(key: GlowLight, dark: Boolean, layers: GlowLayers = GlowLayers(), strength: Float = 1f) {
    if (strength <= 0.001f) return
    val d = max(size.width, size.height)
    drawLight(Offset(size.width * 0.12f, size.height * 0.02f), d * 1.05f, key, dark, layers, scale = strength)
    drawLight(Offset(size.width * 0.98f, size.height * 1.0f), d * 0.75f, GlowLights.rimOf(key), dark, layers, scale = strength)
    if (layers.grain) drawGrain((if (dark) 0.035f else 0.025f) * strength.coerceAtMost(1f))
}

/**
 * Impression-moment background. Apply only to a screen root at a moment meant to be remembered
 * (launch, completion, first run). When [visible] turns on, the light rises slowly and once.
 */
@Composable
fun Modifier.glowBackground(light: GlowLight = GlowLights.Brand, visible: Boolean = true, dark: Boolean = LocalTermDark.current): Modifier {
    val strength by animateFloatAsState(if (visible) 1f else 0f, spring(dampingRatio = 1f, stiffness = 60f), label = "glow")
    return drawBehind { drawGlowField(light, dark, strength = strength) }
}

/** Plain gradients with the same colour, for the comparison on the colour page. */
fun plainLinear(size: Size, light: GlowLight, dark: Boolean): Brush =
    Brush.linearGradient(listOf(light.halo(dark).copy(alpha = light.intensity), Color.Transparent), Offset.Zero, Offset(size.width, size.height))

fun plainRadial(size: Size, light: GlowLight, dark: Boolean): Brush =
    Brush.radialGradient(listOf(light.halo(dark).copy(alpha = light.intensity), Color.Transparent), Offset(size.width * 0.12f, 0f), max(size.width, size.height) * 0.85f)
