package dev.terminal.app.ui

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.materialkolor.hct.Hct
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/*
 * TERM Cell design system — product foundations (see docs/TERM_CELL_DESIGN.md).
 * Colour: a blue-primary scheme built in HCT so chroma survives every role.
 * Glow: the TERM gradient, reserved for impression moments (no-session screen, onboarding).
 * Cells: the icon's rounded-square geometry, used by the loading indicator.
 */

// ---------------------------------------------------------------- palette

/** A palette key: hue and requested chroma; [tone] returns the most saturated colour at that tone. */
internal data class TermPaletteKey(val hue: Double, val chroma: Double) {
    fun tone(t: Int): Color = Color(Hct.from(hue, chroma, t.toDouble()).toInt())
}

internal object TermKeys {
    val Primary = TermPaletteKey(268.0, 80.0)
    val Secondary = TermPaletteKey(248.0, 48.0)
    val Tertiary = TermPaletteKey(190.0, 52.0)
    val Error = TermPaletteKey(25.0, 84.0)
    /** Neutrals carry only a trace of the primary hue: surfaces read near-black with a cool cast. */
    val Neutral = TermPaletteKey(266.0, 6.0)
    val NeutralVariant = TermPaletteKey(266.0, 12.0)
}

/**
 * The TERM dark scheme. sRGB blue tops out near chroma 35 at Material's usual dark accent tone 80,
 * so accents sit at tone 72-76 (chroma ~45-48) with tone-15 on-colours; containers sit deep at
 * tone 24-25 with tone-92 text. Surfaces are near black (background tone 2, containers 1-13).
 * Every text pair stays >= 4.5:1 (UiModelsTest).
 */
internal fun termDarkColorScheme(): ColorScheme {
    val p = TermKeys.Primary; val s = TermKeys.Secondary; val t = TermKeys.Tertiary
    val e = TermKeys.Error; val n = TermKeys.Neutral; val nv = TermKeys.NeutralVariant
    return darkColorScheme(
        primary = p.tone(72), onPrimary = p.tone(15), primaryContainer = p.tone(25), onPrimaryContainer = p.tone(92),
        inversePrimary = p.tone(40),
        secondary = s.tone(76), onSecondary = s.tone(15), secondaryContainer = s.tone(24), onSecondaryContainer = s.tone(92),
        tertiary = t.tone(80), onTertiary = t.tone(15), tertiaryContainer = t.tone(24), onTertiaryContainer = t.tone(92),
        error = e.tone(80), onError = e.tone(20), errorContainer = e.tone(25), onErrorContainer = e.tone(92),
        // Near-black surfaces: the screen sits at tone 2 and containers step up in small increments
        // (1/4/6/9/13), so the whole UI reads dark while each level stays distinguishable.
        background = n.tone(2), onBackground = n.tone(92),
        surface = n.tone(2), onSurface = n.tone(92), surfaceVariant = nv.tone(20), onSurfaceVariant = nv.tone(78),
        surfaceTint = p.tone(72), inverseSurface = n.tone(90), inverseOnSurface = n.tone(20),
        surfaceDim = n.tone(2), surfaceBright = n.tone(17),
        surfaceContainerLowest = n.tone(1), surfaceContainerLow = n.tone(4), surfaceContainer = n.tone(6),
        surfaceContainerHigh = n.tone(9), surfaceContainerHighest = n.tone(13),
        outline = nv.tone(56), outlineVariant = nv.tone(20), scrim = Color.Black,
    )
}

/**
 * The TERM light scheme: the same keys at Material's light tones. Accents sit at tone 40 with white
 * on-colours, containers at tone 90 with tone-10 text; surfaces are near white with the cool
 * neutral cast (background tone 98, containers 100/96/94/92/90). Text pairs stay >= 4.5:1.
 */
