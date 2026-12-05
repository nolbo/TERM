package dev.terminal.runtime.session

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SshConnectionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun profile(ssh: SshConnection?, startup: String = "") = SessionProfile("p", "Server", SessionRuntime.NATIVE,
        "/bin/sh", listOf("-l"), startupCommand = startup, ssh = ssh)

    /** Runs the launch argv with a fake ssh that records its NUL-separated arguments. */
    private fun run(spec: SessionLaunchSpec, home: File = temp.newFolder(),
        env: Map<String, String> = emptyMap()): Pair<Int, List<String>> {
        val bin = temp.newFolder()
        val record = File(bin, "args")
        File(bin, "ssh").apply {
            writeText("#!/bin/sh\nfor a in \"\$@\"; do printf '%s\\000' \"\$a\"; done > '${record.path}'\nprintf '%s' \"\$SSH_AUTH_SOCK\" > \"\$HOME/ssh-env\"\n" +
                "printf '%s' \"\${TERM_SSH_IDENTITY:-unset}\" > \"\$HOME/ssh-identity-env\"\n" +
                "while [ \$# -gt 0 ]; do if [ \"\$1\" = -i ]; then cp \"\$2\" \"\$HOME/key-copy\"; " +
                "ls -l \"\$2\" > \"\$HOME/key-mode\"; printf '%s' \"\$2\" > \"\$HOME/key-path\"; fi; shift; done\n")
            setExecutable(true)
        }
        val process = ProcessBuilder(spec.arguments()).redirectErrorStream(true).apply {
            environment()["PATH"] = bin.path + ":/usr/bin:/bin"
            environment()["HOME"] = home.path
            environment()["TMPDIR"] = temp.root.path
            environment().putAll(env)
        }.start()
        process.inputStream.readBytes()
        val status = process.waitFor()
        return status to (if (record.exists()) record.readText().removeSuffix("\u0000").split('\u0000') else emptyList())
    }

    @Test fun profileWithoutSshKeepsShellLaunch() {
        assertNull(profile(null).resolve().ssh)
        assertEquals(listOf("/bin/sh", "-l"), profile(null).resolve().arguments())
    }

    @Test fun sshRoundTripsThroughLaunchSnapshot() {
        val ssh = SshConnection("example.com", 2222, "droid", "~/.ssh/id_ed25519", "-o ServerAliveInterval=30",
            "echo before", "tmux new -A -s main")
        val spec = profile(ssh).resolve()
        val decoded = SessionLaunchSpec.fromJson(spec.toJson().toString())
        assertEquals(ssh, decoded.ssh)
        assertEquals(spec, decoded)
        assertEquals(ssh, decoded.toProfile().ssh)
        assertNull(SessionLaunchSpec.fromJson(profile(null).resolve().toJson().toString()).ssh)
        assertEquals("droid@example.com:2222", ssh.destination)
        assertEquals("[::1]:22", SshConnection("[::1]", 22).destination)
        assertEquals("host", SshConnection("host").destination)
    }

    @Test fun launchExecsSshWithLiteralArguments() {
        val home = temp.newFolder()
        val (status, args) = run(profile(SshConnection("10.0.0.5", 2200, "o'neil", "~/keys/my key",
            "-o ServerAliveInterval=30 -o 'SetEnv=A=b c'", "", "cd /srv && ls")).resolve(), home)
        assertEquals(0, status)
        assertEquals(listOf("-t", "-p", "2200", "-l", "o'neil", "-i", home.path + "/keys/my key",
            "-o", "ServerAliveInterval=30", "-o", "SetEnv=A=b c", "10.0.0.5", "cd /srv && ls\nexec \$SHELL -l"), args)
    }

    @Test fun minimalConnectionOmitsOptionalArguments() {
        assertEquals(0 to listOf("[::1]".removeSurrounding("[", "]")), run(profile(SshConnection("[::1]")).resolve()))
        assertEquals(listOf("-i", "/data/key"), run(profile(SshConnection("h", identityFile = "/data/key")).resolve()).second.take(2))
    }

    @Test fun localCommandRunsInSameShellAndFailureCancelsConnection() {
        val marker = File(temp.root, "startup")
        val ok = profile(SshConnection("host", localCommand = "export SSH_AUTH_SOCK=/tmp/agent\ntouch '${marker.path}'",
            remoteCommand = "echo \"\$SSH_AUTH_SOCK\""), startup = "true").resolve()
        val home = temp.newFolder()
        val (status, args) = run(ok, home)
        assertEquals(0, status)
        assertTrue(marker.exists())
        assertEquals("/tmp/agent", File(home, "ssh-env").readText())
        assertEquals("host", args[1])
        val (failed, none) = run(profile(SshConnection("host", localCommand = "false")).resolve())
        assertEquals(1, failed)
        assertTrue(none.isEmpty())
    }

    @Test fun invalidConnectionsAreRejected() {
        for (bad in listOf("", "-oProxyCommand=x", "a b", "host;rm", "a\nb")) {
            assertTrue(bad, runCatching { SshConnection(bad) }.isFailure)
        }
        assertTrue(runCatching { SshConnection("h", 0) }.isFailure)
        assertTrue(runCatching { SshConnection("h", 65536) }.isFailure)
        assertTrue(runCatching { SshConnection("h", user = "-oX") }.isFailure)
        assertTrue(runCatching { SshConnection("h", user = "a b") }.isFailure)
        assertTrue(runCatching { SshConnection("h", options = "-v\nreboot") }.isFailure)
        assertTrue(runCatching { SshConnection("h", remoteCommand = "a\u0000") }.isFailure)
        SshConnection("fe80::1%wlan0", 22, "user.name", options = "-v\t-4")
    }

    private val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH PRIVATE KEY-----"

    @Test fun importedKeyIsWrittenOwnerOnlyPassedToSshAndRemoved() {
        val id = "a".repeat(64)
        val ssh = SshConnection("host", user = "me", identityKey = id, identityKeyName = "id_ed25519")
        assertEquals(ssh, SessionLaunchSpec.fromJson(profile(ssh).resolve().toJson().toString()).ssh)
        assertFalse(profile(ssh).resolve().toJson().toString().contains("PRIVATE KEY"))
        val home = temp.newFolder()
        val (status, args) = run(profile(ssh, startup = "true").resolve(), home, mapOf(SshConnection.IDENTITY_ENV to key))
        assertEquals(0, status)
        val keyPath = File(home, "key-path").readText()
        assertEquals(listOf("-l", "me", "-i", keyPath, "host"), args)
        assertEquals(key + "\n", File(home, "key-copy").readText())
        assertTrue(File(home, "key-mode").readText().startsWith("-rw-------"))
        assertEquals("unset", File(home, "ssh-identity-env").readText())
        assertFalse("temporary key must be deleted", File(keyPath).exists())
        assertFalse(File(keyPath).parentFile!!.exists())
    }

    @Test fun importedKeyWithoutContentOrFailedPreCommandDoesNotConnectAndCleansUp() {
        val ssh = SshConnection("host", identityKey = "b".repeat(64))
        val (missing, none) = run(profile(ssh).resolve())
        assertEquals(1, missing)
        assertTrue(none.isEmpty())
        val (failed, still) = run(profile(ssh.copy(localCommand = "exit 3")).resolve(), env = mapOf(SshConnection.IDENTITY_ENV to key))
        assertEquals(3, failed)
        assertTrue(still.isEmpty())
        assertTrue(temp.root.listFiles()!!.none { it.name.startsWith("term-ssh.") })
    }

    @Test fun importedKeyAndPathAreExclusiveAndValidated() {
        assertTrue(runCatching { SshConnection("h", identityFile = "~/k", identityKey = "c".repeat(64)) }.isFailure)
        assertTrue(runCatching { SshConnection("h", identityKey = "../x") }.isFailure)
        assertTrue(runCatching { SshConnection("h", identityKey = "c".repeat(64), identityKeyName = "a\nb") }.isFailure)
    }
}
