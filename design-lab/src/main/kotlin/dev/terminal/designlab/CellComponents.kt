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
import androidx.compose.material3.ColorScheme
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
    guides: Boolean = false,
) {
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    val accent = TermKeys.Primary.tone(72)
    Canvas(modifier) {
        val layout = glyphLayout()
        val brush = gradient?.brush(layout.size, origin = layout.origin) ?: SolidColor(color)
        drawPromptGlyph(state, brush, layout)
        if (guides) drawGlyphGuides(layout, guideColor, accent)
    }
}

/** M3 emphasized easing: quick start, long gentle settle. Used for every keyframed move. */
val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * Loading indicator, independent of the logo. Four slots on a 2 x 2 grid at the icon's 0.9c
 * pitch; nothing is drawn at rest, so the dots stay invisible. One diagonal pair grows from a dot
 * into squares close enough that their corners join exactly like the icon's, while the other
 * pair releases its joint and shrinks back through a dot to nothing; the pairs keep trading.
 * Same 48 dp footprint as M3's LoadingIndicator.
 */
@Composable
fun CellLoadingIndicator(modifier: Modifier = Modifier, size: Dp = 48.dp, color: Color = MaterialTheme.colorScheme.primary) {
    val transition = rememberInfiniteTransition(label = "cell-loading")
    val phase by transition.animateFloat(0f, 2f, infiniteRepeatable(tween(2 * 760, easing = LinearEasing)), label = "phase")
    Canvas(modifier.size(size).semantics { contentDescription = "불러오는 중" }) {
        val p = TermCell.Pitch
        val extent = 1f + p
        val unit = this.size.minDimension / (extent + 0.5f)
        val origin = Offset((this.size.width - extent * unit) / 2f, (this.size.height - extent * unit) / 2f)
        // A pair's life over its own 2-unit phase. The swap is simultaneous, but the outgoing pair
        // leaves fast while the incoming pair starts a beat later, so the two pairs pass each other
        // while small and the four cells never crowd into a block.
        val window = 0.75f; val beat = 0.2f
        fun scaleAt(u: Float): Float = when {
            u < window -> Emphasized.transform(((u - beat) / (window - beat)).coerceIn(0f, 1f))
            u < 1f -> 1f
            u < 1f + window -> 1f - Emphasized.transform(((u - 1f) / (window - beat)).coerceIn(0f, 1f))
            else -> 0f
        }
        val cp = CellPath(unit, origin)
        // Each diagonal is a two-cell chain: top-start to bottom-end, and top-end to bottom-start.
        listOf(listOf(Offset(0f, 0f), Offset(p, p)), listOf(Offset(p, 0f), Offset(0f, p))).forEachIndexed { k, pair ->
            val sc = scaleAt((phase + k) % 2f)
            if (sc > 0.001f) cp.diagonalChain(pair, listOf(sc, sc))
        }
        drawPath(cp.path, color)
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
 * Two cells and their joint, the smallest unit of the prompt. State is carried only by the two
 * outlines and their colour, never by an element between the corners:
 * disconnected = apart, fully rounded, outline grey; connecting = the cells keep approaching
 * until their corners tighten to near contact, blue; connected = joined with icon fillets, blue.
 */
@Composable
fun LinkIndicator(state: LinkState, modifier: Modifier = Modifier, size: Dp = 24.dp) {
    val transition = rememberInfiniteTransition(label = "link")
    val pulse by transition.animateFloat(0f, 2f, infiniteRepeatable(tween(2 * 650, easing = LinearEasing)), label = "pulse")
    val target = when (state) { LinkState.Disconnected -> 0f; LinkState.Connecting -> 0.55f; LinkState.Connected -> 1f }
    val link by animateFloatAsState(target, if (target > 0.5f) TermMotion.link() else TermMotion.breakApart(), label = "link")
    val color by animateColorAsState(
        if (state == LinkState.Disconnected) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
        TermMotion.tint(), label = "linkColor",
    )
    Canvas(modifier.size(size).semantics { contentDescription = state.label }) {
        // Connecting breathes between "approaching" and "almost touching" (corners tight, no joint).
        val approach = if (state == LinkState.Connecting) {
            val u = pulse % 1f
            val e = if (pulse < 1f) Emphasized.transform(u) else 1f - Emphasized.transform(u)
            lerp(0f, 0.23f, e)
        } else 0f
        // Contact happens at link 0.8 (pitch 1c); connecting stops just short of it.
        val l = (link + approach).coerceAtMost(if (state == LinkState.Connecting) 0.78f else 1.2f)
        val pitch = lerp(1.4f, TermCell.Pitch, l)
        val unit = this.size.minDimension / (1f + 1.4f)
        val off = (this.size.minDimension - (pitch + 1f) * unit) / 2f
        val cp = CellPath(unit, Offset(off, off))
        cp.diagonalChain(listOf(Offset(0f, 0f), Offset(pitch, pitch)), listOf(1f, 1f))
        drawPath(cp.path, color)
    }
}

/** States a screen can be in. Expressed only by the screen-level ambient background. */
enum class SurfaceState(val label: String, val role: ((ColorScheme) -> Color)?) {
    Idle("대기", null), Active("진행 중", { it.primary }), Error("오류", { it.error }),
}

/**
 * Screen-level state backdrop: the ambient wash takes the state colour (at most 8 %) and fades
 * back to neutral when the state ends. Use on a screen root only, never on a component.
 */
@Composable
fun Modifier.screenStateWash(state: SurfaceState): Modifier {
    val scheme = MaterialTheme.colorScheme
    val strength by animateFloatAsState(if (state.role == null) 0f else 1f, TermMotion.tint(), label = "wash")
    val color by animateColorAsState(state.role?.invoke(scheme) ?: scheme.primary, TermMotion.tint(), label = "washColor")
    return drawBehind { if (strength > 0.01f) drawRect(ambientWash(size, color, 0.08f * strength)) }
}

/** Channel badge: a solid chip; only the mark carries its channel's icon colours. */
@Composable
fun ChannelBadge(gradient: TermGradient, label: String, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PromptMark(Modifier.size(22.dp), gradient = gradient)
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}
