package dev.terminal.runtime.rootless

import dev.terminal.runtime.native.NativeExecutableLoader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootlessEngineInfoTest {
    @get:Rule val temporary = TemporaryFolder()
    private val loader = object : NativeExecutableLoader {
        override fun resolvePackagedExecutable(name: String) = Result.success(File("/apk/lib$name.so"))
    }

    @Test fun unsupportedAbiDoesNotClaimRuntimeSupportOrProbeExecutables() {
        val info = RootlessEngineInfo.inspect(listOf("x86_64"), loader, temporary.newFile(), true) {
            fail("Unsupported executable must not run"); null
        }
        assertFalse(info.arm64)
        assertEquals(listOf("x86_64"), info.abis)
        assertFalse(info.prootAvailable)
        assertFalse(info.loaderAvailable)
        assertFalse(info.acceleration)
        assertNull(info.prootVersion)
    }

    @Test fun accelerationRequiresTheApkProfileAndItsReadableLibrary() {
        val library = temporary.newFile()
        val active = RootlessEngineInfo.inspect(listOf("arm64-v8a"), loader, library, true) { "5.1.107" }
        assertTrue(active.prootAvailable)
        assertTrue(active.acceleration)
        assertTrue(active.faststat)
        assertTrue("PROOT_FASTSTAT=2" in active.accelerationProfile)
        assertEquals(listOf("arm64-v8a"), active.abis)
        assertEquals(active, RootlessEngineInfo.fromJson(active.toJson()))
        assertEquals("5.1.107", active.prootVersion)
        assertFalse(RootlessEngineInfo.inspect(listOf("arm64-v8a"), loader, library, false) { null }.acceleration)
        assertFalse(RootlessEngineInfo.inspect(listOf("arm64-v8a"), loader, File("/missing"), true) { null }.faststat)
    }

    @Test fun missingLoaderAndUnknownVersionAreReportedHonestly() {
        val missingLoader = object : NativeExecutableLoader {
            override fun resolvePackagedExecutable(name: String) = if (name == "proot-loader")
                Result.failure<File>(IllegalStateException("Missing loader")) else loader.resolvePackagedExecutable(name)
        }
        val info = RootlessEngineInfo.inspect(listOf("arm64-v8a"), missingLoader, temporary.newFile(), true) { null }
        assertFalse(info.prootAvailable)
        assertFalse(info.loaderAvailable)
        assertFalse(info.acceleration)
        assertTrue(info.accelerationProfile.isEmpty())
        assertNull(info.prootVersion)
    }

    @Test fun engineV2IsReportedSeparatelyAndOldJsonStillParses() {
        val absent = RootlessEngineInfo.inspect(listOf("arm64-v8a"), loader, temporary.newFile(), false) { null }
        assertFalse(absent.engineV2Included)
        assertFalse(absent.engineV2Available)
        assertNull(absent.engineV2Sha256)
        val digest = "a".repeat(64)
        val included = RootlessEngineInfo.inspect(listOf("arm64-v8a"), loader, temporary.newFile(), false,
            engineV2Included = true, engineV2Sha256 = digest) { null }
        assertTrue(included.engineV2Included)
        assertTrue(included.engineV2Available)
        assertTrue(included.prootAvailable) // PRoot is unaffected.
        assertEquals(digest, included.engineV2Sha256)
        assertEquals(included, RootlessEngineInfo.fromJson(included.toJson()))
        val missing = object : NativeExecutableLoader {
            override fun resolvePackagedExecutable(name: String) = if (name == "ue2")
                Result.failure<File>(IllegalStateException("Missing ue2")) else loader.resolvePackagedExecutable(name)
        }
        val unpackaged = RootlessEngineInfo.inspect(listOf("arm64-v8a"), missing, temporary.newFile(), false,
            engineV2Included = true, engineV2Sha256 = digest) { null }
        assertTrue(unpackaged.engineV2Included)
        assertFalse(unpackaged.engineV2Available)
        assertFalse(RootlessEngineInfo.inspect(listOf("x86_64"), loader, temporary.newFile(), false,
            engineV2Included = true) { null }.engineV2Available)

        val old = org.json.JSONObject().put("arm64", true).put("prootAvailable", true).put("loaderAvailable", true)
            .put("acceleration", false).put("faststat", false).put("prootVersion", "5.1.107")
        val parsed = RootlessEngineInfo.fromJson(old)
        assertFalse(parsed.engineV2Included)
        assertFalse(parsed.engineV2Available)
        assertNull(parsed.engineV2Sha256)
        assertEquals("5.1.107", parsed.prootVersion)
    }
}
