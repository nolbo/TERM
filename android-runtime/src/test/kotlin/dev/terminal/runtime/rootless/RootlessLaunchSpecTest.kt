package dev.terminal.runtime.rootless

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootlessLaunchSpecTest {
    @Test fun onlyExplicitSharesAreBoundAndUserWorkspaceRemainsAnOrdinaryGuestPath() {
        val layout = RootlessDebianLayout(File(temporary.root, "shares/debian"))
        val directory = temporary.newFolder("shared")
        val folder = dev.terminal.runtime.storage.SharedFolder(java.util.UUID.randomUUID().toString(), "Code", emptySet())
        val binding = dev.terminal.runtime.storage.SharedFolderBinding(folder, directory)
        val initial = buildRootlessLaunchSpec(layout, RootlessEngine.Proot(File("/proot"), File("/loader")), "/bin/sh", "/workspace", emptyMap())
        assertFalse(initial.arguments.any { it.endsWith(":/workspace") || it.contains("term-shares") })
        assertEquals("/workspace", initial.guestCwd) // Users can create and use their own ordinary directory.
        RootlessDistribution.entries.forEach { distribution ->
            val shared = buildRootlessLaunchSpec(
                RootlessDebianLayout(File(temporary.root, "shares/${distribution.directory}"), distribution),
                RootlessEngine.Proot(File("/proot"), File("/loader")), "/bin/sh", "/root", emptyMap(), shares = listOf(binding),
            )
            assertTrue(shared.arguments.toList().windowed(2).contains(listOf("-b", "${directory.path}:/mnt/term-shares/Code")))
            assertFalse(shared.arguments.contains(directory.parentFile.absolutePath))
        }
    }

    @Test fun symbolicLinkSharedDirectoryIsRejectedInsteadOfBindingItsTarget() {
        val directory = temporary.newFolder("shared-target")
        val link = java.nio.file.Files.createSymbolicLink(File(temporary.root, "shared-link").toPath(), directory.toPath()).toFile()
        val folder = dev.terminal.runtime.storage.SharedFolder(java.util.UUID.randomUUID().toString(), "Code", emptySet())
        val result = runCatching {
            buildRootlessLaunchSpec(
                RootlessDebianLayout(File(temporary.root, "shares/debian")), RootlessEngine.Proot(File("/proot"), File("/loader")),
                "/bin/sh", "/root", emptyMap(), shares = listOf(dev.terminal.runtime.storage.SharedFolderBinding(folder, link)),
            )
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("Unsafe Shared Directory binding", result.exceptionOrNull()?.message)
    }
    @Test fun globalDnsBindAppliesToEveryDistributionWithoutChangingItsRootfs() {
        val resolver = temporary.newFile("resolver").apply { writeText("nameserver 192.0.2.53\n") }
        RootlessDistribution.entries.forEach { distribution ->
            val layout = RootlessDebianLayout(File(temporary.root, distribution.directory), distribution)
            val spec = buildRootlessLaunchSpec(layout, RootlessEngine.Proot(File("/proot"), File("/loader")), "/bin/sh", "/root",
                emptyMap(), resolverFile = resolver)
            assertTrue(spec.arguments.toList().windowed(2).contains(listOf("-b", "${resolver.path}:/etc/resolv.conf")))
            assertFalse(File(layout.rootfs, "etc/resolv.conf").exists())
        }
    }

    @Test fun stdioBufferingIsExplicitAndGuestOnly() {
        val library = temporary.newFile("stdio-profile.so")
        val ordinary = RootlessAccelerationProfile(library, stdioBuffering = false, workloadAcceleration = false)
        val buffered = RootlessAccelerationProfile(library, stdioBuffering = true, workloadAcceleration = false)
        assertFalse(ordinary.guestEnvironment(null).containsKey("PROOT_STDIO_BUFFER"))
        assertEquals("1", buffered.guestEnvironment(null)["PROOT_STDIO_BUFFER"])
        assertFalse(buffered.hostEnvironment.any { it.startsWith("PROOT_STDIO_BUFFER=") })
    }

    @Test fun workloadAccelerationAddsOnlyTheHostSelectedFdTimestampFlag() {
        val library = temporary.newFile("workload-profile.so")
        val published = RootlessAccelerationProfile(library, stdioBuffering = true, workloadAcceleration = false)
        val workload = RootlessAccelerationProfile(library, stdioBuffering = true, workloadAcceleration = true)
        assertFalse(published.hostEnvironment.any { it.startsWith("PROOT_FD_UTIMENS_DIRECT=") })
        assertEquals(published.hostEnvironment.toList() + "PROOT_FD_UTIMENS_DIRECT=1",
            workload.hostEnvironment.toList())
        assertEquals(published.binding, workload.binding)
        assertEquals(published.guestEnvironment("/guest/custom.so"), workload.guestEnvironment("/guest/custom.so"))
        assertFalse(workload.guestEnvironment(null).containsKey("PROOT_FD_UTIMENS_DIRECT"))
    }

    @Test fun nssBindingsAreSelectedByRuntimeAndDoNotReplaceAccountFiles() {
        val layout = RootlessDebianLayout(File(temporary.root, "nss/debian"))
        val bindings = listOf("/private/run:/run/nscd", "/private/cache:/var/cache/nscd")
        val spec = buildRootlessLaunchSpec(layout, RootlessEngine.Proot(File("/proot"), File("/loader")),
            "/bin/sh", "/root", emptyMap(), nssBindings = bindings)
        val actual = spec.arguments.toList().windowed(2).filter { it[0] == "-b" }.map { it[1] }
        assertTrue(actual.containsAll(bindings))
        assertFalse(actual.any { it.endsWith(":/etc/passwd") || it.endsWith(":/etc/group") })
        assertFalse(spec.hostEnvironment.contains("PROOT_OWNER_PIPE=1"))
    }

    @Test fun accelerationIsHostSelectedAndPreloadStaysInGuest() {
        val layout = RootlessDebianLayout(File(temporary.root, "accelerated/debian"))
        layout.rootfs.mkdirs()
        RootlessStorageFormat.prepareNewInstallation(layout.rootfs.toPath())
        val library = temporary.newFile("libproot-faststat.so")
        val spec = buildRootlessLaunchSpec(layout, RootlessEngine.Proot(File("/proot"), File("/loader")), "/bin/sh", "/root",
            mapOf("LD_PRELOAD" to "/guest/custom.so", "PROOT_FASTSTAT_SHARED" to "0",
                "PROOT_OPEN_NOTIFY" to "1", "PROOT_STDIO_BUFFER" to "forged",
                "PROOT_FD_UTIMENS_DIRECT" to "forged"), accelerationLibrary = library)
        assertTrue(spec.arguments.contains("${library.absolutePath}:/usr/local/lib/terminal-faststat.so"))
        assertTrue(spec.arguments.contains("LD_PRELOAD=/usr/local/lib/terminal-faststat.so:/guest/custom.so"))
        assertTrue(spec.arguments.contains("PROOT_FASTSTAT_SHARED=1"))
        assertFalse(spec.arguments.contains("PROOT_FASTSTAT_SHARED=0"))
        assertFalse(spec.arguments.contains("PROOT_OPEN_NOTIFY=1"))
        assertFalse(spec.arguments.contains("PROOT_STDIO_BUFFER=forged"))
        assertFalse(spec.arguments.any { it.startsWith("PROOT_FD_UTIMENS_DIRECT=") })
        assertEquals(dev.terminal.runtime.BuildConfig.ROOTLESS_WORKLOAD_ACCELERATION,
            spec.hostEnvironment.contains("PROOT_FD_UTIMENS_DIRECT=1"))
        assertEquals(dev.terminal.runtime.BuildConfig.ROOTLESS_STDIO_BUFFER,
            spec.arguments.contains("PROOT_STDIO_BUFFER=1"))
        assertFalse(spec.arguments.contains("--link2symlink"))
        assertTrue(spec.hostEnvironment.contains("PROOT_FASTPATH=1"))
        assertTrue(spec.hostEnvironment.contains("PROOT_FASTCLOSE=1"))
        assertTrue(spec.hostEnvironment.contains("PROOT_RENAME_LOCAL=1"))
        assertTrue(spec.arguments.contains("PROOT_FASTCLOSE=1"))
        assertFalse(spec.hostEnvironment.any { it.startsWith("LD_PRELOAD=") })
    }

    @Test fun verifiedEmulatedStorageRetainsLinkEmulationAndAcceleration() {
        val layout = RootlessDebianLayout(File(temporary.root, "emulated/ubuntu"), RootlessDistribution.UBUNTU)
        layout.rootfs.mkdirs()
        RootlessStorageFormat.prepareNewInstallation(layout.rootfs.toPath()) { _, _ ->
            throw java.nio.file.AccessDeniedException("hardlink")
        }
        val library = temporary.newFile("fallback-stat.so")
        val spec = buildRootlessLaunchSpec(layout, RootlessEngine.Proot(File("/proot"), File("/loader")),
            "/bin/sh", "/root", emptyMap(), accelerationLibrary = library)
        assertTrue(spec.arguments.contains("--link2symlink"))
        assertTrue(spec.arguments.any { it.contains("terminal-faststat.so") })
        assertTrue(spec.arguments.contains("PROOT_FASTSTAT_SHARED=1"))
        assertTrue(spec.hostEnvironment.contains("PROOT_FASTPATH=1"))
    }

    @Test fun accelerationRejectsMissingLibraryButMigratesUnmarkedRootfs() {
        val layout = RootlessDebianLayout(File(temporary.root, "unmarked/debian"))
        fun launch(library: File) = buildRootlessLaunchSpec(layout, RootlessEngine.Proot(File("/proot"), File("/loader")),
            "/bin/sh", "/root", emptyMap(), accelerationLibrary = library)
        assertTrue(runCatching { launch(File(temporary.root, "missing.so")) }.exceptionOrNull() is IllegalArgumentException)
        val spec = launch(temporary.newFile("present.so"))
        assertTrue(spec.arguments.contains("--link2symlink"))
        assertTrue(spec.arguments.any { it.contains("terminal-faststat.so") })
        assertTrue(spec.hostEnvironment.contains("PROOT_FASTPATH=1"))
    }

    @Test fun usbCredentialsAndClientBindAreHostSelected() {
        val layout = RootlessDebianLayout(File(temporary.root, "rootless/debian"))
        val client = File(temporary.root, "usb-client.py")
        fun spec(hostEnv: Map<String, String> = emptyMap(), script: File? = null) = buildRootlessLaunchSpec(
            layout, RootlessEngine.Proot(File("/proot"), File("/loader")), "/bin/sh", "/root",
            mapOf("TERMINAL_USB_TOKEN" to "guest-forged", "TERMINAL_USB_SOCKET" to "guest-socket"),
            usbClientFile = script, usbEnvironment = hostEnv,
        ).arguments.toList()
        assertFalse(spec().any { it.startsWith("TERMINAL_USB_") })
        val enabled = spec(mapOf("TERMINAL_USB_TOKEN" to "host-token", "TERMINAL_USB_SOCKET" to "host-socket"), client)
        assertTrue(enabled.contains("TERMINAL_USB_TOKEN=host-token"))
        assertTrue(enabled.contains("${client.absolutePath}:/usr/local/bin/terminal-usb"))
        assertFalse(enabled.any { it.contains("guest-forged") || it.contains("guest-socket") })
    }
    @get:Rule val temporary = TemporaryFolder()

    @Test fun sharedStorageIsOptInAndCannotBeEnabledByGuestEnvironment() {
        val layout = RootlessDebianLayout(File(temporary.root, "rootless/debian"))
        val proot = temporary.newFile("proot")
        val loader = temporary.newFile("loader")
        val storage = File("/storage/emulated/0")
        val env = mapOf("EXTERNAL_STORAGE" to storage.path, "SHARED_STORAGE" to storage.path)
        fun launch(grantedPath: File? = null) = buildRootlessLaunchSpec(
            layout, RootlessEngine.Proot(proot, loader), "/bin/sh", "/root", env, grantedPath,
        ).arguments.toList().windowed(2).filter { it.first() == "-b" }.map { it.last() }

        val denied = launch()
        assertFalse(denied.any { it.contains("/sdcard") || it.contains(storage.path) })
        assertEquals(denied + "${storage.path}:/sdcard", launch(storage))
        assertEquals(denied, launch(null)) // A later session after revocation has no bind.
        assertFalse(denied.contains("${layout.workspace.absolutePath}:/workspace"))
        assertFalse(launch(storage).contains(layout.root.parentFile.parentFile.absolutePath))
    }

    @Test fun onlyKernelFileSystemsUseTheBareBindForm() {
        val layout = RootlessDebianLayout(File(temporary.root, "rootless/debian"))
        // A storage directory whose host path equals its guest path still gets the pair form.
        val binds = buildRootlessLaunchSpec(
            layout, RootlessEngine.Proot(temporary.newFile("proot"), temporary.newFile("loader")),
            "/bin/sh", "/root", emptyMap(), File("/sdcard"),
        ).arguments.toList().windowed(2).filter { it.first() == "-b" }.map { it.last() }
        assertEquals(listOf("/dev", "/proc", "/sys"), binds.take(3))
        assertEquals("/sdcard:/sdcard", binds.last())
    }

    @Test fun remoteArgvPreservesLiteralArgumentsAndRemovesInternalEnvelope() {
        val argv = listOf("/bin/printf", "%s", "a b", "\$(touch nope)", "한글", "")
        val launch = buildRootlessLaunchSpec(
            RootlessDebianLayout(File(temporary.root, "rootless/debian")),
            RootlessEngine.Proot(temporary.newFile("proot"), temporary.newFile("loader")), "/bin/bash", "/workspace",
            mapOf(dev.terminal.runtime.session.SessionCommand.KEY to dev.terminal.runtime.session.SessionCommand.encode(argv)),
        )
        assertEquals(argv, launch.arguments.takeLast(argv.size))
        assertFalse(launch.arguments.any { it.startsWith("DROID_SESSION_ARGV=") })
        assertFalse(launch.arguments.contains("-l"))
    }

    @Test fun suppliesExecArgvLoaderBindingsAndSanitizedGuestEnvironment() {
        val layout = RootlessDebianLayout(File(temporary.root, "rootless/debian"))
        layout.createHostDirectories()
        val proot = temporary.newFile("proot")
        val loader = temporary.newFile("loader")

        val launch = buildRootlessLaunchSpec(
            layout,
            RootlessEngine.Proot(proot, loader),
            shell = "/bin/bash",
            cwd = "/workspace",
            env = mapOf(
                "TERM" to "xterm-256color",
                "DROID_LOGIN_SHELL" to "true",
                "SAFE_NAME" to "value",
                "PATH" to "/host/path",
                "INVALID-NAME" to "secret",
            ),
        )

        assertEquals(proot.absolutePath, launch.command)
        assertEquals(proot.absolutePath, launch.arguments.first())
        assertTrue(launch.arguments.toList().windowed(2).contains(listOf("-r", layout.rootfs.absolutePath)))
        assertTrue(launch.arguments.toList().windowed(2).contains(listOf("-w", "/workspace")))
        assertTrue(launch.arguments.contains("${layout.home.absolutePath}:/root"))
        assertFalse(launch.arguments.contains("${layout.workspace.absolutePath}:/workspace"))
        assertTrue(launch.arguments.contains("SAFE_NAME=value"))
        assertFalse(launch.arguments.contains("PATH=/host/path"))
        assertFalse(launch.arguments.any { it.startsWith("INVALID-NAME=") })
        assertEquals(listOf("/bin/bash", "-l"), launch.arguments.takeLast(2))
        assertTrue(launch.hostEnvironment.contains("PROOT_LOADER=${loader.absolutePath}"))
        assertTrue(launch.hostEnvironment.contains("PROOT_TMP_DIR=${layout.tmp.absolutePath}"))
    }
}
