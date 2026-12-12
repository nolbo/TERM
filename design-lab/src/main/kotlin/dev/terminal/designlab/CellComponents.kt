package dev.terminal.designlab

import androidx.compose.runtime.getValue
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min

/**
 * Static or externally animated prompt glyph. Solid by default; [gradient] is reserved for the
 * brand mark itself (launch, hero), never for marks inside ordinary components.
 */
@Composable
fun PromptMark(
    modifier: Modifier = Modifier,
    state: GlyphState = GlyphState(),
    gradient: TermGradient? = null,
    color: Color = MaterialTheme.colorScheme.onSurface,
    seamColor: Color = TermColors.StatusBlue,
    guides: Boolean = false,
) {
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        val layout = glyphLayout()
        val brush = gradient?.brush(layout.size, origin = layout.origin) ?: SolidColor(color)
        drawPromptGlyph(state, brush, seamColor, layout)
        if (guides) drawGlyphGuides(layout, guideColor, TermColors.StatusBlue)
    }
}

/** M3 emphasized easing: quick start, long gentle settle. Used for every keyframed move. */
val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/** Smooth 0..1..0 bump over the first [width] of a wrapped phase. */
private fun bump(phase: Float, width: Float = 0.38f): Float {
    val x = phase - floor(phase)
    return if (x >= width) 0f else ((1 - cos(2 * PI * x / width)) / 2).toFloat()
}

/** M3 emphasized accelerate: the exit counterpart of [Emphasized]. */
val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

/**
 * Loading indicator, independent of the logo. Four slots on a 2 x 2 grid; nothing is drawn at
 * rest, so the dots stay invisible. One diagonal pair grows from a dot into squares while the
 * other diagonal pair shrinks back through a dot to nothing, and the two pairs keep trading
 * places. Corners stay at 0.2 c the whole time (dot and square are the same shape).
 * Same 48 dp footprint as M3's LoadingIndicator.
 */
@Composable
fun CellLoadingIndicator(modifier: Modifier = Modifier, size: Dp = 48.dp, color: Color = MaterialTheme.colorScheme.primary) {
    val transition = rememberInfiniteTransition(label = "cell-loading")
    val phase by transition.animateFloat(0f, 2f, infiniteRepeatable(tween(2 * 720, easing = LinearEasing)), label = "phase")
    Canvas(modifier.size(size).semantics { contentDescription = "불러오는 중" }) {
        val gap = 0.3f
        val unit = this.size.minDimension / (2f + gap + 0.4f)
        val span = (2f + gap) * unit
        val origin = Offset((this.size.width - span) / 2f, (this.size.height - span) / 2f)
        val p = 1f + gap
        // A pair's life over its own 2-unit phase: grow, hold, shrink while the other pair grows, rest.
        fun scaleAt(u: Float): Float = when {
            u < 0.6f -> Emphasized.transform(u / 0.6f)
            u < 1f -> 1f
            u < 1.6f -> 1f - EmphasizedAccelerate.transform((u - 1f) / 0.6f)
            else -> 0f
        }
        val diagonals = listOf(listOf(0f to 0f, p to p), listOf(p to 0f, 0f to p))
        diagonals.forEachIndexed { k, pair ->
            val sc = scaleAt((phase + k) % 2f)
            if (sc <= 0.001f) return@forEachIndexed
            val s = sc * unit
            val r = min(TermCell.Corner * unit, s / 2f)
            pair.forEach { (x, y) ->
                drawRoundRect(color, origin + Offset((x + 0.5f) * unit - s / 2f, (y + 0.5f) * unit - s / 2f), Size(s, s), CornerRadius(r))
            }
        }
    }
}

/**
 * Cursor-dot. Ready: the underscore, two end cells whose edge lines are joined.
 * Busy: the ends meet into one cell that sweeps the line's span, stretching on every move.
 */
@Composable
fun ReadyIndicator(busy: Boolean, modifier: Modifier = Modifier, height: Dp = 12.dp, color: Color = MaterialTheme.colorScheme.primary) {
    val blend by animateFloatAsState(if (busy) 1f else 0f, TermMotion.link(), label = "busy")
    val transition = rememberInfiniteTransition(label = "ready")
    val phase by transition.animateFloat(0f, 2f, infiniteRepeatable(tween(2 * 640, easing = LinearEasing)), label = "phase")
    Canvas(modifier.height(height).width(height * 3f).semantics { contentDescription = if (busy) "실행 중" else "입력 대기" }) {
        val unit = size.height
        val forward = phase < 1f
        val u = phase - floor(phase)
        val lead = Emphasized.transform((u / 0.6f).coerceIn(0f, 1f))
        val trail = Emphasized.transform(((u - 0.18f) / 0.6f).coerceIn(0f, 1f))
        val from = if (forward) 0f else 2f; val to = if (forward) 2f else 0f
        val cp = CellPath(unit, Offset.Zero)
        cp.span(lerp(0f, lerp(from, to, trail), blend), lerp(2f, lerp(from, to, lead), blend), 0f, 1f)
        drawPath(cp.path, color)
    }
}

