package dev.terminal.designlab

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.max
import kotlin.math.min

fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** Corner radii for one cell in cell units: top-start, top-end, bottom-end, bottom-start. */
data class Corners(val tl: Float, val tr: Float, val br: Float, val bl: Float) {
    companion object {
        fun all(r: Float) = Corners(r, r, r, r)
    }
}

/**
 * Builds a single union path from cells, joints and dots, in cell units mapped to pixels.
 * All glyph parts share one path so a gradient brush runs seamlessly across joints.
 */
class CellPath(private val unit: Float, private val origin: Offset) {
    val path = Path()

    private fun px(x: Float) = origin.x + x * unit
    private fun py(y: Float) = origin.y + y * unit

    fun cell(x: Float, y: Float, w: Float, h: Float, corners: Corners) {
        val limit = min(w, h) / 2f
        fun c(r: Float) = CornerRadius(min(r, limit).coerceAtLeast(0f) * unit)
        path.addRoundRect(
            RoundRect(Rect(px(x), py(y), px(x + w), py(y + h)), c(corners.tl), c(corners.tr), c(corners.br), c(corners.bl)),
        )
    }

    /** A cell centred in its slot whose straight edges retract as [bloom] falls; corners never change. */
    fun bloomCell(slotX: Float, slotY: Float, bloom: Float, corners: Corners = Corners.all(TermCell.Corner), w: Float = 1f) {
        val s = lerp(TermCell.Dot, 1f, bloom)
        val sw = lerp(TermCell.Dot, w, bloom)
        if (s <= 0.001f || sw <= 0.001f) return
        cell(slotX + (w - sw) / 2f, slotY + (1f - s) / 2f, sw, s, corners)
    }

    fun dot(cx: Float, cy: Float, diameter: Float) {
        if (diameter <= 0f) return
        val r = diameter / 2f
        path.addOval(Rect(px(cx - r), py(cy - r), px(cx + r), py(cy + r)))
    }

    /** Concave fillet at [px0],[py0] between two perpendicular edges running along a1 and a2. */
    fun fillet(px0: Float, py0: Float, a1x: Float, a1y: Float, a2x: Float, a2y: Float, f: Float) {
        if (f <= 0.001f) return
        val k = 0.5523f
        path.moveTo(px(px0), py(py0))
        path.lineTo(px(px0 + a1x * f), py(py0 + a1y * f))
        path.cubicTo(
            px(px0 + a1x * f * (1 - k)), py(py0 + a1y * f * (1 - k)),
            px(px0 + a2x * f * (1 - k)), py(py0 + a2y * f * (1 - k)),
            px(px0 + a2x * f), py(py0 + a2y * f),
        )
        path.close()
    }
}

/**
 * The parametric TERM prompt glyph.
 * [link]  1 = joined exactly like the icon; 0 = cells drift apart and each joint becomes a seam dot.
 * [bloom] per chevron cell, 1 = cell, 0 = dot (corners meet); below 0 the dot shrinks away.
 * [barCap] size of the cursor's two end cells, same scale as [bloom].
 * [barExtent] line ⇄ dot: 1 = the trailing and leading end cells sit 3c apart and their edge
 *   lines join into the underscore; 0 = the two ends coincide and the cursor is a single cell.
 */
data class GlyphState(
    val link: Float = 1f,
    val bloom: List<Float> = List(5) { 1f },
    val barCap: Float = 1f,
    val barExtent: Float = 1f,
)

/**
 * Line ⇄ dot primitive: two equal rounded squares (the trailing and leading ends) whose top and
 * bottom edge lines are joined. For an axis-aligned span the hull is a single rounded rectangle,
 * so the corners never change — only the distance between the two ends does.
 */
fun CellPath.span(trailX: Float, leadX: Float, y: Float, cap: Float) {
    if (cap <= 0.001f) return
    val left = min(trailX, leadX); val right = maxOf(trailX, leadX) + cap
    cell(left, y, right - left, cap, Corners.all(TermCell.Corner))
}

/** Vertical counterpart of [span]. */
fun CellPath.spanVertical(x: Float, trailY: Float, leadY: Float, cap: Float) {
    if (cap <= 0.001f) return
    val top = min(trailY, leadY); val bottom = maxOf(trailY, leadY) + cap
    cell(x, top, cap, bottom - top, Corners.all(TermCell.Corner))
}

data class GlyphLayout(val unit: Float, val origin: Offset) {
    val size get() = Size(TermCell.GlyphWidth * unit, TermCell.GlyphHeight * unit)
}

fun DrawScope.glyphLayout(padding: Float = 0.3f): GlyphLayout {
    val unit = min(size.width / (TermCell.GlyphWidth + padding * 2), size.height / (TermCell.GlyphHeight + padding * 2))
    val origin = Offset(
        (size.width - TermCell.GlyphWidth * unit) / 2f,
        (size.height - TermCell.GlyphHeight * unit) / 2f,
    )
    return GlyphLayout(unit, origin)
}

private data class Slot(val x: Float, val y: Float)

private fun chevronSlots(link: Float): List<Slot> {
    val pitch = lerp(1.3f, TermCell.Pitch, link)
    // Anchor on the middle cell so the chevron opens symmetrically around the prompt's tip.
    val anchor = 2 * TermCell.Pitch
    return TermCell.Chevron.map { (c, r) -> Slot(anchor + (c - 2) * pitch, anchor + (r - 2) * pitch) }
}

/**
 * Draws the glyph. Joints are derived from the real overlap of neighbouring cells, so a joint
 * forms by itself whenever two cells grow (bloom) or move (link) far enough to share a corner.
 */
