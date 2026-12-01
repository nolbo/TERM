package dev.terminal.runtime.rootless

import android.content.Context
import dev.terminal.runtime.native.ApkNativeExecutableLoader
import dev.terminal.runtime.native.NativeExecutableLoader
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Describes the installed APK engine only, never a distribution's files or state. */
data class RootlessEngineInfo(
    val arm64: Boolean,
    val prootAvailable: Boolean,
    val loaderAvailable: Boolean,
    val acceleration: Boolean,
    val faststat: Boolean,
    val prootVersion: String?,
    val abis: List<String> = emptyList(),
    val accelerationProfile: List<String> = emptyList(),
    /** The build packaged Userspace engine v2 (opt-in per Environment). */
    val engineV2Included: Boolean = false,
    /** libue2.so resolves through the allow-list and is executable. */
    val engineV2Available: Boolean = false,
    /** The pinned SHA-256 the build verified for libue2.so. */
    val engineV2Sha256: String? = null,
) {
    fun toJson() = JSONObject().put("arm64", arm64).put("prootAvailable", prootAvailable)
        .put("loaderAvailable", loaderAvailable).put("acceleration", acceleration).put("faststat", faststat)
        .put("prootVersion", prootVersion ?: JSONObject.NULL)
        .put("abis", org.json.JSONArray(abis)).put("accelerationProfile", org.json.JSONArray(accelerationProfile))
        .put("engineV2Included", engineV2Included).put("engineV2Available", engineV2Available)
        .put("engineV2Sha256", engineV2Sha256 ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject) = RootlessEngineInfo(json.getBoolean("arm64"), json.getBoolean("prootAvailable"),
            json.getBoolean("loaderAvailable"), json.getBoolean("acceleration"), json.getBoolean("faststat"),
            json.optString("prootVersion").takeUnless { it.isBlank() || it == "null" },
            json.optJSONArray("abis")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
            json.optJSONArray("accelerationProfile")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
            json.optBoolean("engineV2Included"), json.optBoolean("engineV2Available"),
            json.optString("engineV2Sha256").takeUnless { it.isBlank() || it == "null" })

        fun inspect(context: Context): RootlessEngineInfo = inspect(
            android.os.Build.SUPPORTED_ABIS.toList(), ApkNativeExecutableLoader(context),
            File(context.applicationInfo.nativeLibraryDir, "libproot-faststat.so"),
            dev.terminal.runtime.BuildConfig.ROOTLESS_ACCELERATION,
            engineV2Included = dev.terminal.runtime.BuildConfig.ROOTLESS_ENGINE_V2,
            engineV2Sha256 = dev.terminal.runtime.BuildConfig.ROOTLESS_ENGINE_V2_SHA256,
        )

        internal fun inspect(abis: List<String>, loader: NativeExecutableLoader, library: File,
            accelerationIncluded: Boolean, engineV2Included: Boolean = false, engineV2Sha256: String = "",
            version: (File) -> String? = ::probeVersion): RootlessEngineInfo {
            val arm64 = "arm64-v8a" in abis
            val proot = if (arm64) loader.resolvePackagedExecutable("proot").getOrNull() else null
            val loaderAvailable = arm64 && loader.resolvePackagedExecutable("proot-loader").isSuccess
            val available = proot != null && loaderAvailable
            val acceleration = available && accelerationIncluded && library.isFile && library.canRead()
            val faststat = acceleration && RootlessAccelerationProfile(library).hostEnvironment.contains("PROOT_FASTSTAT=2")
            return RootlessEngineInfo(arm64, available, loaderAvailable, acceleration, faststat,
                proot?.let { version(it) }, abis.toList(),
                if (acceleration) RootlessAccelerationProfile(library).hostEnvironment.toList() else emptyList(),
                engineV2Included,
                // Never executed here; only its packaging is checked.
                engineV2Included && arm64 && loader.resolvePackagedExecutable(RootlessEngine.UE2_EXECUTABLE).isSuccess,
                engineV2Sha256.takeIf { engineV2Included && it.isNotEmpty() })
        }

        private fun probeVersion(proot: File): String? = runCatching {
            val process = ProcessBuilder(proot.path, "--version").redirectErrorStream(true).start()
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) return@runCatching null
                val output = process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(2048)
                    val count = reader.read(buffer)
                    if (count < 0) "" else String(buffer, 0, count)
                }
                Regex("(?i)\\bproot\\s+(\\d+(?:\\.\\d+)+)").find(output)?.groupValues?.get(1)
            } finally {
                if (process.isAlive) process.destroyForcibly()
                process.inputStream.close()
                process.outputStream.close()
                process.errorStream.close()
            }
        }.getOrNull()
    }
}
