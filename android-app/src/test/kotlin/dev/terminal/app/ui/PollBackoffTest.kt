package dev.terminal.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PollBackoffTest {
    @Test fun unchangedResultsBackOffAndChangesOrBusyWorkRestoreTheFastInterval() {
        val backoff = PollBackoff(1_000, 8_000)
        assertEquals(1_000, backoff.next("a"))
        assertEquals(2_000, backoff.next("a"))
        assertEquals(4_000, backoff.next("a"))
        assertEquals(8_000, backoff.next("a"))
        assertEquals(8_000, backoff.next("a"))
        assertEquals(1_000, backoff.next("b"))
        assertEquals(2_000, backoff.next("b"))
        assertEquals(1_000, backoff.next("b", busy = true))
        assertEquals(1_000, backoff.next("b", busy = true))
    }

    @Test fun theFirstNullResultIsTreatedAsAChange() {
        assertEquals(500, PollBackoff(500, 4_000).next(null))
    }
}
