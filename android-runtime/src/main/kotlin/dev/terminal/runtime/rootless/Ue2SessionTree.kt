package dev.terminal.runtime.rootless

import java.io.File

/**
 * The processes of a ue2 session. Its supervisor is a child subreaper, so every process the
 * session started and that is still running is a descendant of it. PRoot ends every tracee when
 * it is killed; ending a ue2 session the same way means signalling that tree.
 */
internal object Ue2SessionTree {
    /** Descendants of [pid], parents before children, from the kernel's per-thread child lists. */
    fun descendants(pid: Int, proc: File = File("/proc")): List<Int> {
        val found = LinkedHashSet<Int>()
        val pending = ArrayDeque(listOf(pid))
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            val tasks = File(proc, "$parent/task").listFiles() ?: continue
            for (task in tasks) {
                val children = runCatching { File(task, "children").readText() }.getOrDefault("")
                children.split(' ').mapNotNull(String::toIntOrNull).forEach { child ->
                    if (child != pid && found.add(child)) pending.addLast(child)
                }
            }
        }
        return found.toList()
    }

    /**
     * Kills every descendant of [pid], again while new ones appear (a process may fork while the
     * others die), at most [rounds] times. The supervisor itself is left to the caller.
     */
    fun killDescendants(pid: Int, kill: (Int) -> Unit, proc: File = File("/proc"), rounds: Int = 8) {
        repeat(rounds) {
            val tree = descendants(pid, proc)
            if (tree.isEmpty()) return
            tree.forEach(kill)
        }
    }
}
