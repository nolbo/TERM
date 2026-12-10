package dev.terminal.app.ui

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoFingerSwipeTrackerTest {
    private fun tracker() = TwoFingerSwipeTracker(distance = 100f, claimSlop = 16f)
    private fun two(y0: Float, y1: Float = y0, x0: Float = 100f, x1: Float = 300f) =
        mapOf(1L to Offset(x0, y0), 2L to Offset(x1, y1))

    @Test fun twoFingersMovingDownOrUpTogetherAreReportedOnce() {
        val down = tracker()
        assertNull(down.update(mapOf(1L to Offset(100f, 500f))))
        assertNull(down.update(two(500f)))
        assertNull(down.update(two(560f)))
        assertEquals(TwoFingerSwipe.Down, down.update(two(620f, 610f)))
        assertNull(down.update(two(800f)))
        val up = tracker()
        up.update(two(500f))
        assertEquals(TwoFingerSwipe.Up, up.update(two(380f, 390f)))
    }

    @Test fun parallelMovementIsClaimedBeforeTheSwipeDistanceDespiteSpanDrift() {
        val tracker = tracker()
        tracker.update(two(500f))
        // 20 px down together while the fingers drift 6 px closer: claimed long before 100 px.
        assertNull(tracker.update(two(520f, x0 = 103f, x1 = 297f)))
        assertTrue(tracker.claimed)
        // After the claim, further drift no longer turns the gesture into a pinch.
        assertEquals(TwoFingerSwipe.Down, tracker.update(two(620f, x0 = 130f, x1 = 270f)))
        tracker.update(emptyMap())
        assertFalse(tracker.claimed)
    }

    @Test fun aPinchIsNeverClaimed() {
        val tracker = tracker()
        tracker.update(two(500f))
        // Span grows 40 px while the fingers move only 10 px down together.
        assertNull(tracker.update(two(510f, x0 = 80f, x1 = 320f)))
        assertFalse(tracker.claimed)
        assertNull(tracker.update(two(700f)))
        assertFalse(tracker.claimed)
    }

    @Test fun pinchHorizontalMovementAndThirdFingerAreNotSwipes() {
        val pinch = tracker()
        pinch.update(two(500f))
        // The span grows by 120 px: a pinch, even if both fingers also moved down.
        assertNull(pinch.update(two(620f, x0 = 40f, x1 = 360f)))
        assertNull(pinch.update(two(700f)))

        val sideways = tracker()
        sideways.update(two(500f))
        assertNull(sideways.update(two(520f, x0 = 220f, x1 = 420f)))
        assertNull(sideways.update(two(640f, x0 = 220f, x1 = 420f)))

        val three = tracker()
        three.update(two(500f))
        assertNull(three.update(two(520f) + (3L to Offset(500f, 520f))))
        assertNull(three.update(two(700f)))
    }

    @Test fun oppositeDirectionsAndALiftedFingerEndTheGestureUntilAllFingersLift() {
        val opposite = tracker()
        opposite.update(two(500f))
        // Opposite movement changes the span, so it ends as a pinch.
        assertNull(opposite.update(two(620f, 380f, x0 = 200f, x1 = 200f)))

        val lifted = tracker()
        lifted.update(two(500f))
        assertNull(lifted.update(mapOf(1L to Offset(100f, 520f))))
        assertNull(lifted.update(two(700f)))
        lifted.update(emptyMap())
        lifted.update(two(500f))
        assertEquals(TwoFingerSwipe.Down, lifted.update(two(620f)))
    }
}
