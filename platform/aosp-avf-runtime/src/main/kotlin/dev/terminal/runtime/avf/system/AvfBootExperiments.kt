package dev.terminal.runtime.avf.system

import java.io.File
import java.util.Properties

/**
 * Debug-APK switches that isolate which VM setting a platform build rejects, by moving one setting
 * toward the platform Linux Terminal's known-good configuration. Defaults are the product
 * configuration. A file, not SharedPreferences, because the UI and :vmhost are separate processes.
 */
object AvfBootExperiments {
    data class Settings(
        /** `DEBUG_LEVEL_FULL` as the platform Terminal uses; fixed when a VM instance is created. */
        val debugLevelFull: Boolean = false,
        val autoMemoryBalloon: Boolean = true,
    ) {
        val active: Boolean get() = this != Settings()
    }

    fun read(filesDir: File): Settings = runCatching {
        val file = file(filesDir)
        if (!file.isFile || file.length() > 1024) return Settings()
        val values = Properties().apply { file.reader().use(::load) }
        Settings(debugLevelFull = values.getProperty("debugLevelFull") == "true",
            autoMemoryBalloon = values.getProperty("autoMemoryBalloon") != "false")
    }.getOrDefault(Settings())

    fun write(filesDir: File, settings: Settings) {
        val file = file(filesDir)
        if (!settings.active) { file.delete(); return }
        val temporary = File(filesDir, ".${file.name}.tmp")
        temporary.writeText("debugLevelFull=${settings.debugLevelFull}\nautoMemoryBalloon=${settings.autoMemoryBalloon}\n")
        check(temporary.renameTo(file)) { "Cannot save AVF boot experiments" }
    }

    private fun file(filesDir: File) = File(filesDir, "avf-boot-experiments.properties")
}
