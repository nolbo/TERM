package dev.terminal.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLayoutRulesTest {
    @Test fun shortValueStaysTrailing() {
        assertFalse(settingsValueBelowTitle(valueWidth = 120f, rowWidth = 1000f, maxTrailingWidth = 400f))
    }

    @Test fun valueWiderThanCapMovesBelowTitle() {
        assertTrue(settingsValueBelowTitle(valueWidth = 401f, rowWidth = 2000f, maxTrailingWidth = 400f))
    }

    @Test fun narrowRowMovesValueBelowTitleBeforeTheCap() {
        // 40% of a 600px row is 240px, below the 400px cap.
        assertTrue(settingsValueBelowTitle(valueWidth = 300f, rowWidth = 600f, maxTrailingWidth = 400f))
        assertFalse(settingsValueBelowTitle(valueWidth = 240f, rowWidth = 600f, maxTrailingWidth = 400f))
    }

    @Test fun contentBottomReservesToolbarKeyboardAndSystemBar() {
        assertEquals(48f, settingsContentBottom(systemBottom = 48f, imeBottom = 0f, fabTopFromBottom = null, gap = 16f))
        assertEquals(144f, settingsContentBottom(systemBottom = 48f, imeBottom = 0f, fabTopFromBottom = 128f, gap = 16f))
        assertEquals(300f, settingsContentBottom(systemBottom = 48f, imeBottom = 300f, fabTopFromBottom = 128f, gap = 16f))
        assertEquals(416f, settingsContentBottom(systemBottom = 48f, imeBottom = 300f, fabTopFromBottom = 400f, gap = 16f))
    }

    @Test fun valueRowsShowMoreLinesForMultiLineValues() {
        assertEquals(3, settingsValueMaxLines(singleLine = true))
        assertEquals(6, settingsValueMaxLines(singleLine = false))
    }

    @Test fun appConfirmsClipboardOnlyBeforeAndroid13() {
        assertFalse(systemShowsClipboardConfirmation(32))
        assertTrue(systemShowsClipboardConfirmation(33))
    }
}
