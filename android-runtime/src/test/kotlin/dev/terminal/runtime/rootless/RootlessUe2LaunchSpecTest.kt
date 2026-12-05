package dev.terminal.runtime.rootless

import dev.terminal.runtime.R
import dev.terminal.runtime.runtimeText
import dev.terminal.runtime.runtimeUserMessage
import dev.terminal.runtime.storage.SharedFolder
import dev.terminal.runtime.storage.SharedFolderBinding
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootlessUe2LaunchSpecTest {
    @get:Rule val temporary = TemporaryFolder()
    private val engine = RootlessEngine.Ue2(File("/apk/lib/libue2.so"))

    private fun nativeLayout(path: String = "ue2/debian", distribution: RootlessDistribution = RootlessDistribution.DEBIAN) =
        RootlessDebianLayout(File(temporary.root, path), distribution).apply {
            createHostDirectories()
            rootfs.mkdirs()
            RootlessStorageFormat.prepareNewInstallation(rootfs.toPath())
        }

    private fun share(name: String) = SharedFolderBinding(SharedFolder(UUID.randomUUID().toString(), name, emptySet()),
        temporary.newFolder("share-$name"))

    @Test fun rendersOneBindPlanAsUe2OptionsInPRootOrderWithExplicitSeparator() {
        val layout = nativeLayout()
        val resolver = temporary.newFile("resolver")
        val storage = temporary.newFolder("storage")
        val usb = temporary.newFile("usb-client")
        val code = share("Code")
        val spec = buildRootlessLaunchSpec(layout, engine, "/bin/bash", "/workspace",
            mapOf("TERM" to "xterm-256color", "SAFE_NAME" to "value", "LD_PRELOAD" to "/guest/custom.so",
                "PROOT_NO_SECCOMP" to "1", "PATH" to "/host/path"),
            sharedStorage = storage, usbClientFile = usb,
            usbEnvironment = mapOf("TERMINAL_USB_TOKEN" to "host-token", "TERMINAL_USB_SOCKET" to "host-socket"),
            resolverFile = resolver, shares = listOf(code))
        val expected = listOf("/apk/lib/libue2.so", "--rootfs", layout.rootfs.absolutePath,
            "--bind", "/dev:/dev", "--bind", "/proc:/proc", "--bind", "/sys:/sys",
            "--bind", "${File(layout.tmp, "graphics-shm").absolutePath}:/dev/shm",
            "--bind", "${layout.home.absolutePath}:/root",
            "--share", "${code.directory.absolutePath}:/mnt/term-shares/Code",
            "--bind", "${resolver.absolutePath}:/etc/resolv.conf",
            "--share", "${storage.absolutePath}:/sdcard",
            "--bind", "${usb.absolutePath}:/usr/local/bin/terminal-usb",
            "--cwd", "/workspace", "--supervise", "--", "/usr/bin/env", "-i", "HOME=/root", "USER=root")
        val arguments = spec.arguments.toList()
        assertEquals(expected, arguments.take(expected.size))
        assertEquals(listOf("/bin/bash", "-l"), arguments.takeLast(2))
        assertEquals("/apk/lib/libue2.so", spec.command)
        assertEquals("/workspace", spec.guestCwd)
        assertEquals(layout.root.absolutePath, spec.hostCwd)
        assertEquals(listOf("HOME=${layout.home.absolutePath}", "TMPDIR=${layout.tmp.absolutePath}"), spec.hostEnvironment.toList())
        assertEquals(1, arguments.count { it == "--" })
        // No PRoot syntax, PRoot acceleration or PRoot variables anywhere.
        listOf("-0", "-r", "-b", "-w", "--link2symlink", "--kill-on-exit").forEach { assertFalse(it, it in arguments) }
        assertFalse(arguments.any { it.startsWith("PROOT_") || it.contains("terminal-faststat") || it.contains("nscd") })
        assertFalse(spec.hostEnvironment.any { it.startsWith("PROOT_") })
        assertTrue("SAFE_NAME=value" in arguments)
        assertTrue("LD_PRELOAD=/guest/custom.so" in arguments) // A user's own preload passes through.
        assertFalse("PATH=/host/path" in arguments)
        assertTrue("TERMINAL_USB_TOKEN=host-token" in arguments)
    }

    @Test fun maintenanceCommandsLeaveSupervisionToTheCaller() {
        val layout = nativeLayout()
        val interactive = buildRootlessLaunchSpec(layout, engine, "/bin/sh", "/root", emptyMap()).arguments.toList()
        val maintenance = buildRootlessLaunchSpec(layout, engine, "/bin/sh", "/", emptyMap(), maintenance = true).arguments.toList()
        assertTrue("--supervise" in interactive)
        assertFalse("--supervise" in maintenance)
        assertFalse("--kill-on-exit" in maintenance)
        assertEquals(maintenance.indexOf("--cwd") + 2, maintenance.indexOf("--"))
        // PRoot output does not depend on the flag.
        val proot = RootlessEngine.Proot(File("/proot"), File("/loader"))
        assertEquals(buildRootlessLaunchSpec(layout, proot, "/bin/sh", "/", emptyMap()).arguments.toList(),
            buildRootlessLaunchSpec(layout, proot, "/bin/sh", "/", emptyMap(), maintenance = true).arguments.toList())
    }

    @Test fun storageFormatsOtherThanNativeHardLinksAreRefused() {
        val legacy = RootlessDebianLayout(File(temporary.root, "legacy/debian")).apply { createHostDirectories(); rootfs.mkdirs() }
        val emulated = RootlessDebianLayout(File(temporary.root, "emulated/ubuntu"), RootlessDistribution.UBUNTU).apply {
            createHostDirectories()
            rootfs.mkdirs()
            RootlessStorageFormat.prepareNewInstallation(rootfs.toPath()) { _, _ -> throw java.nio.file.AccessDeniedException("hardlink") }
        }
        for ((layout, format) in listOf(legacy to "LEGACY_EMULATED", emulated to "EMULATED")) {
            val failure = runCatching { buildRootlessLaunchSpec(layout, engine, "/bin/sh", "/root", emptyMap()) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(runtimeText(R.string.l10n_rt_ue2_format_unsupported, format), failure?.message)
        }
    }

    @Test fun bindCountColonsAndUncleanPathsAreRefusedNeverTruncated() {
        val layout = nativeLayout()
        // Five fixed binds plus 27 shares is exactly ue2's limit; one more is refused.
        val shares = (0 until 28).map { share("S$it") }
        assertEquals(UE2_MAX_BINDS, buildRootlessLaunchSpec(layout, engine, "/bin/sh", "/root", emptyMap(),
            shares = shares.take(27)).arguments.count { it == "--bind" || it == "--share" })
        val tooMany = runCatching { buildRootlessLaunchSpec(layout, engine, "/bin/sh", "/root", emptyMap(), shares = shares) }
        assertEquals(runtimeText(R.string.l10n_rt_ue2_bind_limit, UE2_MAX_BINDS, UE2_MAX_BINDS + 1), tooMany.exceptionOrNull()?.message)

        val colon = runCatching { ue2BindOptions(listOf(RootlessBind("/data/a:b", "/mnt/x:y"))) }.exceptionOrNull()
        assertTrue(colon is IllegalArgumentException && colon.runtimeUserMessage()?.messageRes == R.string.l10n_rt_ue2_bind_colon)
        // The host side may contain ':' because ue2 splits at the last one.
        assertEquals(listOf("--share", "/data/a:b:/mnt/x"), ue2BindOptions(listOf(RootlessBind("/data/a:b", "/mnt/x", share = true))))
        assertEquals(listOf("--bind", "/data/a/b:/mnt/x"), ue2BindOptions(listOf(RootlessBind("/data//a/b/", "/mnt/x"))))
        listOf("/data/./a", "/data/../a", "relative").forEach { host ->
            assertTrue(host, runCatching { ue2BindOptions(listOf(RootlessBind(host, "/mnt/x"))) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { ue2BindOptions(listOf(RootlessBind("/data/a", "/mnt/../x"))) }.exceptionOrNull() is IllegalArgumentException)

        temporary.newFolder("detour")
        val unclean = nativeLayout("detour/../unclean/debian")
        val refused = runCatching { buildRootlessLaunchSpec(unclean, engine, "/bin/sh", "/root", emptyMap()) }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException && refused.message.orEmpty().contains("rootfs"))
    }

    @Test fun prootAccelerationAndNssCacheAreRefusedForUe2() {
        val layout = nativeLayout()
        val library = temporary.newFile("libproot-faststat.so")
        assertTrue(runCatching { buildRootlessLaunchSpec(layout, engine, "/bin/sh", "/root", emptyMap(), accelerationLibrary = library) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { buildRootlessLaunchSpec(layout, engine, "/bin/sh", "/root", emptyMap(),
            nssBindings = listOf("/private/run:/run/nscd")) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(null, rootlessAccelerationLibrary(engine))
    }

    @Test fun remoteArgvFollowsTheSeparatorUnchanged() {
        val argv = listOf("/bin/printf", "%s", "--rootfs", "-0", "한글", "")
        val spec = buildRootlessLaunchSpec(nativeLayout(), engine, "/bin/bash", "/workspace",
            mapOf(dev.terminal.runtime.session.SessionCommand.KEY to dev.terminal.runtime.session.SessionCommand.encode(argv)))
        assertEquals(argv, spec.arguments.takeLast(argv.size))
        assertFalse(spec.arguments.any { it.startsWith("DROID_SESSION_ARGV=") })
    }
}
