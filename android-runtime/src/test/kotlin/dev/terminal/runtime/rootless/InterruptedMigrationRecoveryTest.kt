package dev.terminal.runtime.rootless

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InterruptedMigrationRecoveryTest {
    private class Journal(var pending: Boolean, val owner: String?)
    private class Backend(val name: String, val journal: Journal) : InterruptedMigrationRecovery.Owner {
        var recoveries = 0
        override fun hasInterruptedMigration() = journal.pending && journal.owner == name
        override suspend fun recover(): Result<Unit> { recoveries++; journal.pending = false; return Result.success(Unit) }
    }

    @Test fun nothingRunsWithoutAJournal() = runBlocking {
        val journal = Journal(false, "DEBIAN")
        val debian = Backend("DEBIAN", journal)
        var exclusions = 0
        assertEquals(InterruptedMigrationRecovery.Outcome.NONE, InterruptedMigrationRecovery.run({ journal.pending },
            mapOf("DEBIAN" to debian), { _, work -> exclusions++; work() }))
        assertEquals(0, exclusions)
    }

    @Test fun theOwningDistributionRecoversInsideTheExclusion() = runBlocking {
        val journal = Journal(true, "UBUNTU")
        val debian = Backend("DEBIAN", journal)
        val ubuntu = Backend("UBUNTU", journal)
        val recovered = mutableListOf<String>()
        var excludedFor: String? = null
        val outcome = InterruptedMigrationRecovery.run({ journal.pending }, mapOf("DEBIAN" to debian, "UBUNTU" to ubuntu),
            { runtime, work -> excludedFor = runtime; work() }, recovered = { recovered += it })
        assertEquals(InterruptedMigrationRecovery.Outcome.RECOVERED, outcome)
        assertEquals("UBUNTU", excludedFor)
        assertEquals(listOf("UBUNTU"), recovered)
        assertEquals(0, debian.recoveries); assertEquals(1, ubuntu.recoveries)
    }

    @Test fun openSessionsDeferRecoveryAndKeepTheJournal() = runBlocking {
        val journal = Journal(true, "DEBIAN")
        val debian = Backend("DEBIAN", journal)
        val failures = mutableListOf<Throwable>()
        val outcome = InterruptedMigrationRecovery.run({ journal.pending }, mapOf("DEBIAN" to debian),
            { _, _ -> error("close every session first") }, deferred = { failures += it })
        assertEquals(InterruptedMigrationRecovery.Outcome.DEFERRED, outcome)
        assertTrue(journal.pending)
        assertEquals(0, debian.recoveries)
        assertEquals(1, failures.size)
        // Once every session is closed, the next attempt recovers it.
        assertEquals(InterruptedMigrationRecovery.Outcome.RECOVERED, InterruptedMigrationRecovery.run({ journal.pending },
            mapOf("DEBIAN" to debian), { _, work -> work() }))
        assertEquals(1, debian.recoveries)
    }

    @Test fun anUnrecognizedJournalIsLeftForInspection() = runBlocking {
        val journal = Journal(true, null)
        val debian = Backend("DEBIAN", journal)
        assertEquals(InterruptedMigrationRecovery.Outcome.UNKNOWN_OWNER, InterruptedMigrationRecovery.run({ journal.pending },
            mapOf("DEBIAN" to debian), { _, work -> work() }))
        assertEquals(0, debian.recoveries)
    }
}
