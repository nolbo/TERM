package dev.terminal.designlab

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min

/** Static or externally animated prompt glyph. */
@Composable
fun PromptMark(
    modifier: Modifier = Modifier,
    state: GlyphState = GlyphState(),
    gradient: TermGradient = TermGradient.Prompt,
    seamColor: Color = TermColors.StatusBlue,
    guides: Boolean = false,
) {
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        val layout = glyphLayout()
        drawPromptGlyph(state, gradient.brush(layout.size, origin = layout.origin), seamColor, layout)
        if (guides) drawGlyphGuides(layout, guideColor, TermColors.StatusBlue)
    }
}

/** Smooth 0..1..0 bump over the first [width] of a wrapped phase. */
private fun bump(phase: Float, width: Float = 0.38f): Float {
    val x = phase - floor(phase)
    return if (x >= width) 0f else ((1 - cos(2 * PI * x / width)) / 2).toFloat()
}

/**
 * Brand loading indicator: a collapse wave travels down the prompt — each cell retracts to a
 * dot and blooms back — while the cursor briefly turns into an ellipsis. It is the TERM
 * counterpart of M3's shape-morphing LoadingIndicator and uses the same 48 dp default size.
 */
@Composable
fun CellLoadingIndicator(modifier: Modifier = Modifier, size: Dp = 48.dp, gradient: TermGradient = TermGradient.Prompt) {
    val transition = rememberInfiniteTransition(label = "cell-loading")
    val phase by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1900, easing = LinearEasing)), label = "phase")
    Canvas(modifier.size(size).semantics { contentDescription = "불러오는 중" }) {
        val layout = glyphLayout(0.15f)
        val bloom = List(5) { i -> 1f - 0.92f * bump(phase - i * 0.085f) }
        val bar = bump(phase - 0.45f, 0.5f)
        drawPromptGlyph(
            GlyphState(link = 1f, bloom = bloom, barFuse = 1f - bar, barBloom = 1f - bar * 0.9f),
            gradient.brush(layout.size, origin = layout.origin), layout = layout,
        )
    }
}

/** Draws [count] cells on one row: [fuse] closes the gaps, [bloom] maps each to cell (1) or dot (0). */
fun DrawScope.drawCellRow(
    count: Int, unit: Float, origin: Offset, fuse: Float, bloom: (Int) -> Float, brush: Brush, gap: Float = 0.28f,
) {
    val cp = CellPath(unit, origin)
    val g = lerp(gap, 0f, fuse)
    val inner = TermCell.Corner * (1f - smoothstep(0.6f, 1f, fuse))
    for (k in 0 until count) {
        val b = bloom(k)
        val innerK = lerp(TermCell.Corner, inner, smoothstep(0.9f, 1f, b))
        cp.bloomCell(
            k * (1f + g), 0f, b,
            Corners(
                tl = if (k == 0) TermCell.Corner else innerK, tr = if (k == count - 1) TermCell.Corner else innerK,
                br = if (k == count - 1) TermCell.Corner else innerK, bl = if (k == 0) TermCell.Corner else innerK,
            ),
        )
    }
    drawPath(cp.path, brush)
}

/**
 * Cursor ⇄ ellipsis. Ready: the underscore bar (three fused cells) blinks like a cursor.
 * Busy: it splits and retracts into three dots that pulse in sequence.
 */
@Composable
fun ReadyIndicator(busy: Boolean, modifier: Modifier = Modifier, height: Dp = 12.dp, color: Color = MaterialTheme.colorScheme.primary) {
    val fuse by animateFloatAsState(if (busy) 0f else 1f, if (busy) TermMotion.breakApart() else TermMotion.link(), label = "fuse")
    val bloom by animateFloatAsState(if (busy) 0f else 1f, if (busy) TermMotion.collapse() else TermMotion.bloom(), label = "bloom")
    val transition = rememberInfiniteTransition(label = "ready")
    val phase by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "phase")
    Canvas(modifier.height(height).width(height * 3.6f).semantics { contentDescription = if (busy) "실행 중" else "입력 대기" }) {
        val unit = size.height
        val blink = if (busy) 1f else 0.55f + 0.45f * (if (phase < 0.6f) 1f else 0f)
        drawCellRow(3, unit, Offset.Zero, fuse, { k ->
            val wave = if (busy) 0.9f * bump(phase - k * 0.16f, 0.45f) else 0f
            (bloom + wave * (1f - bloom)).coerceIn(0f, 1.2f)
        }, Brush.horizontalGradient(listOf(color.copy(alpha = blink), color.copy(alpha = blink))))
    }
}

/**
 * Determinate progress as cells: finished cells fuse into one bar (Prompt gradient, Signal at the
 * front), the active cell blooms from a dot as its share completes, pending cells stay dots.
 */
