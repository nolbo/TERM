package dev.terminal.runtime.lifecycle

/**
 * Admits a Binder caller only when it is this app's main UI process. Native/Rootless guest code
 * runs under the app UID, so the UID alone proves nothing; ActivityManager must list the PID as
 * the package's own process. That lookup is an IPC, so a verified PID is remembered only while
 * its identity is provable without one:
 *
 *  - its /proc start time is readable and unchanged (a reused PID has a different start time), or
 *  - a Binder object that process registered with this service is still alive (a PID cannot be
 *    reused while its process, and therefore that Binder, lives).
 *
 * Anything else, including an unreadable start time with no live registration, is verified
 * again with ActivityManager. Release app processes are non-dumpable, so their /proc entries are
 * usually hidden from :vmhost; the registration pin is what makes the cache effective there.
 */
internal class HostUiCallerVerifier(
    private val ownUid: Int,
    private val isUiProcess: (pid: Int, uid: Int) -> Boolean,
    private val startTime: (pid: Int) -> Long? = { dev.terminal.runtime.session.processMemoryIdentity(it)?.startTicks },
) {
    private class Pin(val alive: () -> Boolean)
    private class Entry(val start: Long?, val pins: MutableList<Pin> = mutableListOf())
    private val entries = HashMap<Int, Entry>()

    fun enforce(uid: Int, pid: Int) {
        if (uid != ownUid || pid <= 0) throw SecurityException("UNAUTHORIZED")
        if (cached(pid)) return
        if (!isUiProcess(pid, uid)) {
            synchronized(entries) { entries.remove(pid) }
            throw SecurityException("UNAUTHORIZED")
        }
        val start = startTime(pid) ?: return
        synchronized(entries) {
            val existing = entries[pid]
            if (existing?.start != start) remember(pid, Entry(start, existing?.pins?.filterTo(mutableListOf()) { it.alive() } ?: mutableListOf()))
        }
    }

    /**
     * Called only after [enforce] admitted [pid] in the same Binder transaction: [alive] reports a
     * Binder owned by that process, and [onDeath] registers a callback for its death.
     */
    fun pin(pid: Int, alive: () -> Boolean, onDeath: (() -> Unit) -> Unit) {
        val pin = Pin(alive)
        synchronized(entries) {
            val entry = entries[pid] ?: Entry(null).also { remember(pid, it) }
            entry.pins.removeAll { !it.alive() }
            if (entry.pins.size < MAX_PINS) entry.pins += pin
        }
        runCatching { onDeath { forget(pid, pin) } }.onFailure { forget(pid, pin) }
    }

    private fun forget(pid: Int, pin: Pin) = synchronized(entries) {
        val entry = entries[pid] ?: return@synchronized
        entry.pins.remove(pin)
        if (entry.pins.isEmpty() && entry.start == null) entries.remove(pid)
    }

    private fun cached(pid: Int): Boolean {
        val entry = synchronized(entries) { entries[pid] } ?: return false
        if (synchronized(entries) { entry.pins.any { it.alive() } }) return true
        val start = entry.start ?: return false
        return startTime(pid) == start
    }

    private fun remember(pid: Int, entry: Entry) {
        if (entries.size >= MAX_PROCESSES && pid !in entries) {
            entries.entries.removeAll { (_, value) -> value.pins.none { it.alive() } }
            if (entries.size >= MAX_PROCESSES) entries.clear()
        }
        entries[pid] = entry
    }

    private companion object {
        const val MAX_PROCESSES = 8
        const val MAX_PINS = 64
    }
}