enum class LinkState(val label: String) { Disconnected("연결 끊김"), Connecting("연결 중"), Connected("연결됨") }

/**
 * Two cells and their joint, the smallest unit of the prompt. The seam carries the state colour:
 * outline when broken, a pulsing Signal dot while linking, and a fading glow once joined.
 */
@Composable
fun LinkIndicator(state: LinkState, modifier: Modifier = Modifier, size: Dp = 24.dp) {
    val transition = rememberInfiniteTransition(label = "link")
    val pulse by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "pulse")
    val target = when (state) { LinkState.Disconnected -> 0f; LinkState.Connecting -> 0.45f; LinkState.Connected -> 1f }
    val link by animateFloatAsState(target, if (target > 0.5f) TermMotion.link() else TermMotion.breakApart(), label = "link")
    val seam by animateColorAsState(
        if (state == LinkState.Disconnected) MaterialTheme.colorScheme.outline else TermColors.StatusBlue,
        TermMotion.tint(), label = "seam",
    )
    val cellColor = MaterialTheme.colorScheme.onSurface
    Canvas(modifier.size(size).semantics { contentDescription = state.label }) {
        val l = if (state == LinkState.Connecting) link + 0.12f * bump(pulse, 0.6f) else link
        val pitch = lerp(1.35f, TermCell.Pitch, l)
        val unit = this.size.minDimension / (1f + 1.35f)
        val off = (this.size.minDimension - (pitch + 1f) * unit) / 2f
        val o = Offset(off, off)
        val cp = CellPath(unit, o)
        val rj = TermCell.Corner * (1f - smoothstep(0.55f, 1f, l))
        val t = TermCell.Corner
        cp.cell(0f, 0f, 1f, 1f, Corners(t, t, rj, t))
        cp.cell(pitch, pitch, 1f, 1f, Corners(rj, t, t, t))
        val f = TermCell.Fillet * smoothstep(0.85f, 1f, l)
        cp.fillet(1f, pitch, 1f, 0f, 0f, -1f, f)
        cp.fillet(pitch, 1f, -1f, 0f, 0f, 1f, f)
        val m = Offset((1f + pitch) / 2f, (1f + pitch) / 2f)
        cp.dot(m.x, m.y, 0.16f * smoothstep(0.35f, 0.95f, l))
        drawPath(cp.path, cellColor)
        val seamAlpha = when (state) {
            LinkState.Connected -> 1f - smoothstep(0.6f, 1f, link)
            LinkState.Connecting -> 0.6f + 0.4f * bump(pulse, 0.6f)
            LinkState.Disconnected -> 1f
        }
        drawCircle(seam.copy(alpha = seamAlpha), unit * 0.14f, o + m * unit)
        drawCircle(seam.copy(alpha = seamAlpha * 0.22f), unit * 0.34f, o + m * unit)
    }
}

/** States that may colour a surface. Idle surfaces carry no gradient at all. */
enum class SurfaceState(val label: String, val gradient: TermGradient?) {
    Idle("대기", null), Active("진행 중", TermGradient.Signal), Error("오류", TermGradient.Ember),
}

/**
 * State is expressed by the surface, not by the component: a low-alpha gradient washes in from
 * the start corner of the container behind the content. Apply after the container background.
 */
@Composable
fun Modifier.stateWash(state: SurfaceState): Modifier {
    val strength by animateFloatAsState(if (state.gradient == null) 0f else 1f, TermMotion.tint(), label = "wash")
    val first by animateColorAsState(state.gradient?.stops?.first() ?: TermColors.StatusBlue, TermMotion.tint(), label = "washA")
    val last by animateColorAsState(state.gradient?.stops?.last() ?: TermColors.StatusBlue, TermMotion.tint(), label = "washB")
    return drawBehind {
        if (strength > 0.01f) drawRect(
            Brush.linearGradient(
                listOf(first.copy(alpha = 0.20f * strength), last.copy(alpha = 0.07f * strength), Color.Transparent),
                start = Offset.Zero, end = Offset(size.width * 0.85f, size.height * 1.1f),
            ),
        )
    }
}

/** Channel badge: the channel gradient is the chip's background wash; the mark stays solid. */
@Composable
fun ChannelBadge(gradient: TermGradient, label: String, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .drawBehind {
                drawRect(Brush.linearGradient(gradient.stops.map { it.copy(alpha = 0.22f) } + Color.Transparent,
                    start = Offset.Zero, end = Offset(size.width, size.height)))
            }
            .padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PromptMark(Modifier.size(22.dp), color = gradient.stops.first())
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}