@Composable
fun CellProgress(progress: Float, modifier: Modifier = Modifier, cells: Int = 12, height: Dp = 14.dp) {
    val animated by animateFloatAsState(progress.coerceIn(0f, 1f), TermMotion.link(), label = "progress")
    val pending = MaterialTheme.colorScheme.outlineVariant
    val done = MaterialTheme.colorScheme.onSurface
    Canvas(modifier.height(height).semantics { contentDescription = "진행률 ${(progress * 100).toInt()}%" }) {
        val gap = 0.32f
        val unit = min(size.height, size.width / (cells + (cells - 1) * gap))
        val pitch = (1f + gap) * unit
        val y0 = (size.height - unit) / 2f
        val exact = animated * cells
        val finished = floor(exact).toInt().coerceAtMost(cells)
        val fraction = exact - finished
        val r = CornerRadius(TermCell.Corner * unit)
        // Pending and active cells.
        for (k in finished until cells) {
            val b = if (k == finished) fraction else 0f
            val s = lerp(TermCell.Dot, 1f, b) * unit
            val color = if (k == finished && b > 0f) TermColors.StatusBlue else pending
            drawRoundRect(color, Offset(k * pitch + (unit - s) / 2f, y0 + (unit - s) / 2f), Size(s, s), CornerRadius(min(r.x, s / 2f)))
        }
        if (finished > 0) {
            val bridge = if (finished < cells) gap * unit * smoothstep(0.8f, 1f, fraction) else 0f
            val width = (finished - 1) * pitch + unit + bridge
            val brush = Brush.horizontalGradient(
                0f to done.copy(alpha = 0.92f), 0.72f to TermColors.Ice, 1f to TermColors.StatusBlue,
                startX = 0f, endX = width,
            )
            drawRoundRect(brush, Offset(0f, y0), Size(width, unit), r)
        }
    }
}

/** Steps as cells: done = linked cells, current = Signal cell, upcoming = dots. */
@Composable
fun CellSteps(count: Int, current: Int, modifier: Modifier = Modifier, unitDp: Dp = 14.dp) {
    val done = MaterialTheme.colorScheme.onSurface
    val pending = MaterialTheme.colorScheme.outlineVariant
    val blooms = List(count) { i ->
        animateFloatAsState(if (i <= current) 1f else 0f, if (i <= current) TermMotion.bloom() else TermMotion.collapse(), label = "step$i")
    }
    val links = List(count) { i ->
        animateFloatAsState(if (i < current) 1f else 0f, TermMotion.link(), label = "link$i")
    }
    Canvas(modifier.height(unitDp).width(unitDp * (count + (count - 1) * 0.9f))) {
        val unit = size.height
        val pitch = 1.9f * unit
        val r = TermCell.Corner * unit
        for (i in 0 until count) {
            if (i < count - 1) {
                val l = links[i].value
                if (l > 0.01f) {
                    val x0 = i * pitch + unit; val w = (pitch - unit) * l
                    drawRoundRect(done, Offset(x0 - r, unit * 0.3f), Size(w + r, unit * 0.4f), CornerRadius(unit * 0.2f))
                }
            }
            val b = blooms[i].value
            val s = lerp(TermCell.Dot, 1f, b) * unit
            val color = when {
                i == current -> null
                i < current -> done
                else -> pending
            }
            val topLeft = Offset(i * pitch + (unit - s) / 2f, (unit - s) / 2f)
            if (color == null) drawRoundRect(TermGradient.Signal.brush(Size(s, s), origin = topLeft), topLeft, Size(s, s), CornerRadius(min(r, s / 2)))
            else drawRoundRect(color, topLeft, Size(s, s), CornerRadius(min(r, s / 2)))
        }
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

/**
 * The one gradient action per screen. At rest it is a pill (M3 Expressive button shape);
 * pressed, its corners settle to the cell ratio (0.2 × height) — pressing makes a control a cell.
 */
@Composable
fun PromptButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    gradient: TermGradient = TermGradient.Prompt,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateFloatAsState(if (pressed) TermCell.Corner else 0.5f, TermMotion.bloom(), label = "corner")
    val shape = RoundedCornerShape(percent = (corner * 100).toInt())
    Box(
        modifier
            .defaultMinSize(minHeight = 56.dp)
            .clip(shape)
            .drawWithContent {
                drawRect(gradient.brush(size, angleDegrees = 110f))
                drawContent()
            }
            .clickable(interaction, ripple(color = MaterialTheme.colorScheme.onPrimary), role = Role.Button, onClick = onClick)
            .padding(horizontal = 28.dp, vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onPrimary) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.titleMedium) { content() }
            }
        }
    }
}

/** Light enters at the top-start corner: an active surface's only gradient is a fading stroke. */
fun Modifier.cornerSeam(active: Float, radius: Dp, color: Color = TermColors.StatusBlue): Modifier = drawWithContent {
    drawContent()
    if (active > 0.01f) {
        val brush = Brush.linearGradient(
            listOf(color.copy(alpha = active), color.copy(alpha = active * 0.25f), Color.Transparent),
            start = Offset.Zero, end = Offset(size.width * 0.55f, size.height * 0.9f),
        )
        val w = 1.5.dp.toPx()
        drawRoundRect(brush, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(radius.toPx()), style = Stroke(w))
    }
}

/** Channel badge: a mini prompt in the channel gradient on a cell-shaped chip. */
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

/** Replays a one-shot 0→1 sequence whenever [key] changes. */
@Composable
fun rememberReplay(key: Any, durationMillis: Int): Animatable<Float, *> {
    val anim = remember { Animatable(0f) }
    LaunchedEffect(key) {
        anim.snapTo(0f)
        anim.animateTo(1f, tween(durationMillis, easing = LinearEasing))
    }
    return anim
}
