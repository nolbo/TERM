package dev.terminal.runtime.avf.system

import java.io.File

/**
 * Host state that decides whether crosvm can start: CPUs online and allowed for this process
 * (crosvm inherits the cpuset of the process that spawns virtmgr), and available memory.
 * Values are symbolic so they fit the metadata-only AVF diagnostic log.
 */
internal object AvfHostState {
    fun snapshot(root: File = File("/"), importance: () -> Int? = ::processImportance): Map<String, String> = buildMap {
        read(root, "sys/devices/system/cpu/online")?.let { put("cpus_online", it) }
        read(root, "sys/devices/system/cpu/present")?.let { put("cpus_present", it) }
        val status = read(root, "proc/self/status", maxChars = 16_384, firstLine = false)
        status?.lineSequence()?.firstOrNull { it.startsWith("Cpus_allowed_list:") }
            ?.substringAfter(':')?.trim()?.let(::symbolic)?.let { put("cpus_allowed", it) }
        val meminfo = read(root, "proc/meminfo", maxChars = 16_384, firstLine = false)
        meminfo?.lineSequence()?.firstOrNull { it.startsWith("MemAvailable:") }
            ?.let { Regex("""(\d+)\s*kB""").find(it)?.groupValues?.get(1)?.toLongOrNull() }
            ?.let { put("mem_available_mib", (it / 1024).toString()) }
        importance()?.let { put("importance", it.toString()) }
    }

    private fun read(root: File, path: String, maxChars: Int = 256, firstLine: Boolean = true): String? = runCatching {
        File(root, path).bufferedReader().use { reader ->
            val buffer = CharArray(maxChars)
            val count = reader.read(buffer)
            if (count <= 0) null else String(buffer, 0, count).let { if (firstLine) symbolic(it.lineSequence().first().trim()) else it }
        }
    }.getOrNull()

    private fun symbolic(value: String): String? = value.takeIf { it.isNotEmpty() && it.length <= 96 && it.matches(Regex("[0-9,-]+")) }

    private fun processImportance(): Int? = runCatching {
        android.app.ActivityManager.RunningAppProcessInfo().also(android.app.ActivityManager::getMyMemoryState).importance
    }.getOrNull()
}
