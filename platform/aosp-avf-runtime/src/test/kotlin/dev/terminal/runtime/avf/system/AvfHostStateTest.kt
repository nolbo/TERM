package dev.terminal.runtime.avf.system

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AvfHostStateTest {
    private fun root(vararg files: Pair<String, String>): File = Files.createTempDirectory("avf-host").toFile().also { root ->
        for ((path, text) in files) File(root, path).apply { parentFile.mkdirs() }.writeText(text)
    }

    @Test fun recordsCpusMemoryAndImportanceAsSymbolicValues() {
        val root = root("sys/devices/system/cpu/online" to "0-5,7\n", "sys/devices/system/cpu/present" to "0-7\n",
            "proc/self/status" to "Name:\tvmhost\nCpus_allowed_list:\t0-3\nMems_allowed:\t1\n",
            "proc/meminfo" to "MemTotal: 11800000 kB\nMemAvailable:    3145728 kB\n")
        try {
            assertEquals(mapOf("cpus_online" to "0-5,7", "cpus_present" to "0-7", "cpus_allowed" to "0-3",
                "mem_available_mib" to "3072", "importance" to "125"), AvfHostState.snapshot(root) { 125 })
        } finally { root.deleteRecursively() }
    }

    @Test fun missingOrUnexpectedValuesAreOmittedRatherThanGuessed() {
        val root = root("sys/devices/system/cpu/online" to "all of them", "proc/self/status" to "Name:\tx\n")
        try {
            assertEquals(emptyMap<String, String>(), AvfHostState.snapshot(root) { null })
        } finally { root.deleteRecursively() }
    }
}