internal fun termLightColorScheme(): ColorScheme {
    val p = TermKeys.Primary; val s = TermKeys.Secondary; val t = TermKeys.Tertiary
    val e = TermKeys.Error; val n = TermKeys.Neutral; val nv = TermKeys.NeutralVariant
    return lightColorScheme(
        primary = p.tone(40), onPrimary = p.tone(100), primaryContainer = p.tone(90), onPrimaryContainer = p.tone(10),
        inversePrimary = p.tone(72),
        secondary = s.tone(40), onSecondary = s.tone(100), secondaryContainer = s.tone(90), onSecondaryContainer = s.tone(10),
        tertiary = t.tone(40), onTertiary = t.tone(100), tertiaryContainer = t.tone(90), onTertiaryContainer = t.tone(10),
        error = e.tone(40), onError = e.tone(100), errorContainer = e.tone(90), onErrorContainer = e.tone(10),
        background = n.tone(98), onBackground = n.tone(10),
        surface = n.tone(98), onSurface = n.tone(10), surfaceVariant = nv.tone(90), onSurfaceVariant = nv.tone(30),
        surfaceTint = p.tone(40), inverseSurface = n.tone(20), inverseOnSurface = n.tone(95),
        surfaceDim = n.tone(87), surfaceBright = n.tone(98),
        surfaceContainerLowest = n.tone(100), surfaceContainerLow = n.tone(96), surfaceContainer = n.tone(94),
        surfaceContainerHigh = n.tone(92), surfaceContainerHighest = n.tone(90),
        outline = nv.tone(50), outlineVariant = nv.tone(80), scrim = Color.Black,
    )
}

// ---------------------------------------------------------------- glow

/** A light derived from one hue/chroma key; halo, inner lift and fringe all come from it. */
internal data class TermGlowLight(val hue: Double, val chroma: Double, val intensity: Float, val fringeShift: Double = -22.0) {
    private fun c(h: Double, ch: Double, t: Double) = Color(Hct.from(h, ch, t).toInt())
    // On the near-white light theme a tone-62 light at the dark theme's opacity washes out, so light
    // mode uses deeper, more saturated tones and more opacity; the hue relationships stay the same.
    fun halo(dark: Boolean) = if (dark) c(hue, chroma, 62.0) else c(hue, chroma + 10, 52.0)
    fun lift(dark: Boolean) = if (dark) c(hue, chroma * 0.8, 74.0) else c(hue, chroma, 60.0)
    fun fringe(dark: Boolean) = if (dark) c(hue + fringeShift, chroma, 64.0) else c(hue + fringeShift, chroma + 10, 56.0)
    fun opacity(dark: Boolean) = if (dark) intensity else intensity * 1.6f

    companion object {
        val Brand = TermGlowLight(TermKeys.Primary.hue, 64.0, 0.28f)
    }
}

/**
 * One continuous light sampled densely from smooth functions, so no ring is visible: opacity
 * (1-x²)²·exp(-1.5x²), which reaches zero at the rim with zero slope (a plain gaussian still has a
 * little opacity there, and cutting it to zero at the last stop drew a visible edge); colour lifted
 * towards a brighter same-hue tone near the centre and drifting to the neighbouring fringe hue
 * towards the rim.
 */
private fun glowStops(light: TermGlowLight, scale: Float, dark: Boolean): Array<Pair<Float, Color>> {
    val n = 40
    val halo = light.halo(dark); val lift = light.lift(dark); val fringe = light.fringe(dark)
    return Array(n + 1) { i ->
        val x = i / n.toFloat()
        val inner = exp(-x * x / 0.09f)
        val drift = smooth(0.2f, 1f, x)
        val color = lerp(lerp(halo, lift, inner * 0.7f), fringe, drift)
        val falloff = (1f - x * x) * (1f - x * x) * exp(-1.5f * x * x)
        val alpha = light.opacity(dark) * scale * falloff * (1f + 0.25f * inner)
        x to color.copy(alpha = if (i == n) 0f else alpha.coerceIn(0f, 1f))
    }
}

