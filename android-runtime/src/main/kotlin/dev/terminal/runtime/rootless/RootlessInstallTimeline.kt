package dev.terminal.runtime.rootless

import java.io.File

/**
 * When each installation phase started, for comparing engines on a device without a stopwatch.
 * After a successful installation or repair the phases and their durations are appended to
 * `/var/lib/terminal-environment/install-timing` inside the rootfs, where a guest can read them.
 */
internal class RootlessInstallTimeline(private val clock: () -> Long) {
    private val starts = mutableListOf<Pair<RootlessPhase, Long>>()

    fun reset() = synchronized(starts) { starts.clear() }

    /** Records [phase] when it differs from the phase in progress. */
    fun record(phase: RootlessPhase) = synchronized(starts) {
        if (starts.lastOrNull()?.first != phase) starts += phase to clock()
    }

    /** Whether anything was installed or repaired (not just checked) since [reset]. */
    fun installedSomething(): Boolean = synchronized(starts) { starts.any { it.first in WORK } }

    /** One entry: a header, then `<PHASE> <seconds>` per phase in order, then the total. */
    fun entry(engine: String, wallClockMillis: Long, end: Long = clock()): String = synchronized(starts) {
        buildString {
            append("# ").append(wallClockMillis / 1000).append(" engine=").append(engine).append('\n')
            starts.forEachIndexed { index, (phase, start) ->
                val until = starts.getOrNull(index + 1)?.second ?: end
                append(phase.name).append(' ').append(seconds(until - start)).append('\n')
            }
            append("TOTAL ").append(seconds(end - (starts.firstOrNull()?.second ?: end))).append('\n')
        }
    }

    /** Appends [entry] to the rootfs's timing file; best effort, never fails an installation. */
    fun write(rootfs: File, entry: String) {
        runCatching {
            val file = File(rootfs, FILE)
            // Never through a symbolic link or into a ue2 stub that a guest put in its place.
            if (file.parentFile?.isDirectory == true && !java.nio.file.Files.isSymbolicLink(file.toPath()) &&
                Ue2LinkStore.stubOf(file.toPath()) == null) file.appendText(entry)
        }
    }

    companion object {
        const val FILE = "var/lib/terminal-environment/install-timing"
        private val WORK = setOf(RootlessPhase.DOWNLOAD, RootlessPhase.EXTRACT, RootlessPhase.PACKAGES,
            RootlessPhase.PACKAGE_INDEX, RootlessPhase.PACKAGE_INSTALL)

        private fun seconds(millis: Long) = String.format(java.util.Locale.ROOT, "%.1f", millis.coerceAtLeast(0) / 1000.0)
    }
}
