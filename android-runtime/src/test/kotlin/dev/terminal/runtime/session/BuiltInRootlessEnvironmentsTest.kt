package dev.terminal.runtime.session

import dev.terminal.runtime.rootless.RootlessEngine
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** First-run built-in Userspace Linux Environments: ue2 on a fresh 4 KiB-page install, legacy PRoot otherwise. */
class BuiltInRootlessEnvironmentsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val rootless = listOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH)
    private fun defaults(shell: String = "/bin/bash") = SessionRuntime.entries.map { runtime ->
        SessionProfile(SessionProfile.builtInId(runtime), when (runtime) {
            SessionRuntime.NATIVE -> "Native"; SessionRuntime.ROOTLESS -> "Debian"; SessionRuntime.ROOTLESS_UBUNTU -> "Ubuntu"
            SessionRuntime.ROOTLESS_ARCH -> "Arch"; SessionRuntime.AVF -> "AVF"
        }, runtime, shell)
    }
    private fun registry(files: File, engine: String?) = EnvironmentRegistry(StorageRegistry(files)) { engine }
    private fun builtInEnvironments(registry: EnvironmentRegistry, shell: String = "/bin/bash") =
        registry.transaction(defaults(shell)) {
            profiles().filter { it.builtIn && it.runtime in rootless }.associate { it.runtime to requireEnvironment(requireNotNull(it.environmentId)) }
        }

    @Test fun aFreshUe2DefaultInstallCreatesUe2BuiltInsOnIndependentStorage() {
        val files = temporary.newFolder()
        val registry = registry(files, RootlessEngine.UE2)
        val environments = builtInEnvironments(registry)
        assertEquals(rootless.toSet(), environments.keys)
        environments.values.forEach { environment ->
            assertEquals(RootlessEngine.UE2, environment.runtimeMetadata.engine)
            assertEquals(EnvironmentRuntime.ROOTLESS, environment.runtime)
            assertNotEquals("legacy", environment.storage.id)
            assertTrue(environment.internalStorageAccess)
        }
        assertEquals(mapOf(SessionRuntime.ROOTLESS to "env-Debian", SessionRuntime.ROOTLESS_UBUNTU to "env-Ubuntu",
            SessionRuntime.ROOTLESS_ARCH to "env-Arch"), environments.mapValues { it.value.name })
        registry.transaction(defaults()) {
            // No legacy Userspace Linux Environment is created; Native keeps its legacy default.
            assertTrue(all().none { it.runtime == EnvironmentRuntime.ROOTLESS && it.runtimeMetadata.engine == null })
            assertEquals("legacy", all().single { it.runtime == EnvironmentRuntime.NATIVE }.storage.id)
            // Launching a built-in resolves its ue2 Environment.
            val debian = profiles().single { it.id == SessionProfile.builtInId(SessionRuntime.ROOTLESS) }
            assertEquals(RootlessEngine.UE2, resolve(debian).executionEnvironment?.runtimeMetadata?.engine)
        }
        // Only the connection is stored: built-in profile defaults stay dynamic and no override is saved.
        val manifest = JSONObject(File(files, "storage-registry.json").readText())
        assertEquals(0, manifest.getJSONObject("profiles").length())
        registry.transaction(defaults("/bin/zsh")) {
            assertTrue(profiles().filter { it.builtIn }.all { it.shell == "/bin/zsh" })
        }
        // Decided once: the same Environments come back, whatever the policy says later.
        assertEquals(environments, builtInEnvironments(registry(files, null)))
        assertEquals(environments, builtInEnvironments(registry(files, RootlessEngine.UE2)))
    }

    @Test fun otherPageSizesKeepLegacyPRootBuiltInsAndNeverConvertThemLater() {
        val files = temporary.newFolder()
        val environments = builtInEnvironments(registry(files, null))
        environments.values.forEach {
            assertNull(it.runtimeMetadata.engine)
            assertEquals("legacy", it.storage.id)
        }
        assertEquals(environments, builtInEnvironments(registry(files, RootlessEngine.UE2)))
    }

    @Test fun anExistingInstallFromBeforeThePolicyIsNeverConverted() {
        val files = temporary.newFolder()
        val before = builtInEnvironments(registry(files, null))
        // The manifest an older app version wrote has no decision flag.
        val manifest = File(files, "storage-registry.json")
        manifest.writeText(JSONObject(manifest.readText()).apply {
            remove(EnvironmentRegistry.BUILT_IN_ROOTLESS_DECIDED)
        }.toString())
        assertEquals(before, builtInEnvironments(registry(files, RootlessEngine.UE2)))
    }

    @Test fun anyExistingStateMeansNotFresh() {
        // Legacy Userspace Linux files from an old version, with no manifest yet.
        val legacyFiles = temporary.newFolder()
        StorageRegistry(legacyFiles).root(StorageRegistry.Key(SessionRuntime.ROOTLESS, "legacy")).mkdirs()
        assertTrue(builtInEnvironments(registry(legacyFiles, RootlessEngine.UE2)).values.all { it.runtimeMetadata.engine == null })
        // Old profile preferences migrated into the manifest.
        val migrated = temporary.newFolder()
        val old = SessionProfile("old", "Old", SessionRuntime.NATIVE, "/system/bin/sh").resolve().toJson().toString()
        assertTrue(builtInEnvironments(EnvironmentRegistry(StorageRegistry(migrated) { mapOf("old" to old) }) { RootlessEngine.UE2 })
            .values.all { it.runtimeMetadata.engine == null })
        // A user Environment saved before any built-in default was seen.
        val saved = temporary.newFolder()
        registry(saved, RootlessEngine.UE2).transaction {
            save(SessionProfile("mine", "Mine", SessionRuntime.ROOTLESS, "/bin/bash", storageId = java.util.UUID.randomUUID().toString()))
        }
        assertTrue(builtInEnvironments(registry(saved, RootlessEngine.UE2)).values.all { it.runtimeMetadata.engine == null })
    }

    /** A manifest whose only state is one tombstone, adoption or reservation is an existing install too. */
    @Test fun anyRecordedTombstoneAdoptionOrPendingRestoreMeansNotFresh() {
        val uuid = { java.util.UUID.randomUUID().toString() }
        val debian = SessionRuntime.ROOTLESS.wireName
        val only = mapOf(
            "deleted" to { state: JSONObject ->
                state.put("deleted", org.json.JSONArray().put(JSONObject().put("runtime", debian).put("storageId", uuid())))
            },
            "deletedEnvironments" to { state: JSONObject -> state.put("deletedEnvironments", org.json.JSONArray().put(uuid())) },
            "legacyStorageIds" to { state: JSONObject -> state.put("legacyStorageIds", JSONObject().put(debian, uuid())) },
            "pendingEnvironmentRestores" to { state: JSONObject ->
                state.put("pendingEnvironmentRestores", JSONObject().put(uuid(),
                    Environment.create(SessionRuntime.ROOTLESS, "Restoring", internalStorageAccess = true).toJson()))
            },
        )
        only.forEach { (name, write) ->
            val files = temporary.newFolder()
            File(files, "storage-registry.json").writeText(JSONObject().put("profiles", JSONObject())
                .put("storages", org.json.JSONArray()).put("deleted", org.json.JSONArray()).apply { write(this) }.toString())
            val environments = builtInEnvironments(registry(files, RootlessEngine.UE2))
            assertEquals(name, rootless.toSet(), environments.keys)
            assertTrue(name, environments.values.all { it.runtimeMetadata.engine == null })
            val links = JSONObject(File(files, "storage-registry.json").readText()).optJSONObject("builtInEnvironments")
            assertTrue(name, links == null || links.length() == 0)
        }
    }

    @Test fun aTransactionWithoutBuiltInsDoesNotConsumeTheDecision() {
        val files = temporary.newFolder()
        registry(files, RootlessEngine.UE2).transaction { all() }
        assertTrue(builtInEnvironments(registry(files, RootlessEngine.UE2)).values.all { it.runtimeMetadata.engine == RootlessEngine.UE2 })
    }

    @Test fun aDeletedUe2BuiltInProfileReleasesItsEnvironment() {
        val files = temporary.newFolder()
        val registry = registry(files, RootlessEngine.UE2)
        val debian = builtInEnvironments(registry).getValue(SessionRuntime.ROOTLESS)
        registry.transaction(defaults()) {
            assertThrows(IllegalStateException::class.java) { requireDeletable(debian.id) }
            deleteProfile(SessionProfile.builtInId(SessionRuntime.ROOTLESS), builtIn = true)
            assertEquals(debian, requireDeletable(debian.id))
            assertTrue(profiles().none { it.id == SessionProfile.builtInId(SessionRuntime.ROOTLESS) })
        }
    }
}