private fun smooth(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** An elongated light, stretched along the prompt's 135° flow. */
private fun DrawScope.drawLight(center: Offset, radius: Float, light: TermGlowLight, scale: Float, dark: Boolean,
    stretch: Float = 1.45f, angle: Float = 45f) {
    if (scale <= 0.001f || radius <= 0f) return
    val r = radius / stretch
    val brush = Brush.radialGradient(*glowStops(light, scale, dark), center = center, radius = r)
    withTransform({ rotate(angle, center); scale(stretch, 1f, center) }) { drawCircle(brush, r, center) }
}

/** Tileable film grain that keeps the low-alpha falloff from banding on 8-bit panels. */
private object TermGrain {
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

/**
 * Draws the impression-moment light: a single key light at the top-start corner. [key] (0..1) lets
 * it form: the light grows out of the corner while its intensity rises.
 */
internal fun DrawScope.drawTermGlow(light: TermGlowLight = TermGlowLight.Brand, key: Float = 1f, sweep: Float? = null,
    dark: Boolean = true) {
    val d = max(size.width, size.height)
    val rtl = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl
    val radius = d * 0.7f * (0.45f + 0.55f * key)
    if (sweep == null) {
        // One light at the top-start corner only; the bottom of the screen stays plain.
        drawLight(Offset(if (rtl) size.width * 0.96f else size.width * 0.04f, 0f), radius, light, key, dark)
    } else {
        // The light travels along the top edge: right corner -> spread over the whole top -> left
        // corner -> whole top -> right. cos() eases it into each corner; passing the middle it lies
        // flat and stretches across the top. It never moves down, so the bottom stays plain.
        val phase = 2.0 * PI * sweep
        val c = cos(phase).toFloat()
        val spread = (1f - c * c)
        drawLight(Offset(size.width * (0.5f + 0.46f * c), 0f), radius * (1f + 0.25f * spread), light,
            key * (1f - 0.15f * spread), dark, stretch = 1.45f + 1.2f * spread, angle = 180f - 45f * c)
    }
    val grain = (if (dark) 0.035f else 0.025f) * key.coerceAtMost(1f)
    if (grain > 0.001f) drawRect(ShaderBrush(ImageShader(TermGrain.bitmap, TileMode.Repeated, TileMode.Repeated)), alpha = grain)
}

/** The wave light as an AGSL shader (API 33+); older releases overlap soft lights instead. */
private object TermWaveShader {
    private const val SOURCE = """
        uniform float2 size; uniform float t; uniform float reach; uniform float flow; uniform float flip;
        uniform float morph; uniform float2 still; uniform float stillAlpha;
        layout(color) uniform half4 brandLift; layout(color) uniform half4 brandHalo; layout(color) uniform half4 brandFringe;
        layout(color) uniform half4 coolHalo; layout(color) uniform half4 coolFringe;
        uniform float brandAlpha; uniform float coolAlpha;
        const float TAU = 6.2831853;
        float fall(float x) { if (x >= 1.0) return 0.0; float q = 1.0 - x * x; return q * q * exp(-1.5 * x * x); }
        float rim(float d, float at, float soft) { float z = (d - at) / soft; return exp(-z * z); }
        half4 main(float2 q) {
            float2 p = float2(q.x, flip > 0.5 ? size.y - q.y : q.y);
            float u = p.x / size.x;
            float c1 = reach * (0.66 + 0.15 * sin(TAU * (1.1 * u - flow * t)) + 0.06 * sin(TAU * (2.3 * u + flow * 0.6 * t) + 1.3));
            float c2 = reach * (0.52 + 0.17 * sin(TAU * (1.6 * u + flow * t) + 2.0) + 0.05 * sin(TAU * (3.1 * u - flow * 0.8 * t)));
            float d1 = p.y / c1; float d2 = p.y / c2;
            // The still light (drawTermUnderGlow's elongated glow centred on the edge) as a distance
            // field. [morph] blends the distance itself, so the one light changes shape from the
            // still dome into the wave band instead of one fading over the other.
            float d0 = length(float2((p.x - 0.5 * size.x) / still.x, p.y / still.y));
            float x = mix(d0, d1 * 0.62, morph);
            float inner = exp(-d0 * d0 / 0.09);
            float stillA = stillAlpha * fall(x) * (1.0 + 0.25 * inner * (1.0 - morph));
            float waveA = brandAlpha * (0.9 * fall(x) + 0.4 * rim(d1, 0.62, 0.3) * (1.0 - smoothstep(0.62, 1.5, d1)));
            float a1 = clamp(mix(stillA, waveA, morph), 0.0, 1.0);
            float a2 = clamp(morph * coolAlpha * (0.8 * fall(d2 * 0.62) + 0.25 * rim(d2, 0.6, 0.3) * (1.0 - smoothstep(0.6, 1.5, d2))), 0.0, 1.0);
            float3 colStill = mix(mix(brandHalo.rgb, brandLift.rgb, inner * 0.7), brandFringe.rgb, smoothstep(0.2, 1.0, x));
            float3 colWave = mix(mix(brandLift.rgb, brandHalo.rgb, smoothstep(0.0, 0.22, d1)), brandFringe.rgb, smoothstep(0.8, 1.6, d1));
            float3 col1 = mix(colStill, colWave, morph);
            float3 col2 = mix(coolHalo.rgb, coolFringe.rgb, smoothstep(0.3, 1.6, d2));
            float a = a1 + a2 * (1.0 - a1);
            return half4(half3(col1 * a1 + col2 * a2 * (1.0 - a1)), half(a));
        }
    """
    val available get() = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
    val shader: android.graphics.RuntimeShader? by lazy {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU)
            android.graphics.RuntimeShader(SOURCE) else null
    }
}

/**
 * Onboarding light: a band of light along the top edge whose lower edge rolls like a wave. It is
 * one continuous field: soft lights overlap closely along the edge, each reaching down by an amount
 * that follows a travelling wave, so the crest undulates and drifts sideways without any visible
 * shape. A second, cooler layer runs a different wave in the opposite direction, and where the two
 * crests meet the light swells. [key] (0..1) lets the band descend as the light forms; [phase]
 * (0..1, looping) moves the waves. [secondary] replaces the cool tertiary layer, and [fromBottom]
 * mirrors the band to the bottom edge (the update screen while it downloads); [strength] scales it.
 * [morph] below 1 (shader only) bends the band back towards the update screen's still light from
 * the edge, drawn at [stillStrength]: 0 is that still light, 1 the full wave.
 */
internal fun DrawScope.drawTermWaveLight(key: Float, phase: Float, dark: Boolean,
    light: TermGlowLight = TermGlowLight.Brand, secondary: TermGlowLight? = null, fromBottom: Boolean = false,
    strength: Float = 1f, morph: Float = 1f, stillStrength: Float = 0f) {
    if (key <= 0.001f) return
    val reach = size.height * 0.27f * (0.45f + 0.55f * key)
    val t = 2.0 * PI * phase
    val rtl = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl
    val flow = if (rtl) -1.0 else 1.0
    val cool = secondary ?: TermGlowLight(TermKeys.Tertiary.hue + 14.0, TermKeys.Tertiary.chroma, light.intensity, fringeShift = 30.0)
    fun layer(source: TermGlowLight, count: Int, depth: Float, swing: Float, waves: Double, speed: Double, layerStrength: Float) {
        // Lights beyond both edges keep the band full width; spacing well under a radius keeps
        // the overlaps seamless.
        val spacing = size.width / (count - 1)
        for (i in -1..count) {
            val x = i * spacing
            val u = x / size.width
            val wave = kotlin.math.sin(2.0 * PI * waves * u - flow * speed * t).toFloat()
            val r = reach * depth * (1f + swing * wave)
            drawLight(Offset(x, if (fromBottom) size.height + r * 0.18f else -r * 0.18f), r, source,
                key * layerStrength * strength * (0.85f + 0.15f * wave), dark,
                stretch = 1.05f, angle = 0f)
        }
    }
    val shader = TermWaveShader.shader
    if (shader != null) {
        // Per pixel: each layer's crest height is a sum of two travelling sines; below the edge a
        // long smooth falloff (reaching past the crest) and a wide, faint lift above it keep the
        // lower edge soft: the wave reads from the crest heights, not from a drawn line.
        fun rgb(name: String, c: Color) = shader.setColorUniform(name, c.toArgb())
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("t", phase)
        shader.setFloatUniform("reach", reach)
        shader.setFloatUniform("flow", flow.toFloat())
        shader.setFloatUniform("flip", if (fromBottom) 1f else 0f)
        shader.setFloatUniform("morph", morph.coerceIn(0f, 1f))
        // drawTermUnderGlow's light: radius 0.74 of the long side, stretched 1.9 along the edge.
        val d = max(size.width, size.height)
        shader.setFloatUniform("still", d * 0.74f, d * 0.74f / 1.9f)
        shader.setFloatUniform("stillAlpha", (light.opacity(dark) * 1.4f * stillStrength).coerceAtMost(1f))
        rgb("brandLift", light.lift(dark)); rgb("brandHalo", light.halo(dark)); rgb("brandFringe", light.fringe(dark))
        rgb("coolHalo", cool.halo(dark)); rgb("coolFringe", cool.fringe(dark))
        // Light mode's opacity is already raised for the near-white canvas; the dense rim needs less.
        shader.setFloatUniform("brandAlpha", (light.opacity(dark) * (if (dark) 1.9f else 1.1f) * key * strength).coerceAtMost(1f))
        shader.setFloatUniform("coolAlpha", (cool.opacity(dark) * (if (dark) 0.6f else 0.4f) * key * strength).coerceAtMost(1f))
        drawRect(ShaderBrush(shader))
    } else {
        layer(cool, 5, 0.8f, 0.55f, 1.6, -1.0, 0.55f)
        layer(light, 5, 1f, 0.5f, 1.1, 1.0, 0.8f)
    }
    val grain = (if (dark) 0.035f else 0.025f) * key.coerceAtMost(1f)
    drawRect(ShaderBrush(ImageShader(TermGrain.bitmap, TileMode.Repeated, TileMode.Repeated)), alpha = grain)
}

/**
 * The no-session screen's light: when it appears, the key light grows out of the top-start corner,
 * rising once on a slow, critically damped spring, then drifts along the top edge (see drawTermGlow).
 */
@Composable
internal fun Modifier.termFormingGlow(light: TermGlowLight = TermGlowLight.Brand): Modifier {
    val key = remember { Animatable(0f) }
    LaunchedEffect(Unit) { key.animateTo(1f, spring(dampingRatio = 1f, stiffness = 28f)) }
    // After forming, the light drifts slowly along the top edge (one round trip per 28 s). With
    // animations removed in system settings it stays at the start corner.
    val context = androidx.compose.ui.platform.LocalContext.current
    val animate = remember {
        android.provider.Settings.Global.getFloat(context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    // Start at the top-start corner where the light first forms: left (phase 0.5) in LTR, right in RTL.
    val start = if (rtl) 0f else 0.5f
    val sweep = if (animate) rememberInfiniteTransition(label = "glowSweep").animateFloat(start, start + 1f,
        infiniteRepeatable(tween(28_000, easing = LinearEasing)), label = "glowSweepPhase") else null
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return drawBehind { drawTermGlow(light, key.value, sweep?.value ?: start, dark) }
}

/**
 * Lights of the update screen, one per outcome so the result reads before any text: brand blue
 * while idle or checking, green when up to date, violet when a new version is available (and while
 * it downloads), aqua when it is verified and ready to install, a quiet neutral when nothing is
 * published, and the error hue on failure.
 */
internal object UpdateGlow {
    val Idle = TermGlowLight.Brand
    val Current = TermGlowLight(150.0, 52.0, 0.26f)
    val Available = TermGlowLight(300.0, 62.0, 0.30f)
    val Ready = TermGlowLight(190.0, 54.0, 0.28f)
    val NoRelease = TermGlowLight(266.0, 14.0, 0.20f)
    val Failed = TermGlowLight(25.0, 72.0, 0.26f)
}

/**
 * Light rising from the bottom edge, laid flat and stretched along it (the update screen). [sway]
 * (0..1 phase) and [amount] (0..1) move it while work is in progress: it drifts left and right along
 * the bottom and breathes, never climbing up the screen.
 */
internal fun DrawScope.drawTermUnderGlow(light: TermGlowLight, dark: Boolean, strength: Float = 1f,
    sway: Float = 0f, amount: Float = 0f) {
    if (strength <= 0.001f) return
    val d = max(size.width, size.height)
    val phase = 2.0 * PI * sway
    val drift = (kotlin.math.sin(phase) * amount).toFloat()
    val breath = (kotlin.math.sin(2.0 * phase) * amount).toFloat()
    // Half of a light centred on the bottom edge falls off screen, so it runs larger and brighter
    // than the corner light to read with the same presence.
    drawLight(Offset(size.width * (0.5f + 0.24f * drift), size.height), d * 0.74f * (1f + 0.08f * breath), light,
        strength * 1.4f * (1f + 0.12f * breath), dark, stretch = 1.9f, angle = 0f)
    val grain = (if (dark) 0.035f else 0.025f) * strength.coerceAtMost(1f)
    drawRect(ShaderBrush(ImageShader(TermGrain.bitmap, TileMode.Repeated, TileMode.Repeated)), alpha = grain)
}

/** Spring stiffness for the wave settling back into the still light and the colour moving with it (~3 s). */
private const val SettleStiffness = 2f

/**
 * Update-screen background: [target]'s light from the bottom. A new target cross-fades hue, chroma
 * and opacity (hue along the shorter way round); [moving] (downloading) changes the still light's
 * shape into the onboarding's wave light mirrored to the bottom edge, in the same colour, and back
 * (API 31-32, without the shader, cross-fade the two instead).
 * With animations removed in system settings the light changes colour at once and stays still.
 */
@Composable
internal fun Modifier.termUpdateGlow(target: TermGlowLight, moving: Boolean): Modifier {
    val context = androidx.compose.ui.platform.LocalContext.current
    val animate = remember {
        android.provider.Settings.Global.getFloat(context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }
    val hue = remember { Animatable(target.hue.toFloat()) }
    val chroma = remember { Animatable(target.chroma.toFloat()) }
    val opacity = remember { Animatable(target.intensity) }
    val rise = remember { Animatable(0f) }
    // While downloading, the bottom light turns into the onboarding's wave light in the same colour.
    val wave = remember { Animatable(0f) }
    val wavePhase = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val movingNow = androidx.compose.runtime.rememberUpdatedState(moving)
    LaunchedEffect(Unit) { if (animate) rise.animateTo(1f, spring(dampingRatio = 1f, stiffness = 40f)) else rise.snapTo(1f) }
    LaunchedEffect(target) {
        var h = target.hue.toFloat()
        while (h - hue.value > 180f) h -= 360f
        while (h - hue.value < -180f) h += 360f
        if (!animate) { hue.snapTo(h); chroma.snapTo(target.chroma.toFloat()); opacity.snapTo(target.intensity); return@LaunchedEffect }
        // When the outcome changes while the light is changing shape (a finished download turns
        // the wave back into the still light), the colour follows the same slow spring as the
        // shape, so hue and form settle together instead of the colour jumping ahead.
        val spec = if (moving || wave.value > 0.001f) spring<Float>(dampingRatio = 1f, stiffness = SettleStiffness)
            else tween(900, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))
        launch { hue.animateTo(h, spec) }
        launch { chroma.animateTo(target.chroma.toFloat(), spec) }
        launch { opacity.animateTo(target.intensity, spec) }
    }
    LaunchedEffect(moving, animate) {
        if (!animate) { wave.snapTo(if (moving) 1f else 0f); return@LaunchedEffect }
        // A slow critically damped change, so the still light from below rolls into the wave (and
        // settles back) without a visible switch.
        // Settling back (a download that finished or stopped) is a little slower than rising into
        // the wave, so the change of outcome reads as the light calming down.
        wave.animateTo(if (moving) 1f else 0f, spring(dampingRatio = 1f, stiffness = if (moving) 4f else SettleStiffness))
    }
    // The waves keep flowing for as long as any of the wave is showing, including while it settles
    // back into the still light after the download ends; they stop only once it is fully still.
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        val flowing = { movingNow.value || wave.value > 0.001f }
        while (true) {
            // Idle (still light): wait without requesting frames until a wave is showing again.
            androidx.compose.runtime.snapshotFlow { flowing() }.first { it }
            var last = 0L
            while (flowing()) androidx.compose.runtime.withFrameNanos { now ->
                if (last != 0L) wavePhase.floatValue += (now - last) / 14_000_000_000f
                last = now
            }
        }
    }
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return drawBehind {
        val light = TermGlowLight(hue.value.toDouble(), chroma.value.toDouble(), opacity.value)
        val w = wave.value
        val secondary = TermGlowLight(light.hue + light.fringeShift * 1.3, light.chroma, light.intensity)
        if (TermWaveShader.available) {
            // One light whose shape changes: the still glow bends into the wave and back. Below
            // 0.001 it is exactly the still light, drawn the cheaper way.
            if (w < 0.001f) drawTermUnderGlow(light, dark, rise.value)
            // Wave strength matched to the still light's brightness at the edge.
            else drawTermWaveLight(rise.value, wavePhase.floatValue, dark, light, secondary, fromBottom = true,
                strength = 0.62f, morph = w, stillStrength = rise.value)
        } else {
            if (w < 0.999f) drawTermUnderGlow(light, dark, rise.value * (1f - w))
            if (w > 0.001f) drawTermWaveLight(rise.value * w, wavePhase.floatValue, dark, light, secondary,
                fromBottom = true, strength = 0.62f)
        }
    }
}

/** Size of the centred app mark on full-screen pages (the no-session screen, the update screen). */
internal val TermLogoSize = 64.dp

// ---------------------------------------------------------------- cells and loading

private const val CellCorner = 0.2f
private const val CellPitch = 0.9f
private const val CellFillet = 0.1f
private const val CellOverlap = 0.1f

/** Path of cells in cell units; diagonal neighbours join only by changing their own outlines. */
private class CellPath(private val unit: Float, private val origin: Offset) {
    val path = Path()
    private fun px(x: Float) = origin.x + x * unit
    private fun py(y: Float) = origin.y + y * unit

    fun cell(x: Float, y: Float, s: Float, tl: Float, tr: Float, br: Float, bl: Float) {
        fun c(r: Float) = CornerRadius(min(r, s / 2f).coerceAtLeast(0f) * unit)
        path.addRoundRect(RoundRect(Rect(px(x), py(y), px(x + s), py(y + s)), c(tl), c(tr), c(br), c(bl)))
    }

    fun fillet(x0: Float, y0: Float, a1x: Float, a1y: Float, a2x: Float, a2y: Float, f: Float) {
        if (f <= 0.001f) return
        val k = 0.5523f
        path.moveTo(px(x0), py(y0))
        path.lineTo(px(x0 + a1x * f), py(y0 + a1y * f))
        path.cubicTo(px(x0 + a1x * f * (1 - k)), py(y0 + a1y * f * (1 - k)),
            px(x0 + a2x * f * (1 - k)), py(y0 + a2y * f * (1 - k)), px(x0 + a2x * f), py(y0 + a2y * f))
        path.close()
    }

    /**
     * Two cells on diagonal slots (q one pitch below p, left or right), both of size [s] in their
     * slot centre. Facing corners tighten as they approach; once they overlap, concave fillets grow.
     */
    fun diagonalPair(p: Offset, q: Offset, s: Float) {
        if (s <= 0.001f) return
        val overlap = s - (q.y - p.y)
        val rj = CellCorner * (1f - smooth(-0.15f, 0f, overlap))
        val r = CellCorner
        val inset = (1f - s) / 2f
        val right = q.x > p.x
        if (right) {
            cell(p.x + inset, p.y + inset, s, r, r, rj, r); cell(q.x + inset, q.y + inset, s, rj, r, r, r)
        } else {
            cell(p.x + inset, p.y + inset, s, r, r, r, rj); cell(q.x + inset, q.y + inset, s, r, rj, r, r)
        }
        if (overlap <= 0f) return
        val f = CellFillet * smooth(0f, CellOverlap, overlap)
        val pl = p.x + inset; val pr = pl + s; val pb = p.y + inset + s
        val ql = q.x + inset; val qr = ql + s; val qt = q.y + inset
        if (right) { fillet(pr, qt, 1f, 0f, 0f, -1f, f); fillet(ql, pb, -1f, 0f, 0f, 1f, f) }
        else { fillet(pl, qt, -1f, 0f, 0f, -1f, f); fillet(qr, pb, 1f, 0f, 0f, 1f, f) }
    }
}

private val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * TERM loading indicator: four slots on a 2 x 2 grid at the icon's 0.9-cell pitch, invisible at
 * rest. One diagonal pair grows from a dot into squares whose corners join like the icon's while
 * the other pair releases its joint and shrinks away; the outgoing pair leaves first so the two
 * pass while small. Same 48 dp default footprint as Material's LoadingIndicator; a caller's size
 * modifier takes precedence.
 */
@Composable
internal fun TermLoadingIndicator(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val transition = rememberInfiniteTransition(label = "term-loading")
    val phase by transition.animateFloat(0f, 2f, infiniteRepeatable(tween(2 * 760, easing = LinearEasing)), label = "phase")
    Canvas(modifier.size(48.dp)) {
        val extent = 1f + CellPitch
        val unit = size.minDimension / (extent + 0.5f)
        val origin = Offset((size.width - extent * unit) / 2f, (size.height - extent * unit) / 2f)
        val window = 0.75f; val beat = 0.2f
        fun scaleAt(u: Float): Float = when {
            u < window -> Emphasized.transform(((u - beat) / (window - beat)).coerceIn(0f, 1f))
            u < 1f -> 1f
            u < 1f + window -> 1f - Emphasized.transform(((u - 1f) / (window - beat)).coerceIn(0f, 1f))
            else -> 0f
        }
        val cp = CellPath(unit, origin)
        val p = CellPitch
        cp.diagonalPair(Offset(0f, 0f), Offset(p, p), scaleAt(phase % 2f))
        cp.diagonalPair(Offset(p, 0f), Offset(0f, p), scaleAt((phase + 1f) % 2f))
        drawPath(cp.path, color)
    }
}


/**
 * Material 3 Expressive menus paint a selected item with the tertiary roles, and TERM's tertiary is
 * the aqua accent. Selection belongs to the blue primary family everywhere (the terminal-derived
 * session scheme already maps tertiary to primary), so selectable menus run their content in a
 * scheme whose tertiary roles are the primary ones.
 */
@Composable
internal fun PrimarySelectionColors(content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    MaterialTheme(colorScheme = scheme.copy(
        tertiary = scheme.primary, onTertiary = scheme.onPrimary,
        tertiaryContainer = scheme.primaryContainer, onTertiaryContainer = scheme.onPrimaryContainer,
    ), content = content)
}
