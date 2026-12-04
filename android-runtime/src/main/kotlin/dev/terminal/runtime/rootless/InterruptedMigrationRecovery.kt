package dev.terminal.runtime.rootless

/**
 * Decides and runs automatic recovery of an interrupted old native-hardlink conversion
 * (docs/ROOTLESS_MIGRATION.md). The journal's own recover() restores or finishes the trees; this
 * only selects the owning distribution and runs it inside the caller's all-runtime exclusion.
 */
internal object InterruptedMigrationRecovery {
    interface Owner {
        fun hasInterruptedMigration(): Boolean
        suspend fun recover(): Result<Unit>
    }

    enum class Outcome { NONE, UNKNOWN_OWNER, RECOVERED, DEFERRED }

    /**
     * [exclusive] runs its block while every runtime is idle and session creation is excluded, or
     * throws (for example, because a session is still open). The journal is then left untouched.
     */
    suspend fun <K> run(pending: () -> Boolean, owners: Map<K, Owner>,
        exclusive: suspend (K, suspend () -> Unit) -> Unit, recovered: (K) -> Unit = {},
        deferred: (Throwable) -> Unit = {}): Outcome {
        if (!pending()) return Outcome.NONE
        val owner = owners.entries.firstOrNull { it.value.hasInterruptedMigration() } ?: return Outcome.UNKNOWN_OWNER
        var done = false
        return try {
            exclusive(owner.key) {
                // Re-check inside the exclusion: another caller may have finished it first.
                if (owner.value.hasInterruptedMigration()) {
                    owner.value.recover().getOrThrow()
                    done = true
                }
            }
            if (done) recovered(owner.key)
            if (done || !pending()) Outcome.RECOVERED else Outcome.DEFERRED
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            deferred(failure)
            Outcome.DEFERRED
        }
    }
}
