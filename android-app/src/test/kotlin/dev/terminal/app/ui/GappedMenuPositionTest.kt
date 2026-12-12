package dev.terminal.app.ui

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Test

class GappedMenuPositionTest {
    private val window = IntSize(1080, 2400)
    private val anchor = IntRect(20, 80, 480, 210)

    @Test fun shadowInsetKeepsTheVisibleGroupsOnTheAnchorAndGap() {
        val popup = IntSize(660, 1000)
        // Below and start-aligned: the groups (inset 24 px) start at the anchor's start, 24 px below it.
        val below = gappedMenuPosition(IntOffset(anchor.left, anchor.bottom), anchor, window, popup, gap = 24, inset = 24)
        assertEquals(IntOffset(0, anchor.bottom), below) // x clamps at the window edge
        val inner = IntRect(100, 80, 560, 210)
        val start = gappedMenuPosition(IntOffset(inner.left, inner.bottom), inner, window, popup, gap = 24, inset = 24)
        assertEquals(IntOffset(inner.left - 24, inner.bottom + 24 - 24), start)
        // End-aligned: the groups' end edge stays on the anchor's end edge.
        val narrow = IntSize(400, 1000)
        val end = gappedMenuPosition(IntOffset(inner.right - narrow.width, inner.bottom), inner, window, narrow, gap = 24, inset = 24)
        assertEquals(inner.right - narrow.width + 24, end.x)
        // Above: the groups end the gap above the anchor.
        val high = IntRect(100, 2000, 560, 2130)
        val above = gappedMenuPosition(IntOffset(high.left, high.top - popup.height), high, window, popup, gap = 24, inset = 24)
        assertEquals(high.top - popup.height - 24 + 24, above.y)
    }

    @Test fun withoutInsetOnlyTheGapApplies() {
        val popup = IntSize(600, 900)
        assertEquals(IntOffset(anchor.left, anchor.bottom + 24),
            gappedMenuPosition(IntOffset(anchor.left, anchor.bottom), anchor, window, popup, gap = 24, inset = 0))
    }
}
