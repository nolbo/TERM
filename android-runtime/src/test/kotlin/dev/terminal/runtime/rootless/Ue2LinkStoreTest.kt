package dev.terminal.runtime.rootless

import dev.terminal.runtime.R
import dev.terminal.runtime.runtimeText
import dev.terminal.runtime.runtimeUserMessage
import dev.terminal.runtime.rootless.RootlessStorageFormat.LaunchFormat
import dev.terminal.runtime.session.GraphicsMediaResolver
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Ue2LinkStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val ue2 = RootlessEngine.Ue2(File("/apk/lib/libue2.so"))
    private val proot = RootlessEngine.Proot(File("/proot"), File("/loader"))

    private fun linkStoreLayout(name: String = "store/debian", forced: Boolean = false) =
        RootlessDebianLayout(File(temporary.root, name)).apply {
            createHostDirectories()
            rootfs.mkdirs()
            RootlessStorageFormat.prepareUe2LinkStoreInstallation(rootfs.toPath())
            Ue2LinkStore.create(ue2LinkStore.toPath(), forced)
        }

    /** Writes what ue2's write_stub writes: an empty-looking file, size = object, mtime = slot, mode 01000. */
    private fun stub(path: Path, objectNumber: Long, slot: Long, mode: Int = Ue2LinkStore.STUB_MODE) {
        Files.createDirectories(path.parent)
        RandomAccessFile(path.toFile(), "rw").use { it.setLength(objectNumber) }
        Files.setLastModifiedTime(path, FileTime.from(slot, TimeUnit.SECONDS))
        Files.setAttribute(path, "unix:mode", mode)
    }

    private fun data(store: File, objectNumber: Long, content: String, executable: Boolean = false): File =
        File(store, "${java.lang.Long.toHexString(objectNumber)}/data").apply {
            parentFile.mkdirs()
            writeText(content)
            setExecutable(executable)
        }

    @Test fun markerRoundTripsAndOnlyUe2OpensIt() {
        val layout = linkStoreLayout()
        val root = layout.rootfs.toPath()
        assertEquals(LaunchFormat.UE2_LINK_STORE, RootlessStorageFormat.resolveForLaunch(root))
        assertTrue(RootlessStorageFormat.usesUe2LinkStore(root))
        assertFalse(RootlessStorageFormat.usesNativeLinks(root))
        assertFalse(RootlessStorageFormat.usesEmulatedLinks(root))
        assertEquals("ue2-link-store-1\n", File(layout.rootfs, ".terminal-storage-format").readText())
        // Published once; never rewritten.
        assertTrue(runCatching { RootlessStorageFormat.prepareUe2LinkStoreInstallation(root) }.isFailure)
        // PRoot never opens it.
        val refused = runCatching { buildRootlessLaunchSpec(layout, proot, "/bin/sh", "/root", emptyMap()) }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException && refused.runtimeUserMessage()?.messageRes == R.string.l10n_rt_ue2_link_store_proot_refused)
        // The native-links probe cannot be asked to produce it, and a restore can never pin it.
        assertTrue(runCatching { RootlessStorageFormat.prepareNewInstallation(temporary.newFolder("other").toPath(),
            LaunchFormat.UE2_LINK_STORE) }.exceptionOrNull() is IllegalArgumentException)
        val restored = temporary.newFolder("restored").toPath()
        Files.write(restored.resolve(".terminal-data-storage-format"), "ue2-link-store-1\n".toByteArray())
        assertTrue(runCatching { RootlessStorageFormat.restoredDataFormat(restored) }.isFailure)
        // A truncated or extended value fails closed like any unknown marker.
        for (value in listOf("ue2-link-store-1", "ue2-link-store-1\nx", "ue2-link-store-2\n")) {
            val other = temporary.newFolder().toPath()
            Files.write(other.resolve(".terminal-storage-format"), value.toByteArray())
            assertTrue(value, runCatching { RootlessStorageFormat.resolveForLaunch(other) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun ue2LaunchesNameTheStoreOnlyForLinkStoreEnvironments() {
        val layout = linkStoreLayout()
        val arguments = buildRootlessLaunchSpec(layout, ue2, "/bin/sh", "/root", emptyMap()).arguments.toList()
        val store = File(layout.root, "ue2-links").absolutePath
        assertEquals(listOf("--link-store", store, "--cwd"), arguments.subList(arguments.indexOf("--link-store"), arguments.indexOf("--cwd") + 1))
        assertFalse("--emulate-links" in arguments)
        assertTrue(arguments.indexOf("--link-store") < arguments.indexOf("--"))
        // Maintenance commands get the same store.
        assertTrue("--link-store" in buildRootlessLaunchSpec(layout, ue2, "/bin/sh", "/", emptyMap(), maintenance = true).arguments)

        val native = RootlessDebianLayout(File(temporary.root, "native/debian")).apply {
            createHostDirectories(); rootfs.mkdirs(); RootlessStorageFormat.prepareNewInstallation(rootfs.toPath())
        }
        val nativeArguments = buildRootlessLaunchSpec(native, ue2, "/bin/sh", "/root", emptyMap()).arguments.toList()
        assertFalse("--link-store" in nativeArguments)
        assertFalse("--emulate-links" in nativeArguments)

        // A link-store Environment whose store is gone is refused rather than launched without stubs.
        Ue2LinkStore.directory(layout.root).deleteRecursively()
        val missing = runCatching { buildRootlessLaunchSpec(layout, ue2, "/bin/sh", "/root", emptyMap()) }.exceptionOrNull()
        assertTrue(missing is IllegalArgumentException && missing.runtimeUserMessage()?.messageRes == R.string.l10n_rt_ue2_link_store_missing)
    }

    @Test fun forcedEmulationIsADebugOnlyPerEnvironmentSwitch() {
        val layout = linkStoreLayout(forced = true)
        val arguments = buildRootlessLaunchSpec(layout, ue2, "/bin/sh", "/root", emptyMap(), debugBuild = true).arguments.toList()
        assertEquals("--emulate-links", arguments[arguments.indexOf("--link-store") + 2])
        // A release build ignores the marker: the store is named, emulation is not forced.
        val release = buildRootlessLaunchSpec(layout, ue2, "/bin/sh", "/root", emptyMap(), debugBuild = false).arguments.toList()
        assertTrue("--link-store" in release)
        assertFalse("--emulate-links" in release)
        assertTrue(Ue2LinkStore.forcedEmulation(layout.ue2LinkStore, debugBuild = true))
        assertFalse(Ue2LinkStore.forcedEmulation(layout.ue2LinkStore, debugBuild = false))
        assertFalse(Ue2LinkStore.forcedEmulation(linkStoreLayout("plain/debian").ue2LinkStore, debugBuild = true))

        var read = 0
        val property = { name: String -> read++; assertEquals("debug.term.ue2.emulate_links", name); "1" }
        assertFalse(Ue2LinkStore.debugOverrideRequested(debugBuild = false, property = property))
        assertEquals(0, read) // Release builds never read the property.
        assertTrue(Ue2LinkStore.debugOverrideRequested(debugBuild = true, property = property))
        assertFalse(Ue2LinkStore.debugOverrideRequested(debugBuild = true) { "0" })
        assertFalse(Ue2LinkStore.debugOverrideRequested(debugBuild = true) { null })
        // Off-device the reflective read finds no Android property and reports nothing.
        assertFalse(Ue2LinkStore.debugOverrideRequested(debugBuild = true))
    }

    @Test fun formatSelectionPrefersNativeLinksAndFallsBackToTheStore() {
        var probes = 0
        val keeps = { probes++; true }
        val refuses = { probes++; false }
        assertEquals(LaunchFormat.NATIVE, Ue2LinkStore.selectFormat(null, false, keeps))
        assertEquals(LaunchFormat.UE2_LINK_STORE, Ue2LinkStore.selectFormat(null, false, refuses))
        probes = 0
        assertEquals(LaunchFormat.UE2_LINK_STORE, Ue2LinkStore.selectFormat(null, true, keeps))
        assertEquals(0, probes) // The debug override needs no probe.
        assertEquals(LaunchFormat.NATIVE, Ue2LinkStore.selectFormat(LaunchFormat.NATIVE, true, keeps))
        val nativePin = runCatching { Ue2LinkStore.selectFormat(LaunchFormat.NATIVE, false, refuses) }.exceptionOrNull()
        assertEquals(runtimeText(Ue2LinkStore.UE2_RESTORED_NATIVE_REFUSED), nativePin?.message)
        for (pin in listOf(LaunchFormat.EMULATED, LaunchFormat.LEGACY_EMULATED, LaunchFormat.UE2_LINK_STORE)) {
            val refused = runCatching { Ue2LinkStore.selectFormat(pin, false, keeps) }.exceptionOrNull()
            assertTrue(pin.name, refused is IllegalArgumentException && refused.message == runtimeText(Ue2LinkStore.UE2_RESTORED_FORMAT_UNSUPPORTED))
        }
    }

    @Test fun extractorHandsOrderedLinksToTheWriterBeforeDirectoryModesInsteadOfLinking() {
        val archive = fixture(
            directory(ROOT, 0b111_101_101),
            // Forward reference, and a link to a link that the writer must create first.
            hardLink("$ROOT/usr/bin/second", "$ROOT/usr/bin/first"),
            hardLink("$ROOT/usr/bin/first", "$ROOT/usr/bin/tool"),
            directory("$ROOT/usr", 0b111_101_101),
            directory("$ROOT/usr/bin", 0b101_101_101), // read-only once extraction finishes
            file("$ROOT/usr/bin/tool", "tool".encodeToByteArray(), 0b111_101_101),
            hardLink("$ROOT/usr/lib/a b\\c/-name", "$ROOT/usr/bin/tool"),
        )
        val destination = temporary.newFolder("rootfs").toPath()
        val calls = mutableListOf<List<RootlessHardLink>>()
        RootlessArchiveExtractor(ROOT, maxExtractedBytes = 1024).extract(archive, destination, { root, links ->
            assertEquals(destination, root)
            // Called once, with every parent present and still writable.
            links.forEach { assertTrue(Files.isWritable(it.link.parent)) }
            calls += links
        })
        assertEquals(1, calls.size)
        val bin = destination.resolve("usr/bin")
        assertEquals(listOf(
            RootlessHardLink(bin.resolve("first"), bin.resolve("tool")),
            RootlessHardLink(bin.resolve("second"), bin.resolve("first")),
            RootlessHardLink(destination.resolve("usr/lib/a b\\c/-name"), bin.resolve("tool")),
        ).sortedBy { it.link.toString() }, calls.single().sortedBy { it.link.toString() })
        val ordered = calls.single().map { it.link }
        assertTrue(ordered.indexOf(bin.resolve("first")) < ordered.indexOf(bin.resolve("second")))
        // Nothing was linked by the host, and directory modes were still restored afterwards.
        listOf("first", "second").forEach { assertFalse(Files.exists(bin.resolve(it), NOFOLLOW_LINKS)) }
        assertFalse(Files.isWritable(bin))
        bin.toFile().setWritable(true)

        // Without a writer the host links exactly as before.
        val linked = temporary.newFolder("linked").toPath()
        RootlessArchiveExtractor(ROOT, maxExtractedBytes = 1024).extract(archive, linked)
        assertTrue(Files.isSameFile(linked.resolve("usr/bin/tool"), linked.resolve("usr/bin/second")))
        linked.resolve("usr/bin").toFile().setWritable(true)

        // Validation is unchanged: a link to nothing still fails, and the writer is never called.
        val broken = fixture(directory(ROOT, 0b111_101_101), hardLink("$ROOT/x", "$ROOT/missing"))
        assertTrue(runCatching {
            RootlessArchiveExtractor(ROOT, maxExtractedBytes = 1024).extract(broken, temporary.newFolder("broken").toPath(),
                { _, _ -> fail("writer called") })
        }.isFailure)
    }

    @Test fun hardLinkListUsesGuestPathsAndRefusesNamesALineCannotCarry() {
        val root = temporary.newFolder("guest").toPath()
        val links = listOf(
            RootlessHardLink(root.resolve("usr/bin/-dash name"), root.resolve("usr/bin/tool")),
            RootlessHardLink(root.resolve("a\\b/ space /한글"), root.resolve("usr/bin/tool")),
        )
        assertEquals("/usr/bin/tool\n/usr/bin/-dash name\n/usr/bin/tool\n/a\\b/ space /한글\n", Ue2LinkStore.hardLinkList(root, links))
        assertEquals(R.string.l10n_rt_ue2_link_name_newline,
            runCatching { Ue2LinkStore.guestPath(root, root.resolve("bad\nname")) }.exceptionOrNull()?.runtimeUserMessage()?.messageRes)
        assertTrue(runCatching { Ue2LinkStore.guestPath(root, root.resolve("../escape")) }.isFailure)
        assertTrue(runCatching { Ue2LinkStore.guestPath(root, root) }.isFailure)
        assertTrue(runCatching { Ue2LinkStore.guestPath(root, temporary.root.toPath().resolve("elsewhere")) }.isFailure)

        assertEquals(listOf("/apk/lib/libue2.so", "--rootfs", "/data/env/.rootfs-install-1", "--link-store", "/data/env/ue2-links",
            "--kill-on-exit", "--cwd", "/", "--", "/bin/sh", "-c", Ue2LinkStore.HARD_LINK_SCRIPT, "terminal-hardlinks", "/.terminal-hardlinks"),
            Ue2LinkStore.hardLinkCommand(ue2, Path.of("/data/env/.rootfs-install-1"), Path.of("/data/env/ue2-links"), false))
        val forced = Ue2LinkStore.hardLinkCommand(ue2, Path.of("/data/env/r"), Path.of("/data/env/ue2-links"), true)
        assertEquals(forced.indexOf("--link-store") + 2, forced.indexOf("--emulate-links"))
        assertTrue(runCatching { Ue2LinkStore.hardLinkCommand(ue2, Path.of("/data/env/../r"), Path.of("/s"), false) }.isFailure)
    }

    @Test fun hardLinkScriptReadsNamesLiterally() {
        // The guest script, run by the host shell on host paths: names survive read -r unchanged.
        val root = temporary.newFolder("script").toPath()
        val tool = Files.write(root.resolve("tool"), "x".toByteArray())
        val names = listOf("-dash", " lead", "trail ", "back\\slash", "한글", "quote\"'")
        val list = Files.write(root.resolve("list"), names.joinToString("") { "$tool\n${root.resolve(it)}\n" }.toByteArray())
        val process = ProcessBuilder("/bin/sh", "-c", Ue2LinkStore.HARD_LINK_SCRIPT, "terminal-hardlinks", list.toString())
            .redirectErrorStream(true).start()
        assertEquals(process.inputStream.reader().readText(), 0, process.waitFor())
        names.forEach { assertTrue(it, Files.isSameFile(tool, root.resolve(it))) }
        // The first failure stops the loop with a nonzero status.
        Files.write(list, "$tool\n${root.resolve("-dash")}\n$tool\n${root.resolve("later")}\n".toByteArray())
        assertTrue(ProcessBuilder("/bin/sh", "-c", Ue2LinkStore.HARD_LINK_SCRIPT, "x", list.toString()).start().waitFor() != 0)
        assertFalse(Files.exists(root.resolve("later")))
    }

    @Test fun applyRunsOneEngineCommandAndRemovesItsList() {
        val rootfs = temporary.newFolder("staging").toPath()
        val store = temporary.newFolder("ue2-links").toPath()
        val tool = Files.write(Files.createDirectories(rootfs.resolve("usr/bin")).resolve("tool"), "x".toByteArray())
        val links = listOf(RootlessHardLink(rootfs.resolve("usr/bin/copy"), tool))
        val record = temporary.root.toPath().resolve("record")
        // A stand-in engine: records its arguments and list, then acts as the guest would.
        val engine = RootlessEngine.Ue2(temporary.newFile("fake-ue2").apply {
            writeText("""#!/bin/sh
                |printf '%s\n' "${'$'}@" > '$record.args'
                |root=${'$'}2
                |cp "${'$'}root/.terminal-hardlinks" '$record.list'
                |while IFS= read -r t && IFS= read -r l; do ln -- "${'$'}root${'$'}t" "${'$'}root${'$'}l" || exit 1; done < "${'$'}root/.terminal-hardlinks"
                |""".trimMargin())
            setExecutable(true)
        })
        Ue2LinkStore.applyHardLinks(engine, rootfs, store, links, forceEmulation = false)
        // The script has no newline, so each argument is one recorded line.
        assertEquals(Ue2LinkStore.hardLinkCommand(engine, rootfs, store, false).drop(1), Files.readAllLines(Path.of("$record.args")))
        assertEquals("/usr/bin/tool\n/usr/bin/copy\n", Files.readString(Path.of("$record.list")))
        assertTrue(Files.isSameFile(tool, rootfs.resolve("usr/bin/copy")))
        assertFalse(Files.exists(rootfs.resolve(".terminal-hardlinks")))

        // A failed command fails the installation with its output; the list is still removed.
        val failing = RootlessEngine.Ue2(temporary.newFile("failing-ue2").apply {
            writeText("#!/bin/sh\necho 'ln: refused'\nexit 3\n"); setExecutable(true)
        })
        val failure = runCatching {
            Ue2LinkStore.applyHardLinks(failing, rootfs, store, listOf(RootlessHardLink(rootfs.resolve("usr/bin/other"), tool)), false)
        }.exceptionOrNull()
        assertEquals(runtimeText(R.string.l10n_rt_ue2_link_failed, 1, 3, "ln: refused"), failure?.message)
        assertFalse(Files.exists(rootfs.resolve(".terminal-hardlinks")))

        // An engine that exits 0 without creating the name is caught too.
        val silent = RootlessEngine.Ue2(temporary.newFile("silent-ue2").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) })
        assertTrue(runCatching {
            Ue2LinkStore.applyHardLinks(silent, rootfs, store, listOf(RootlessHardLink(rootfs.resolve("usr/bin/other"), tool)), false)
        }.isFailure)
        // Nothing to link runs nothing.
        Ue2LinkStore.applyHardLinks(failing, rootfs, store, emptyList(), false)
    }

    @Test fun stubsAreRecognisedByModeAndResolvedReadOnlyToTheirData() {
        val layout = linkStoreLayout()
        val store = layout.ue2LinkStore
        val stubPath = layout.rootfs.toPath().resolve("usr/bin/sh-stub")
        stub(stubPath, 0x2a, 3)
        val data = data(store, 0x2a, "#!/bin/true\n", executable = true)
        assertEquals(Ue2LinkStore.Stub(0x2a, 3), Ue2LinkStore.stubOf(stubPath))
        assertEquals(data.toPath(), Ue2LinkStore.dataPath(store.toPath(), Ue2LinkStore.Stub(0x2a, 3)))
        assertEquals(data, Ue2LinkStore.hostFile(store, stubPath.toFile()))
        assertEquals(stubPath.toFile(), Ue2LinkStore.hostFile(null, stubPath.toFile()))
        // Not stubs: an ownership-recorded file (01600), an empty 01000 file, a 01000 directory, a missing path.
        val recorded = layout.rootfs.toPath().resolve("recorded").also { stub(it, 5, 1, mode = 896) }
        val empty = layout.rootfs.toPath().resolve("empty").also { stub(it, 0, 1) }
        val directory = Files.createDirectories(layout.rootfs.toPath().resolve("sticky")).also { Files.setAttribute(it, "unix:mode", 512) }
        listOf(recorded, empty, directory, layout.rootfs.toPath().resolve("missing")).forEach { assertNull(it.toString(), Ue2LinkStore.stubOf(it)) }
        // A symbolic link to a stub is a stub only when followed.
        val link = Files.createSymbolicLink(layout.rootfs.toPath().resolve("link"), stubPath)
        assertNull(Ue2LinkStore.stubOf(link))
        assertEquals(Ue2LinkStore.Stub(0x2a, 3), Ue2LinkStore.stubOf(link, followLinks = true))
        // Nothing was modified.
        assertEquals(512, (Files.getAttribute(stubPath, "unix:mode") as Int) and 4095)
        assertEquals(0x2aL, Files.size(stubPath))
        Files.setAttribute(directory, "unix:mode", 448)
    }

    @Test fun hostReadersOfALinkStoreRootfsSeeTheDataNotTheStub() {
        val layout = linkStoreLayout()
        val store = layout.ue2LinkStore
        val rootfs = layout.rootfs.toPath()
        Files.createDirectories(rootfs.resolve("usr/bin"))
        Files.createSymbolicLink(rootfs.resolve("bin"), Path.of("usr/bin"))
        stub(rootfs.resolve("usr/bin/sh"), 0x10, 0)
        stub(rootfs.resolve("usr/bin/apt-get"), 0x11, 1)
        data(store, 0x10, "shell", executable = true)
        data(store, 0x11, "apt", executable = true)
        stub(rootfs.resolve("etc/default/locale"), 0x12, 0)
        data(store, 0x12, "LANG=ko_KR.UTF-8\n")
        assertTrue(layout.validateInstalledRootfs().isSuccess)
        assertEquals("LANG=ko_KR.UTF-8\n", readRootlessFile(layout.rootfs, "etc/default/locale"))
        assertEquals("ko_KR.UTF-8", rootlessLocaleEnvironment(layout)["LANG"])
        assertEquals(File(store, "12/data"), resolveRootlessFile(layout.rootfs, "/etc/default/locale"))

        // The same files in a rootfs without the marker are not reinterpreted.
        Files.delete(rootfs.resolve(".terminal-storage-format"))
        assertTrue(layout.validateInstalledRootfs().isFailure)
        assertEquals(null, readRootlessFile(layout.rootfs, "etc/default/locale"))
    }

    @Test fun graphicsReadsAStubFromTheStoreAndNeverRemovesIt() {
        val layout = linkStoreLayout()
        val store = layout.ue2LinkStore
        stub(layout.rootfs.toPath().resolve("tmp/image.png"), 0x99, 2)
        data(store, 0x99, "png")
        val calls = mutableListOf<List<Any>>()
        val resolver = GraphicsMediaResolver(listOf(GraphicsMediaResolver.Mapping("/", layout.rootfs)), setOf("/tmp"), null,
            reader = { root, relative, offset, size, remove -> calls += listOf(root, relative, offset, size, remove); byteArrayOf(1) },
            linkStore = store)
        resolver.read('f', "/tmp/image.png", 0, 3)
        assertEquals(listOf<Any>(store.canonicalPath, "99/data", 0L, 3L, false), calls.single())
        assertTrue(runCatching { resolver.read('t', "/tmp/tty-graphics-protocol-image.png".also {
            stub(layout.rootfs.toPath().resolve(it.removePrefix("/")), 0x99, 4)
        }, 0, 3) }.exceptionOrNull() is java.io.IOException)
        // Ordinary files still go through the mapping.
        Files.write(layout.rootfs.toPath().resolve("tmp/plain.png"), byteArrayOf(1))
        resolver.read('f', "/tmp/plain.png", 0, 1)
        assertEquals(listOf<Any>(layout.rootfs.canonicalPath, "tmp/plain.png", 0L, 1L, false), calls.last())
    }

    @Test fun removalTakesTheStoreAlongAndNeverStrandsHomeStubs() {
        // Home with a stub whose data is missing: keeping home is refused before anything is deleted.
        val stranded = linkStoreLayout("stranded/debian")
        stub(stranded.home.toPath().resolve("notes"), 1, 0)
        val refused = runCatching {
            removeRootlessImage(stranded.rootfs.toPath(), home = stranded.home.toPath(), removeHome = false)
        }.exceptionOrNull()
        assertEquals(runtimeText(Ue2LinkStore.HOME_STUBS_REFUSED), refused?.message)
        assertTrue(stranded.rootfs.isDirectory && stranded.ue2LinkStore.isDirectory)
        // Without a home argument the Environment's own home is checked.
        assertTrue(runCatching { removeRootlessImage(stranded.rootfs.toPath()) }.isFailure)
        removeRootlessImage(stranded.rootfs.toPath(), home = stranded.home.toPath(), removeHome = true)
        listOf(stranded.rootfs, stranded.home, stranded.ue2LinkStore).forEach { assertFalse(it.path, it.exists()) }

        // Home stubs with their data (git writes objects this way): kept home gets ordinary files.
        val linked = linkStoreLayout("linked/debian")
        stub(linked.home.toPath().resolve("repo/.git/objects/ab/cd"), 5, 0)
        stub(linked.home.toPath().resolve("copy"), 5, 1)
        data(linked.ue2LinkStore, 5, "object")
        removeRootlessImage(linked.rootfs.toPath(), home = linked.home.toPath(), removeHome = false)
        assertFalse(linked.rootfs.exists())
        assertFalse(linked.ue2LinkStore.exists())
        for (name in listOf("repo/.git/objects/ab/cd", "copy")) {
            val file = linked.home.toPath().resolve(name)
            assertEquals("object", Files.readString(file))
            assertEquals(null, Ue2LinkStore.stubOf(file))
            assertEquals(0, (Files.getAttribute(file, "unix:mode") as Int) and Ue2LinkStore.STUB_MODE)
        }
        assertFalse(Ue2LinkStore.containsStubs(linked.home.toPath()))

        // Home without stubs is kept; the rootfs and its store go.
        val kept = linkStoreLayout("kept/debian")
        File(kept.home, ".bashrc").writeText("kept")
        stub(kept.rootfs.toPath().resolve("usr/bin/x"), 3, 0)
        data(kept.ue2LinkStore, 3, "data")
        removeRootlessImage(kept.rootfs.toPath(), home = kept.home.toPath(), removeHome = false)
        assertFalse(kept.rootfs.exists())
        assertFalse(kept.ue2LinkStore.exists())
        assertEquals("kept", File(kept.home, ".bashrc").readText())
    }

    @Test fun retryCleanupRemovesAStaleStoreUnlessHomeNeedsIt() {
        val layout = linkStoreLayout("retry/debian")
        val downloads = temporary.newFolder("downloads").toPath()
        Files.write(downloads.resolve("partial.tar.xz"), byteArrayOf(1))
        cleanupIncompleteRootlessInstall(layout.rootfs.toPath(), downloads)
        assertFalse(layout.rootfs.exists())
        assertFalse(layout.ue2LinkStore.exists())
        assertTrue(layout.home.isDirectory)

        val needed = linkStoreLayout("needed/debian")
        stub(needed.home.toPath().resolve("linked"), 7, 0)
        val refused = runCatching { cleanupIncompleteRootlessInstall(needed.rootfs.toPath(), downloads) }.exceptionOrNull()
        assertEquals(runtimeText(Ue2LinkStore.HOME_STUBS_REFUSED), refused?.message)

        // With the data in the store, home keeps it as an ordinary file and the retry proceeds.
        val kept = linkStoreLayout("kept-retry/debian")
        stub(kept.home.toPath().resolve("linked"), 8, 0)
        data(kept.ue2LinkStore, 8, "kept")
        cleanupIncompleteRootlessInstall(kept.rootfs.toPath(), downloads)
        assertFalse(kept.ue2LinkStore.exists())
        assertEquals("kept", Files.readString(kept.home.toPath().resolve("linked")))
        assertTrue(needed.rootfs.isDirectory && needed.ue2LinkStore.isDirectory)
    }

    @Test fun sharedMemoryStubsGoWithTheStore() {
        // /dev/shm is a private bind (no --share), so ue2 may leave stubs there too.
        val removed = linkStoreLayout("shm-remove/debian")
        val shm = Ue2LinkStore.sharedMemory(removed.root.toPath())
        assertEquals(File(removed.tmp, "graphics-shm").toPath(), shm)
        stub(shm.resolve("segment"), 5, 1)
        File(removed.home, ".profile").writeText("kept")
        removeRootlessImage(removed.rootfs.toPath(), home = removed.home.toPath(), removeHome = false)
        assertFalse(Files.exists(shm))
        assertFalse(removed.ue2LinkStore.exists())
        assertEquals("kept", File(removed.home, ".profile").readText())

        val retried = linkStoreLayout("shm-retry/debian")
        val retriedShm = Ue2LinkStore.sharedMemory(retried.root.toPath())
        stub(retriedShm.resolve("segment"), 5, 1)
        cleanupIncompleteRootlessInstall(retried.rootfs.toPath(), temporary.newFolder("shm-downloads").toPath())
        assertFalse(Files.exists(retriedShm))
        assertFalse(retried.ue2LinkStore.exists())

        // Environments without a store keep their scratch space untouched.
        val plain = RootlessDebianLayout(File(temporary.root, "shm-plain/debian")).apply {
            createHostDirectories(); rootfs.mkdirs(); RootlessStorageFormat.prepareNewInstallation(rootfs.toPath())
        }
        val plainShm = Ue2LinkStore.sharedMemory(plain.root.toPath())
        Files.createDirectories(plainShm)
        Files.write(plainShm.resolve("segment"), byteArrayOf(1))
        removeRootlessImage(plain.rootfs.toPath(), home = plain.home.toPath(), removeHome = false)
        assertTrue(Files.exists(plainShm.resolve("segment")))
    }

    @Test fun stubsThatOutlivedTheirStoreNeverMeetANewOne() {
        // As after a removal interrupted while deleting home: the store is gone, home stubs remain.
        // ue2 numbers objects by host inode, which the file system reuses, so a new store is refused.
        val stale = RootlessDebianLayout(File(temporary.root, "stale/debian")).apply { createHostDirectories() }
        stub(stale.home.toPath().resolve("old-link"), 0x1234, 0)
        val refused = runCatching { prepareUe2LinkStoreLocation(stale.root.toPath()) }.exceptionOrNull()
        assertEquals(runtimeText(UE2_STALE_HOME_STUBS), refused?.message)

        // Stubs only in /dev/shm scratch space are cleared instead.
        val scratch = RootlessDebianLayout(File(temporary.root, "scratch/debian")).apply { createHostDirectories() }
        val shm = Ue2LinkStore.sharedMemory(scratch.root.toPath())
        stub(shm.resolve("segment"), 0x1234, 0)
        File(scratch.home, ".bashrc").writeText("ordinary")
        prepareUe2LinkStoreLocation(scratch.root.toPath())
        assertFalse(Files.exists(shm))
        assertEquals("ordinary", File(scratch.home, ".bashrc").readText())

        // A store that already exists is never reused for a new installation.
        val existing = linkStoreLayout("existing/debian")
        assertTrue(runCatching { prepareUe2LinkStoreLocation(existing.root.toPath()) }.isFailure)
        assertTrue(existing.ue2LinkStore.isDirectory)
    }

    @Test fun nativeMigrationRefusesALinkStoreRootfs() {
        val layout = linkStoreLayout("migrate/rootless/debian")
        layout.workspace.mkdirs()
        val refused = runCatching { RootlessNativeMigration(layout).migrate() }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException && refused.runtimeUserMessage()?.messageRes == R.string.l10n_rt_migration_ue2_refused)
        assertTrue(RootlessStorageFormat.usesUe2LinkStore(layout.rootfs.toPath()))
        assertFalse(RootlessNativeMigration.pending(layout.root.parentFile.toPath()))
    }

    @Test fun storageUsageCountsStoreDataOnceAndNotStubSizes() {
        val registry = dev.terminal.runtime.session.StorageRegistry(temporary.newFolder("files"))
        val key = dev.terminal.runtime.session.StorageRegistry.Key(dev.terminal.runtime.session.SessionRuntime.ROOTLESS,
            java.util.UUID.randomUUID().toString())
        val root = registry.root(key).apply { mkdirs() }
        val store = Ue2LinkStore.directory(root).apply { mkdirs() }
        data(store, 1_000_000, "12345")
        stub(root.toPath().resolve("rootfs/usr/bin/a"), 1_000_000, 0)
        stub(root.toPath().resolve("home/b"), 1_000_000, 1)
        assertEquals(5L, registry.measure(key))
    }

    @Test fun storeIsPrivateAndCreatedOnce() {
        val store = temporary.root.toPath().resolve("env/ue2-links")
        Files.createDirectories(store.parent)
        Ue2LinkStore.create(store, forceEmulation = false)
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(store)))
        assertFalse(Files.exists(store.resolve(Ue2LinkStore.FORCE_MARKER)))
        assertTrue(runCatching { Ue2LinkStore.create(store, forceEmulation = false) }.isFailure)
        assertFalse(Ue2LinkStore.containsStubs(store))
    }

    private fun fixture(vararg entries: Entry): Path {
        val archive = temporary.newFile("fixture-${System.nanoTime()}.tar.xz").toPath()
        BufferedOutputStream(Files.newOutputStream(archive)).use { file ->
            XZCompressorOutputStream(file).use { xz ->
                TarArchiveOutputStream(xz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    entries.forEach { item ->
                        tar.putArchiveEntry(item.entry)
                        item.bytes?.let(tar::write)
                        tar.closeArchiveEntry()
                    }
                    tar.finish()
                }
            }
        }
        return archive
    }

    private fun directory(name: String, mode: Int) = Entry(TarArchiveEntry("${name.removeSuffix("/")}/").apply { this.mode = mode; size = 0 })
    private fun file(name: String, bytes: ByteArray, mode: Int) = Entry(TarArchiveEntry(name).apply { this.mode = mode; size = bytes.size.toLong() }, bytes)
    private fun hardLink(name: String, target: String) = Entry(TarArchiveEntry(name, TarConstants.LF_LINK).apply { linkName = target; mode = 0b111_101_101 })
    private data class Entry(val entry: TarArchiveEntry, val bytes: ByteArray? = null)

    private companion object {
        const val ROOT = "debian-test-aarch64"
    }
}
