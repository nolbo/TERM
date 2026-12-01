package dev.terminal.runtime.session

import dev.terminal.runtime.backup.requireBackupSupported
import dev.terminal.runtime.rootless.RootlessEngine
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EnvironmentEngineTest {
    private fun record(runtime: String, distribution: String?, metadata: JSONObject) = JSONObject()
        .put("id", "6f1c2a8e-0d4b-4e55-9a6b-1f2e3d4c5b6a").put("name", "Recorded").put("runtime", runtime)
        .put("distribution", distribution ?: JSONObject.NULL).put("storageId", "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")
        .put("runtimeMetadata", metadata).put("createdAt", 1_700_000_000_000L).put("internalStorageAccess", false)

    @Test fun recordsWithoutAnEngineStayByteIdentical() {
        for (runtime in SessionRuntime.entries) {
            val environment = Environment.create(runtime, "Environment")
            assertNull(environment.runtimeMetadata.engine)
            val encoded = environment.toJson().toString()
            assertFalse(encoded.contains("engine"))
            assertEquals(encoded, Environment.fromJson(JSONObject(encoded)).toJson().toString())
        }
        val stored = record("ROOTLESS", "DEBIAN", JSONObject().put("rootfsLayout", "rootfs")).toString()
        assertEquals(stored, Environment.fromJson(JSONObject(stored)).toJson().toString())
    }

    @Test fun ue2RoundTripsOnlyForRootless() {
        for (runtime in listOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH)) {
            val environment = Environment.create(runtime, "Engine v2", rootlessEngine = RootlessEngine.UE2)
            assertEquals("ue2", environment.runtimeMetadata.engine)
            assertEquals("ue2", environment.toJson().getJSONObject("runtimeMetadata").getString("engine"))
            val parsed = Environment.fromJson(JSONObject(environment.toJson().toString()))
            assertEquals(environment, parsed)
            assertEquals(environment.toJson().toString(), parsed.toJson().toString())
        }
        for (runtime in listOf(SessionRuntime.NATIVE, SessionRuntime.AVF)) {
            assertTrue(runCatching { Environment.create(runtime, "No engine", rootlessEngine = RootlessEngine.UE2) }
                .exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { Environment.fromJson(record("NATIVE", null, JSONObject().put("engine", "ue2"))) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { Environment.fromJson(record("AVF", "DEBIAN",
            JSONObject().put("vmInstanceId", "default").put("engine", "ue2"))) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun unknownEnginesFailClosedInsteadOfFallingBackToPRoot() {
        for (engine in listOf<Any>("proot", "", "UE2", "ue3", JSONObject.NULL, 2)) {
            val json = record("ROOTLESS", "DEBIAN", JSONObject().put("rootfsLayout", "rootfs").put("engine", engine))
            assertTrue(engine.toString(), runCatching { Environment.fromJson(json) }.isFailure)
        }
        assertTrue(runCatching { Environment.create(SessionRuntime.ROOTLESS, "Unknown", rootlessEngine = "proot") }.isFailure)
        // The engine is part of the immutable identity a launch snapshot must match.
        val pRoot = Environment.create(SessionRuntime.ROOTLESS, "Same")
        assertNotEquals(pRoot.runtimeMetadata, pRoot.runtimeMetadata.copy(engine = RootlessEngine.UE2))
    }

    @Test fun newEnvironmentsArePRootUnlessUe2IsChosenExplicitly() {
        // No build-time default: only an explicit engine (the Labs-revealed choice) records ue2.
        for (runtime in SessionRuntime.entries) assertNull(Environment.create(runtime, "Default").runtimeMetadata.engine)
        assertEquals(RootlessEngine.UE2, Environment.create(SessionRuntime.ROOTLESS, "Chosen",
            rootlessEngine = RootlessEngine.UE2).runtimeMetadata.engine)
    }

    @Test fun everyBuildShipsTheEnginePinnedInTheRepository() {
        // The committed payload is the default source, so BuildConfig reports ue2 without any Gradle property.
        assertTrue(dev.terminal.runtime.BuildConfig.ROOTLESS_ENGINE_V2)
        fun repositoryFile(path: String) = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .map { java.io.File(it, "android-runtime/$path") }.firstOrNull { it.exists() }
            ?: java.io.File(path).absoluteFile
        val pin = repositoryFile("rootless-engine-v2.sha256").readText().trim()
        assertEquals(pin, dev.terminal.runtime.BuildConfig.ROOTLESS_ENGINE_V2_SHA256)
        // Hash the committed payload itself: BuildConfig is derived from the pin, so only this catches a
        // missing, replaced or non-executable binary at unit-test time.
        val payload = repositoryFile("src/main/rootless/ue2/ue2")
        assertTrue("committed ue2 payload is missing: $payload", payload.isFile)
        assertTrue("committed ue2 payload lost its executable bit", payload.canExecute())
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(payload.readBytes())
            .joinToString("") { "%02x".format(it) }
        assertEquals(pin, digest)
        // Maintainers copy the pin from the manifest written next to the payload.
        val manifest = JSONObject(repositoryFile("src/main/rootless/ue2/ue2-runtime.json").readText())
        assertEquals(pin, manifest.getString("sha256"))
        assertEquals(payload.length(), manifest.getLong("size"))
    }

    @Test fun ue2EnvironmentsAreRefusedForBackupWhilePRootStaysAllowed() {
        requireBackupSupported(Environment.create(SessionRuntime.ROOTLESS, "PRoot"))
        requireBackupSupported(Environment.create(SessionRuntime.NATIVE, "Native"))
        val refused = runCatching { requireBackupSupported(Environment.create(SessionRuntime.ROOTLESS, "ue2", rootlessEngine = RootlessEngine.UE2)) }
        assertTrue(refused.exceptionOrNull() is IllegalArgumentException)
        assertTrue(refused.exceptionOrNull()?.message.orEmpty().contains("ue2"))
        assertTrue(runCatching { requireBackupSupported(Environment.create(SessionRuntime.AVF, "AVF")) }.isFailure)
    }
}