fun DrawScope.drawPromptGlyph(
    state: GlyphState,
    brush: Brush,
    seamColor: Color = TermColors.StatusBlue,
    layout: GlyphLayout = glyphLayout(),
    showSeams: Boolean = true,
) {
    val cp = CellPath(layout.unit, layout.origin)
    val slots = chevronSlots(state.link)
    val pitch = lerp(1.3f, TermCell.Pitch, state.link)
    val sizes = state.bloom.map { lerp(TermCell.Dot, 1f, it) }
    val seams = mutableListOf<Offset>()

    // ov: how far two facing corners overlap (0.1c in the icon, negative while apart).
    val overlap = FloatArray(4) { i -> (sizes[i] + sizes[i + 1]) / 2f - pitch }
    val join = FloatArray(4) { i -> smoothstep(0f, TermCell.Overlap, overlap[i]) }

    // Facing corners square off as the overlap closes; every other corner keeps 0.2c.
    val corners = MutableList(5) { floatArrayOf(TermCell.Corner, TermCell.Corner, TermCell.Corner, TermCell.Corner) }
    for (i in 0 until 4) {
        val dx = TermCell.Chevron[i + 1].first - TermCell.Chevron[i].first
        val rj = TermCell.Corner * (1f - join[i])
        if (dx > 0) { corners[i][2] = rj; corners[i + 1][0] = rj } else { corners[i][3] = rj; corners[i + 1][1] = rj }
    }
    slots.forEachIndexed { i, s ->
        val c = corners[i]
        cp.bloomCell(s.x, s.y, state.bloom[i], Corners(c[0], c[1], c[2], c[3]))
    }
    for (i in 0 until 4) {
        val dx = TermCell.Chevron[i + 1].first - TermCell.Chevron[i].first
        val p = slots[i]; val q = slots[i + 1]
        val hp = sizes[i] / 2f; val hq = sizes[i + 1] / 2f
        val pl = p.x + 0.5f - hp; val pr = p.x + 0.5f + hp; val pb = p.y + 0.5f + hp
        val ql = q.x + 0.5f - hq; val qr = q.x + 0.5f + hq; val qt = q.y + 0.5f - hq
        val f = TermCell.Fillet * smoothstep(0.35f, 1f, join[i])
        if (dx > 0) {
            if (overlap[i] > 0f) { cp.fillet(pr, qt, 1f, 0f, 0f, -1f, f); cp.fillet(ql, pb, -1f, 0f, 0f, 1f, f) }
            seams += Offset((pr + ql) / 2f, (pb + qt) / 2f)
        } else {
            if (overlap[i] > 0f) { cp.fillet(pl, qt, -1f, 0f, 0f, -1f, f); cp.fillet(qr, pb, 1f, 0f, 0f, 1f, f) }
            seams += Offset((pl + qr) / 2f, (pb + qt) / 2f)
        }
        // The neck: a bead that swells just before the corners meet, so contact is never a hard pop.
        val neck = smoothstep(-0.07f, 0.05f, overlap[i])
        if (neck > 0f) cp.dot(seams.last().x, seams.last().y, 0.16f * neck)
    }

    // The underscore is a span: its trailing end stays in the first slot, the leading end travels.
    val cap = lerp(TermCell.Dot, 1f, state.barCap)
    if (cap > 0.001f) {
        val inset = (1f - cap) / 2f
        val trail = slots[2].x + 1f + inset
        // Ends sit in the first and third slot of the 3c bar; extent 1 joins them into the line.
        cp.span(trail, trail + 2f * state.barExtent, slots[4].y + inset, cap)
    }
    drawPath(cp.path, brush)

    if (showSeams) {
        val seamAlpha = 1f - smoothstep(0.5f, 0.95f, state.link)
        if (seamAlpha > 0.01f) seams.forEach { m ->
            val center = layout.origin + m * layout.unit
            drawCircle(seamColor.copy(alpha = seamAlpha), radius = layout.unit * 0.09f, center = center)
            drawCircle(seamColor.copy(alpha = seamAlpha * 0.25f), radius = layout.unit * 0.22f, center = center)
        }
    }
}

/** Draws dashed construction guides (cell boxes, pitch grid and corner circles) over the glyph. */
fun DrawScope.drawGlyphGuides(layout: GlyphLayout, color: Color, accent: Color) {
    val u = layout.unit
    val o = layout.origin
    val stroke = Stroke(width = 1f * density)
    TermCell.Chevron.forEach { (c, r) ->
        val x = c * TermCell.Pitch; val y = r * TermCell.Pitch
        drawRect(color, o + Offset(x * u, y * u), Size(u, u), style = stroke)
        // The corner circle: a dot is exactly this circle — four of them make a cell.
        drawCircle(accent.copy(alpha = 0.7f), TermCell.Corner * u, o + Offset((x + TermCell.Corner) * u, (y + TermCell.Corner) * u), style = stroke)
    }
    for (k in 0 until 3) drawRect(color, o + Offset((2.8f + k) * u, 4 * TermCell.Pitch * u), Size(u, u), style = stroke)
    // Overlap squares: 0.1c where diagonal neighbours share a corner.
    for (i in 0 until 4) {
        val (c0, r0) = TermCell.Chevron[i]; val (c1, _) = TermCell.Chevron[i + 1]
        val x = if (c1 > c0) c1 * TermCell.Pitch else c0 * TermCell.Pitch
        val y = (r0 + 1) * TermCell.Pitch
        drawRect(accent, o + Offset(x * u, y * u), Size(TermCell.Overlap * u, TermCell.Overlap * u))
    }
}

fun DrawScope.maxDim() = max(size.width, size.height)
