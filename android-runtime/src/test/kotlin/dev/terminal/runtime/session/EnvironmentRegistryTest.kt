package dev.terminal.runtime.session

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EnvironmentRegistryTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun profile(id: String = UUID.randomUUID().toString(), runtime: SessionRuntime = SessionRuntime.ROOTLESS,
        storage: String = UUID.randomUUID().toString()) = SessionProfile(id, "Development", runtime, "/bin/bash", storageId = storage)

    @Test fun defaultEnvironmentNamesUseTheProfileAndKeepUnreferencedNamesReserved() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        registry.transaction {
            val first = save(profile())
            assertEquals("Development", requireEnvironment(requireNotNull(first.environmentId)).name)
            val second = save(profile(runtime = SessionRuntime.NATIVE))
            assertEquals("Development (2)", requireEnvironment(requireNotNull(second.environmentId)).name)
            deleteProfile(first.id, false)
            val third = save(profile(runtime = SessionRuntime.ROOTLESS_UBUNTU))
            assertEquals("Development (3)", requireEnvironment(requireNotNull(third.environmentId)).name)
            val custom = Environment.create(SessionRuntime.ROOTLESS, "My environment")
            save(profile(), custom)
            assertEquals(custom.name, requireEnvironment(custom.id).name)
        }
        EnvironmentRegistry(registry.storage).transaction {
            assertEquals(setOf("Development", "Development (2)", "Development (3)", "My environment"),
                all().map { it.name }.toSet())
        }
    }

    @Test fun defaultEnvironmentNamesBoundThePrefixAndSuffixWithoutSplittingUnicode() {
        assertEquals("Development", EnvironmentRegistry.defaultEnvironmentName(" Development "))
        // Without runtime resources (JVM) the default is the bare profile name.
        val profileName = "x".repeat(119) + "😀tail"
        val first = EnvironmentRegistry.defaultEnvironmentName(profileName)
        val second = EnvironmentRegistry.defaultEnvironmentName(profileName, listOf(first))
        listOf(first, second).forEach { name ->
            assertTrue(name.startsWith("x".repeat(100)))
            assertTrue(name.length <= StorageRegistry.MAX_NAME_LENGTH)
            assertTrue(name.none { it.isSurrogate() })
        }
        assertTrue(second.endsWith(" (2)"))
    }

    @Test fun avfDistributionsKeepIndependentStorageAndAuthoritativeLaunchMetadata() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        val environments = EnvironmentDistribution.entries.map { distribution ->
            Environment.create(SessionRuntime.AVF, distribution.name, avfDistribution = distribution)
        }
        val profiles = registry.transaction { environments.map { save(profile(runtime = SessionRuntime.AVF), it) } }
        val reopened = EnvironmentRegistry(registry.storage)
        reopened.transaction {
            profiles.zip(environments).forEach { (profile, environment) ->
                if (environment.distribution != EnvironmentDistribution.DEBIAN) {
                    assertThrows(IllegalStateException::class.java) {
                        resolveLaunch(profile.resolve(environment.copy(distribution = EnvironmentDistribution.DEBIAN)))
                    }
                }
                val launch = resolveLaunch(profile.resolve(environment))
                assertEquals(environment, launch.executionEnvironment)
                assertEquals(SessionRuntime.AVF, launch.runtime)
                assertEquals(environment.distribution, Environment.fromJson(environment.toJson()).distribution)
                assertEquals(environment.storage.id, environment.runtimeMetadata.vmInstanceId)
            }
            assertEquals(3, all().map { it.storageKey }.distinct().size)
            assertEquals(EnvironmentDistribution.DEBIAN, Environment.create(SessionRuntime.AVF, "Legacy").distribution)
        }
    }

    @Test fun deletionRemovesDistributionsWithReadOnlyDirectoriesAndPreservesOtherData() {
        for (runtime in listOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH)) {
            val files = temporary.newFolder()
            val registry = EnvironmentRegistry(files)
            val environment = Environment.create(runtime, "Delete distribution")
            val sibling = Environment.create(runtime, "Keep distribution")
            registry.transaction {
                val saved = save(profile(), environment)
                save(profile(), sibling)
                deleteProfile(saved.id, false)
            }
            val root = registry.storage.root(environment.storageKey)
            val image = File(root, "rootfs/readonly/package").apply { parentFile!!.mkdirs(); writeText("installed") }
            File(root, "home/keep").apply { parentFile!!.mkdirs(); writeText("home") }
            File(root, "workspace/keep").apply { parentFile!!.mkdirs(); writeText("workspace") }
            val retained = listOf(File(registry.storage.root(sibling.storageKey), "rootfs/keep"), File(files, "workspace/keep"))
                .map { it.apply { parentFile!!.mkdirs(); writeText("retained") } }
            Files.createSymbolicLink(File(root, "rootfs/shared").toPath(), retained.last().parentFile.toPath())
            Files.setPosixFilePermissions(image.parentFile.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
            var verified = false
            registry.transaction { delete(environment.id) { current ->
                assertEquals(environment, current)
                assertTrue(image.exists())
                verified = true
            } }
            assertTrue(verified)
            assertEquals(listOf("workspace"), root.list()?.toList())
            assertEquals("workspace", File(root, "workspace/keep").readText())
            assertFalse(File(root, "home").exists())
            assertFalse(File(root, "rootfs").exists())
            retained.forEach { assertEquals("retained", it.readText()) }
            registry.transaction { assertEquals(listOf(sibling), all()) }
            registry.storage.transaction { assertTrue(isDeleted(environment.storageKey)) }
        }
    }

    @Test fun avfDeletionVerifiesVmAndPreservesIndependentHostFolderWhileRemovingImageAndIdentity() {
        val files = temporary.newFolder()
        val registry = EnvironmentRegistry(files)
        val environment = Environment.create(SessionRuntime.AVF, "Delete Debian")
        val sibling = Environment.create(SessionRuntime.AVF, "Keep Debian")
        registry.transaction {
            val saved = save(profile(), environment)
            save(profile(), sibling)
            deleteProfile(saved.id, false)
        }
        val imageRoot = registry.storage.root(environment.storageKey)
        val disk = File(imageRoot, "home.img").apply { parentFile!!.mkdirs(); writeText("guest data") }
        val shared = File(files, "shared-vms/${environment.storage.id}/keep").apply { parentFile!!.mkdirs(); writeText("host data") }
        val retained = File(registry.storage.root(sibling.storageKey), "home.img").apply { parentFile!!.mkdirs(); writeText("retained") }
        registry.transaction {
            assertTrue(runCatching { delete(environment.id) { error("VM unreachable") } }.isFailure)
            assertEquals(environment, requireEnvironment(environment.id))
        }
        assertEquals("guest data", disk.readText())
        assertTrue(shared.exists())
        registry.storage.transaction { assertEquals(0L, imageGeneration(environment.storageKey)); assertFalse(isDeleted(environment.storageKey)) }
        registry.transaction { delete(environment.id) { assertTrue(disk.exists()); assertTrue(shared.exists()) } }
        assertFalse(imageRoot.exists())
        assertEquals("host data", shared.readText())
        assertEquals("retained", retained.readText())
        registry.transaction { assertEquals(listOf(sibling), all()) }
        registry.storage.transaction {
            assertEquals(1L, imageGeneration(environment.storageKey))
            assertTrue(isDeleted(environment.storageKey))
            assertTrue(runCatching { validateImageGeneration(environment.storageKey, 0L) }.isFailure)
        }
    }

    @Test fun removingDistributionPreservesEnvironmentProfilesHomeAndOtherInstances() {
        val files = temporary.newFolder()
        val registry = EnvironmentRegistry(files)
        val environment = Environment.create(SessionRuntime.ROOTLESS, "Debian development")
        val sibling = Environment.create(SessionRuntime.ROOTLESS, "Other Debian")
        registry.transaction { save(profile(), environment); save(profile(id = "sibling"), sibling) }
        val root = registry.storage.root(environment.storageKey)
        fun file(root: File, path: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText(path) }
        val packageFile = file(root, "rootfs/var/lib/dpkg/status")
        val home = file(root, "home/keep")
        val workspace = file(root, "workspace/keep")
        val siblingFile = file(registry.storage.root(sibling.storageKey), "rootfs/keep")
        val outside = file(temporary.newFolder(), "keep")
        Files.createSymbolicLink(File(root, "rootfs/outside").toPath(), outside.parentFile.toPath())
        val before = registry.transaction { profiles() }
        val beforeBytes = registry.storage.measure(environment.storageKey)
        registry.transaction { removeSoftware(environment.id) }
        assertFalse(packageFile.exists())
        assertTrue(home.exists()); assertTrue(workspace.exists()); assertTrue(siblingFile.exists()); assertTrue(outside.exists())
        assertEquals(before, EnvironmentRegistry(files).transaction { profiles() })
        assertEquals(environment, registry.transaction { requireEnvironment(environment.id) })
        assertFalse(registry.storage.transaction { isDeleted(environment.storageKey) })
        assertTrue(registry.storage.measure(environment.storageKey) < beforeBytes)
        file(root, "rootfs/reinstalled")
        registry.transaction { removeSoftware(environment.id, removeHome = true) }
        assertFalse(home.exists()); assertTrue(workspace.exists()); assertTrue(siblingFile.exists())
    }

    @Test fun softwareRemovalRejectsActiveUnknownNativeAndUnsafeParents() {
        val files = temporary.newFolder()
        val registry = EnvironmentRegistry(files)
        val environment = Environment.create(SessionRuntime.ROOTLESS_ARCH, "Arch")
        val native = Environment.create(SessionRuntime.NATIVE, "Native")
        registry.transaction { save(profile(), environment); save(profile(id = "native"), native) }
        val root = registry.storage.root(environment.storageKey)
        val outside = temporary.newFolder()
        val sentinel = File(outside, "rootfs/keep").apply { parentFile!!.mkdirs(); writeText("keep") }
        root.parentFile.mkdirs()
        Files.createSymbolicLink(root.toPath(), outside.toPath())
        var verified = false
        registry.transaction {
            assertTrue(runCatching { removeSoftware(environment.id, activeEnvironmentIds = setOf(environment.id)) { verified = true } }.isFailure)
            assertTrue(runCatching { removeSoftware(environment.id, runtimeKnown = false) { verified = true } }.isFailure)
            assertTrue(runCatching { removeSoftware(native.id) { verified = true } }.isFailure)
            assertFalse(verified)
            assertTrue(runCatching { removeSoftware(environment.id) }.isFailure)
        }
        assertEquals("keep", sentinel.readText())
    }

    @Test fun avfRemovalRequiresSuccessfulVmVerificationAndKeepsIdentityAndSharedFiles() {
        val files = temporary.newFolder()
        val registry = EnvironmentRegistry(files)
        val environment = Environment.create(SessionRuntime.AVF, "Debian VM")
        registry.transaction { save(profile(), environment) }
        val disk = File(registry.storage.root(environment.storageKey), "home.img").apply { parentFile!!.mkdirs(); writeText("vm data") }
        val shared = File(files, "shared-vms/${environment.storage.id}/keep").apply { parentFile!!.mkdirs(); writeText("host data") }
        registry.transaction {
            assertTrue(runCatching { removeSoftware(environment.id) { error("VM unreachable") } }.isFailure)
            assertTrue(disk.exists())
        }
        assertEquals(0L, registry.storage.transaction { imageGeneration(environment.storageKey) })
        registry.transaction {
            removeSoftware(environment.id) { assertEquals(environment.runtimeMetadata.vmInstanceId, it.runtimeMetadata.vmInstanceId) }
            assertEquals(environment, requireEnvironment(environment.id))
            assertEquals(environment.id, profiles().single().environmentId)
        }
        assertFalse(disk.exists()); assertTrue(shared.exists())
        assertFalse(registry.storage.transaction { isDeleted(environment.storageKey) })
    }

    @Test fun avfRemovalInvalidatesStaleActivationAcrossRestartAndLegacyAdoption() {
        val files = temporary.newFolder()
        val oldKey = StorageRegistry.Key(SessionRuntime.AVF, "legacy")
        StorageRegistry(files).transaction { save(profile(runtime = SessionRuntime.AVF, storage = "legacy")) }
        val registry = EnvironmentRegistry(files)
        val sibling = Environment.create(SessionRuntime.AVF, "Other VM")
        val environment = registry.transaction {
            migrateLegacy(SessionRuntime.AVF)
            val adopted = requireEnvironment(requireNotNull(profiles().single().environmentId))
            save(profile(id = "sibling"), sibling)
            adopted
        }
        val disk = File(registry.storage.root(environment.storageKey), "home.img").apply { parentFile!!.mkdirs(); writeText("old VM") }
        val siblingDisk = File(registry.storage.root(sibling.storageKey), "home.img").apply { parentFile!!.mkdirs(); writeText("other VM") }
        registry.storage.transaction { validateImageGeneration(oldKey, 0); validateImageGeneration(environment.storageKey, 0) }
        registry.transaction { removeSoftware(environment.id) }
        assertFalse(disk.exists())
        StorageRegistry(files).transaction {
            assertEquals(1L, imageGeneration(environment.storageKey))
            assertEquals(1L, imageGeneration(oldKey))
            assertEquals(0L, imageGeneration(sibling.storageKey))
            assertTrue(runCatching { validateImageGeneration(oldKey, 0); disk.parentFile.mkdirs(); disk.writeText("stale worker") }.isFailure)
            assertTrue(runCatching { validateImageGeneration(environment.storageKey, 0) }.isFailure)
            assertFalse(disk.exists())
            validateImageGeneration(environment.storageKey, 1)
            disk.parentFile.mkdirs(); disk.writeText("approved reinstall")
        }
        assertEquals("approved reinstall", disk.readText())
        assertEquals("other VM", siblingDisk.readText())
        assertEquals(environment, EnvironmentRegistry(files).transaction { requireEnvironment(environment.id) })
    }

    @Test fun sharedProfilesMigrateToOneEnvironmentAndRestartIsIdempotent() {
        val files = temporary.newFolder()
        val first = profile()
        val second = first.copy(id = "second", shell = "/bin/zsh", workingDirectory = "/home/droid/server")
        val registry = EnvironmentRegistry(files) { listOf(first, second).associate { it.id to it.resolve().toJson().toString() } }
        val migrated = registry.transaction { profiles() }
        assertEquals(1, migrated.map { it.environmentId }.distinct().size)
        assertNotNull(migrated.first().environmentId)
        val manifest = File(files, "storage-registry.json").readText()
        val reopened = EnvironmentRegistry(files).transaction { profiles() }
        assertEquals(migrated, reopened)
        assertEquals(manifest, File(files, "storage-registry.json").readText())
        assertFalse(File(files, "profile-storage").exists())
        registry.transaction {
            val environment = requireEnvironment(requireNotNull(migrated.first().environmentId))
            assertEquals(EnvironmentRuntime.ROOTLESS, environment.runtime)
            assertEquals(EnvironmentDistribution.DEBIAN, environment.distribution)
            assertEquals("rootfs", environment.runtimeMetadata.rootfsLayout)
        }
    }

    @Test fun distributionIsPartOfIdentityEvenWhenLegacyStorageIdsMatch() {
        val files = temporary.newFolder()
        val debian = profile(runtime = SessionRuntime.ROOTLESS, storage = "legacy")
        val arch = profile(runtime = SessionRuntime.ROOTLESS_ARCH, storage = "legacy")
        val registry = EnvironmentRegistry(files) { listOf(debian, arch).associate { it.id to it.resolve().toJson().toString() } }
        registry.transaction {
            val profiles = profiles()
            assertNotEquals(profiles[0].environmentId, profiles[1].environmentId)
            assertEquals(setOf(EnvironmentDistribution.DEBIAN, EnvironmentDistribution.ARCH), all().map { it.distribution }.toSet())
            assertEquals(2, all().map { registry.storage.root(it.storageKey) }.distinct().size)
        }
    }

    @Test fun editingEnvironmentReferenceOnlyChangesFutureLaunchesAndRenameKeepsIdentity() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        val firstEnvironment = Environment.create(SessionRuntime.ROOTLESS, "Debian Development")
        val secondEnvironment = Environment.create(SessionRuntime.ROOTLESS_ARCH, "Arch Test")
        val first = registry.transaction { save(profile(), firstEnvironment) }
        val original = registry.transaction { resolve(first) }
        val edited = registry.transaction { save(first.copy(environmentId = null), secondEnvironment) }
        val future = registry.transaction { resolve(edited) }
        assertEquals(firstEnvironment.id, original.environmentId)
        assertEquals(firstEnvironment.storage.id, original.storageId)
        assertEquals(SessionRuntime.ROOTLESS, original.runtime)
        assertEquals(secondEnvironment.id, future.environmentId)
        assertEquals(SessionRuntime.ROOTLESS_ARCH, future.runtime)
        registry.transaction { rename(firstEnvironment.id, "Renamed Debian") }
        assertEquals(original, SessionLaunchSpec.fromJson(original.toJson().toString()))
        registry.transaction {
            assertEquals("Renamed Debian", requireEnvironment(firstEnvironment.id).name)
            assertEquals(firstEnvironment.id, original.environmentId)
            assertEquals(secondEnvironment.id, profiles().single().environmentId)
        }
    }

    @Test fun environmentIsSourceOfTruthForTransitionalProfileFields() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        val environment = Environment.create(SessionRuntime.ROOTLESS_UBUNTU, "Ubuntu")
        val saved = registry.transaction { save(profile(), environment) }
        registry.transaction {
            val edited = save(saved.copy(runtime = SessionRuntime.NATIVE, storageId = UUID.randomUUID().toString()))
            assertEquals(SessionRuntime.ROOTLESS_UBUNTU, edited.runtime)
            assertEquals(environment.storage.id, edited.storageId)
            assertEquals(environment.id, resolve(edited).executionEnvironment?.id)
            assertEquals(1, all().size)
        }
    }

    @Test fun freshAndSharedDuplicatesHaveExplicitPersistencePolicy() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        val saved = registry.transaction { save(profile(), Environment.create(SessionRuntime.ROOTLESS, "Debian")) }
        registry.transaction {
            val fresh = duplicate(saved)
            assertNull(fresh.environmentId)
            assertNotEquals(saved.storageId, fresh.storageId)
            val independent = save(fresh)
            assertNotEquals(saved.environmentId, independent.environmentId)
            val shared = save(duplicate(saved, shareEnvironment = true))
            assertEquals(saved.environmentId, shared.environmentId)
            assertEquals(2, all().size)
        }
    }

    @Test fun deletionBlocksReferencesSessionsUnknownStateAndStaleSaves() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        val environment = Environment.create(SessionRuntime.NATIVE, "Native")
        val saved = registry.transaction { save(profile(), environment) }
        registry.transaction {
            assertTrue(runCatching { requireDeletable(environment.id) }.isFailure)
            deleteProfile(saved.id, false)
            assertTrue(runCatching { requireDeletable(environment.id, setOf(environment.id)) }.isFailure)
            assertTrue(runCatching { requireDeletable(environment.id, runtimeKnown = false) }.isFailure)
            delete(environment.id)
            assertNull(find(environment.id))
            assertTrue(runCatching { save(saved) }.isFailure)
            assertTrue(runCatching { resolveLaunch(saved.resolve(environment)) }.isFailure)
        }
        registry.transaction { assertTrue(all().isEmpty()) }
    }

    @Test fun deletionRemovesOnlyConfirmedLinkedProfilesInTheSameCommit() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        val environment = Environment.create(SessionRuntime.NATIVE, "Native")
        val other = Environment.create(SessionRuntime.NATIVE, "Other")
        val first = registry.transaction { save(profile(runtime = SessionRuntime.NATIVE), environment) }
        val second = registry.transaction { save(duplicate(first, shareEnvironment = true)) }
        val elsewhere = registry.transaction { save(profile(runtime = SessionRuntime.NATIVE), other) }
        // A linked profile the user did not confirm (saved after the dialog opened) still blocks deletion.
        assertTrue(runCatching { registry.transaction { delete(environment.id, setOf(first.id)) } }.isFailure)
        // A failed deletion keeps the Environment and every profile.
        assertTrue(runCatching { registry.transaction { delete(environment.id, setOf(first.id, second.id)) { error("owner busy") } } }.isFailure)
        registry.transaction {
            assertNotNull(find(environment.id))
            assertEquals(setOf(first.id, second.id, elsewhere.id), profiles().map { it.id }.toSet())
        }
        // A confirmed profile that uses another Environment is kept.
        registry.transaction { delete(environment.id, setOf(first.id, second.id, elsewhere.id)) }
        EnvironmentRegistry(registry.storage).transaction {
            assertNull(find(environment.id))
            assertEquals(listOf(elsewhere.id), profiles().map { it.id })
        }
    }

    @Test fun deletingOneEnvironmentPreservesSiblingDataAndSymlinkTargets() {
        val files = temporary.newFolder()
        val registry = EnvironmentRegistry(files)
        val first = Environment.create(SessionRuntime.NATIVE, "First")
        val second = Environment.create(SessionRuntime.NATIVE, "Second")
        registry.transaction {
            val a = save(profile(), first)
            save(profile(), second)
            deleteProfile(a.id, false)
        }
        val root = registry.storage.root(first.storageKey).also { it.mkdirs() }
        val sibling = registry.storage.root(second.storageKey).also { it.mkdirs() }
        val data = File(sibling, "keep").apply { writeText("persistent") }
        Files.createSymbolicLink(File(root, "link").toPath(), sibling.toPath())
        registry.transaction { delete(first.id) }
        assertFalse(root.exists())
        assertEquals("persistent", data.readText())
        registry.transaction { assertEquals(listOf(second), all()) }
    }

    @Test fun orphanAndLegacyAdoptionOnlyAddMetadataAndPreserveAvfVmIdentity() {
        val files = temporary.newFolder()
        val runtimes = listOf(SessionRuntime.NATIVE, SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_ARCH, SessionRuntime.AVF)
        val markers = runtimes.associateWith { runtime ->
            File(SessionStorage.legacyRoot(files, runtime).also { it.mkdirs() }, "keep").apply { writeText(runtime.wireName) }
        }
        val inodes = markers.mapValues { Files.getAttribute(it.value.toPath(), "unix:ino") }
        val orphan = StorageRegistry.Key(SessionRuntime.ROOTLESS_UBUNTU, UUID.randomUUID().toString())
        val orphanData = File(SessionStorage.root(files, orphan.runtime, orphan.storageId).also { it.mkdirs() }, "orphan").apply { writeText("keep") }
        val registry = EnvironmentRegistry(files)
        val beforeIds = registry.transaction { all().associate { it.sessionRuntime to it.id } }
        registry.transaction {
            runtimes.forEach { runtime ->
                val key = migrateLegacy(runtime)
                val environment = forStorage(key)
                assertEquals(beforeIds[runtime], environment.id)
                assertEquals(SessionStorage.legacyRoot(files, runtime), registry.storage.root(environment.storageKey))
                assertFalse(File(files, "profile-storage/${runtime.wireName}/${key.storageId}").exists())
                if (runtime == SessionRuntime.AVF) assertEquals("default", environment.runtimeMetadata.vmInstanceId)
            }
        }
        assertEquals("keep", orphanData.readText())
        markers.forEach { (runtime, marker) ->
            assertEquals(runtime.wireName, marker.readText())
            assertEquals(inodes[runtime], Files.getAttribute(marker.toPath(), "unix:ino"))
        }
        assertEquals(beforeIds, EnvironmentRegistry(files).transaction { all().associate { it.sessionRuntime to it.id } })
    }

    @Test fun v1RestorationRetainsLaunchSettingsAndV2RetainsRuntimeMetadataAfterRestart() {
        val files = temporary.newFolder()
        val old = profile(runtime = SessionRuntime.AVF, storage = "legacy").copy(workingDirectory = "/home/user", startupCommand = "echo original")
        val registry = EnvironmentRegistry(files) { mapOf(old.id to old.resolve().toJson().toString()) }
        val restored = registry.transaction { resolveLaunch(SessionLaunchSpec.fromJson(old.resolve().toJson().toString())) }
        assertEquals("/home/user", restored.workingDirectory) // live snapshots bypass saved-profile home migration
        assertEquals("echo original", restored.startupCommand)
        assertEquals("default", restored.executionEnvironment?.runtimeMetadata?.vmInstanceId)
        registry.transaction { migrateLegacy(SessionRuntime.AVF) }
        val afterAdoption = EnvironmentRegistry(files).transaction { resolveLaunch(restored) }
        assertEquals(restored.environmentId, afterAdoption.environmentId)
        assertEquals(restored.executionEnvironment?.runtimeMetadata, afterAdoption.executionEnvironment?.runtimeMetadata)
        assertEquals(afterAdoption, SessionLaunchSpec.fromJson(afterAdoption.toJson().toString()))
    }

    @Test fun concurrentRegistriesReserveNamesAndDoNotDuplicateSharedMigration() {
        val files = temporary.newFolder()
        val profile = profile()
        StorageRegistry(files).transaction { save(profile) }
        val results = java.util.concurrent.ConcurrentLinkedQueue<EnvironmentId>()
        val threads = List(6) { Thread {
            EnvironmentRegistry(files).transaction { results.add(requireNotNull(profiles().single().environmentId)) }
        }.also(Thread::start) }
        threads.forEach(Thread::join)
        assertEquals(6, results.size)
        assertEquals(1, results.distinct().size)
        EnvironmentRegistry(files).transaction { assertEquals(1, all().size) }
    }

    @Test fun newAvfEnvironmentCannotReuseTheLegacyVmAndFailedSaveLeavesNoMetadata() {
        val registry = EnvironmentRegistry(temporary.newFolder())
        val avf = Environment.create(SessionRuntime.AVF, "AVF", vmInstanceId = "default")
        assertTrue(runCatching { registry.transaction { save(profile(), avf) } }.isFailure)
        registry.transaction { assertTrue(all().isEmpty()); assertTrue(profiles().isEmpty()) }
        val invalid = profile().copy(shell = "relative")
        assertTrue(runCatching { registry.transaction { save(invalid, Environment.create(SessionRuntime.ROOTLESS, "Invalid")) } }.isFailure)
        registry.transaction { assertTrue(all().isEmpty()); assertTrue(profiles().isEmpty()) }
    }

    @Test fun aMaximumSizeLegacyProfileCanMigrateAndAdoptWithoutLosingVariables() {
        val files = temporary.newFolder()
        val base = profile(runtime = SessionRuntime.ROOTLESS, storage = "legacy").copy(environment = mapOf("DATA" to ""))
        val remaining = SessionLaunchSpec.LEGACY_MAX_BYTES - base.resolve().toJson().toString().toByteArray().size
        val old = base.copy(environment = mapOf("DATA" to "x".repeat(remaining)))
        assertEquals(SessionLaunchSpec.LEGACY_MAX_BYTES, old.resolve().toJson().toString().toByteArray().size)
        val registry = EnvironmentRegistry(files) { mapOf(old.id to old.resolve().toJson().toString()) }
        registry.transaction {
            migrateLegacy(SessionRuntime.ROOTLESS)
            val restored = resolve(profiles().single())
            assertEquals(old.environment, restored.environment)
            assertEquals(restored, SessionLaunchSpec.fromJson(restored.toJson().toString()))
            assertTrue(restored.toJson().toString().toByteArray().size <= SessionLaunchSpec.ENVIRONMENT_MAX_BYTES)
        }
    }

    @Test fun largeTombstoneHistoryMigratesOnlyLiveStorage() {
        val files = temporary.newFolder()
        val deleted = List(300) { StorageRegistry.Key(SessionRuntime.entries[it % SessionRuntime.entries.size], UUID.randomUUID().toString()) }
        val live = List(90) { StorageRegistry.Key(SessionRuntime.entries[it % SessionRuntime.entries.size], UUID.randomUUID().toString()) }
        StorageRegistry(files).transaction {
            state.put("deleted", org.json.JSONArray(deleted.map { it.json() }))
            state.put("storages", org.json.JSONArray((live + deleted).map { it.json() }))
            persist()
        }
        val migrated = EnvironmentRegistry(files).transaction { all().associateBy { it.storageKey } }
        assertEquals(live.toSet(), migrated.keys)
        assertEquals(migrated, EnvironmentRegistry(files).transaction { all().associateBy { it.storageKey } })
    }

    @Test fun onlyDurableManifestChangesReportACommit() {
        var commits = 0
        val registry = EnvironmentRegistry(StorageRegistry(temporary.newFolder(), onCommit = { commits++ }))
        val saved = registry.transaction { save(profile()) }
        assertTrue(commits > 0)
        commits = 0
        // Reads, including the idempotent migration of every transaction, never report a change.
        repeat(3) { registry.transaction { all(); profiles() } }
        assertEquals(0, commits)
        val id = requireNotNull(saved.environmentId)
        registry.transaction { rename(id, "Renamed") }
        assertEquals(1, commits)
        runCatching { registry.transaction { rename(id, "Again"); error("late failure") } }
        assertEquals("A committed change is reported even when the transaction then fails", 2, commits)
    }
}
