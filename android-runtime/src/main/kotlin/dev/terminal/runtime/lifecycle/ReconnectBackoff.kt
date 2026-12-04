package dev.terminal.runtime.lifecycle

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded retry rate. Explicit work wakes an outstanding delay without dropping healthy links. */
class ReconnectBackoff(private val delaysMs: List<Long> = listOf(2_000, 4_000, 8_000, 15_000, 30_000, 60_000, 120_000)) {
    init { require(delaysMs.isNotEmpty() && delaysMs.all { it > 0 }) }
    @Volatile private var attempt = 0
    /** True while a failed attempt has lengthened the next delay; reading it takes no lock. */
    val backedOff: Boolean get() = attempt > 0
    private val resetSignal = Channel<Unit>(Channel.CONFLATED)
    @Synchronized fun nextDelayMs(): Long = delaysMs[attempt].also {
        if (attempt < delaysMs.lastIndex) attempt++
    }
    @Synchronized fun reset() { attempt = 0; resetSignal.trySend(Unit) }
    suspend fun awaitRetry(onWait: (Long) -> Unit = {}) {
        // A reset before this failed attempt already affected nextDelayMs().
        resetSignal.tryReceive()
        val delay = nextDelayMs()
        runCatching { onWait(delay) }
        withTimeoutOrNull(delay) { resetSignal.receive() }
    }
}

internal fun reconnectNeeded(runningSessions: Int, pendingWork: Int, guestWork: Boolean, startedEnvironments: Int): Boolean =
    runningSessions > 0 || pendingWork > 0 || guestWork || startedEnvironments > 0
