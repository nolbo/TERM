package dev.terminal.runtime.lifecycle

/**
 * Coalesces runtime state-change topics into invalidation notifications.
 *
 * [signal] only records topics and schedules a flush; it never publishes on the caller's thread, so
 * producers may signal while holding registry, job or lock monitors. The first change after a quiet
 * period publishes without delay; further changes within [minIntervalMs] of a publication share one
 * trailing publication carrying every topic seen meanwhile. A progress flood therefore produces at
 * most one notification per interval for all topics together.
 */
internal class RuntimeStateChanges(
    private val schedule: (delayMs: Long, flush: () -> Unit) -> Unit,
    private val now: () -> Long,
    private val minIntervalMs: Long = DEFAULT_INTERVAL_MS,
    private val publish: (topics: Int) -> Unit,
) {
    private var pending = 0
    private var scheduled = false
    private var lastPublished: Long? = null

    init { require(minIntervalMs >= 0) }

    fun signal(topics: Int) {
        if (topics == 0) return
        val delay = synchronized(this) {
            pending = pending or topics
            if (scheduled) return
            scheduled = true
            lastPublished?.let { (it + minIntervalMs - now()).coerceIn(0, minIntervalMs) } ?: 0L
        }
        schedule(delay, ::flush)
    }

    private fun flush() {
        val topics = synchronized(this) {
            scheduled = false
            lastPublished = now()
            pending.also { pending = 0 }
        }
        if (topics != 0) publish(topics)
    }

    companion object { const val DEFAULT_INTERVAL_MS = 250L }
}
