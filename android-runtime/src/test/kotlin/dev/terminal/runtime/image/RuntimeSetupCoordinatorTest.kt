package dev.terminal.runtime.image

import android.content.ContextWrapper
import dev.terminal.image.AvfImageInstaller
import dev.terminal.image.AvfImageVerifier
import dev.terminal.image.ImageVerification
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimeSetupCoordinatorTest {
    private val setup = RuntimeSetupCoordinator(ContextWrapper(null))

    @Test fun oneInstallationQueryMapsUnfinishedWorkBackToEveryEnvironment() {
        val tag = AvfImageInstallMonitor.STORAGE_TAG
        val sources = mapOf("a" to listOf("a"), "b" to listOf("b"), "adopted" to listOf("adopted", "legacy"))
        assertEquals(emptySet<String>(), activeInstallationStorages(sources, emptyList()))
        assertEquals(setOf("b"), activeInstallationStorages(sources, listOf(setOf("${tag}b", "other"))))
        // Legacy work still counts for the adopted storage that owns it.
        assertEquals(setOf("a", "adopted"), activeInstallationStorages(sources, listOf(setOf("${tag}a"), setOf("${tag}legacy"))))
        // Untagged work cannot be attributed, so the caller queries each storage instead.
        assertNull(activeInstallationStorages(sources, listOf(setOf("${tag}a"), setOf("untagged"))))
    }

    @Test fun adoptedLegacyVmKeepsItsPendingInstallWorkWhileFreshVmsRemainIndependent() = runBlocking {
        withImageDirectory { files ->
            val context = object : ContextWrapper(null) { override fun getFilesDir() = files.toFile() }
            val coordinator = RuntimeSetupCoordinator(context)
            val runtime = dev.terminal.runtime.session.SessionRuntime.AVF
            dev.terminal.runtime.session.StorageRegistry(files.toFile()).transaction {
                save(dev.terminal.runtime.session.SessionProfile("legacy", "Debian", runtime, "/bin/bash", storageId = "legacy"))
            }
            assertEquals(listOf("debian-image-download"), coordinator.installationWorkNames("legacy"))
            val registry = dev.terminal.runtime.session.EnvironmentRegistry(files.toFile())
            val adopted = registry.transaction { migrateLegacy(runtime) }
            assertEquals(listOf("debian-image-download-${adopted.storageId}", "debian-image-download"),
                coordinator.installationWorkNames(adopted.storageId))
            val fresh = dev.terminal.runtime.session.Environment.create(runtime, "Other Debian")
            assertEquals(listOf("debian-image-download-${fresh.storage.id}"), coordinator.installationWorkNames(fresh.storage.id))
            assertEquals("default", dev.terminal.runtime.session.SessionStorage.avfInstanceId(files.toFile(), adopted.storageId))
        }
    }

    @Test fun existingOfflineImageIsVerifiedOnlyAtPreparationAndRetainsGuestWrites() = runBlocking {
        withImageDirectory { root ->
            writeImage(root)
            setup.awaitInstalledImage(root)
            val receipt = root.resolve(".installed-manifest-sha256")
            assertFalse("Provisioning must not verify/adopt the image", Files.exists(receipt))

            assertTrue(AvfImageInstaller.verifyForStartup(root) is ImageVerification.Ready)
            assertTrue(Files.exists(receipt))
            Files.writeString(root.resolve("home.img"), "persistent guest writes")
            assertTrue(AvfImageInstaller.verifyForStartup(root) is ImageVerification.Ready)
            assertEquals("persistent guest writes", Files.readString(root.resolve("home.img")))
        }
    }

    @Test fun installReceiptNeverReplacesImmutableChecksumVerification() = runBlocking {
        for (name in listOf("vmlinuz", "initrd.img", "system.img", "config.img")) {
            withImageDirectory { root ->
                writeImage(root)
                assertTrue(AvfImageInstaller.verifyForStartup(root) is ImageVerification.Ready)
                Files.writeString(root.resolve(name), "tampered")

                setup.awaitInstalledImage(root)
                val verification = AvfImageInstaller.verifyForStartup(root)
                assertTrue(verification is ImageVerification.Invalid)
                assertEquals("Checksum verification failed for $name", (verification as ImageVerification.Invalid).reason)
                assertEquals("tampered", Files.readString(root.resolve(name)))
            }
        }
    }

    @Test fun invalidExistingEntriesArePreservedForPreparationToReject() = runBlocking {
        withImageDirectory { parent ->
            val regularFile = Files.writeString(parent.resolve("file"), "user data")
            val brokenLink = Files.createSymbolicLink(parent.resolve("link"), parent.resolve("missing"))
            for (root in listOf(regularFile, brokenLink)) {
                setup.awaitInstalledImage(root)
                assertTrue(AvfImageInstaller.verifyForStartup(root) is ImageVerification.Invalid)
            }
            assertEquals("user data", Files.readString(regularFile))
            assertTrue(Files.isSymbolicLink(brokenLink))
        }
    }

    @Test fun explicitInstallationRejectsAnUnapprovedCatalogBeforeEnqueueing() = runBlocking {
        withImageDirectory { parent ->
            val root = parent.resolve("missing")
            val failure = runCatching { setup.requestImageInstallation("legacy", "not-in-catalog") }.exceptionOrNull()
            assertTrue(failure is dev.terminal.runtime.RuntimeUserStateException)
            assertEquals(dev.terminal.runtime.R.string.l10n_rt_image_not_bundled,
                (failure as dev.terminal.runtime.RuntimeUserStateException).messageRes)
            assertFalse(Files.exists(root))
        }
    }

    private suspend fun withImageDirectory(block: suspend (Path) -> Unit) {
        val root = Files.createTempDirectory("avf-startup-test")
        try { block(root) } finally { root.toFile().deleteRecursively() }
    }

    private fun writeImage(root: Path) {
        val artifacts = listOf("kernel" to "vmlinuz", "initrd" to "initrd.img", "system" to "system.img",
            "home" to "home.img", "config" to "config.img")
        for ((_, name) in artifacts) Files.writeString(root.resolve(name), name)
        Files.writeString(root.resolve("manifest.properties"),
            "formatVersion=1\ndistribution=debian\narchitecture=arm64\n" +
                artifacts.joinToString("\n") { (key, name) -> "$key.sha256=${AvfImageVerifier.sha256(root.resolve(name))}" } + "\n")
    }
}
