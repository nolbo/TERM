package dev.terminal.runtime.session

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class SshKeyStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH PRIVATE KEY-----"

    @Test fun importNormalizesDeduplicatesAndStoresOwnerOnly() {
        val store = SshKeyStore.inFilesDir(temp.root)
        val id = store.import((key.replace("\n", "\r\n") + "\r\n\r\n").toByteArray())
        assertTrue(SshKeyStore.isKeyId(id))
        assertEquals(key, store.read(id))
        assertEquals(id, store.import(key.toByteArray()))
        val stored = temp.root.resolve("ssh-keys").listFiles()!!.single()
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(stored.toPath())))
        assertNull(store.read("0".repeat(64)))
        assertNull(store.read("../etc/passwd"))
        assertNotEquals(id, store.import("-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----".toByteArray()))
    }

    @Test fun rejectsPublicKeysBinaryAndOversizedFiles() {
        val store = SshKeyStore(temp.root)
        for (bad in listOf("ssh-ed25519 AAAA user@host", "-----BEGIN PUBLIC KEY-----\nAA\n-----END PUBLIC KEY-----",
            key.replace("\n", "\u0000"), "-----BEGIN OPENSSH PRIVATE KEY-----\n" + "A".repeat(5000) + "\n-----END OPENSSH PRIVATE KEY-----")) {
            assertTrue(bad.take(30), runCatching { store.import(bad.toByteArray()) }.isFailure)
        }
        assertTrue(runCatching { store.import(ByteArray(SshKeyStore.MAX_BYTES + 1) { 'A'.code.toByte() }) }.isFailure)
    }

    @Test fun retainOnlyDeletesUnreferencedKeysOutsideTheDraftGrace() {
        val store = SshKeyStore(temp.root)
        val kept = store.import(key.toByteArray())
        val removed = store.import(key.replace("AAAAA", "BBBBB").toByteArray())
        val draft = store.import(key.replace("AAAAA", "CCCCC").toByteArray())
        temp.root.resolve("$kept.key").setLastModified(1_000)
        temp.root.resolve("$removed.key").setLastModified(1_000)
        assertEquals(listOf(removed), store.retainOnly(setOf(kept), keepModifiedAfter = 10_000))
        assertTrue(store.contains(kept))
        assertTrue(store.contains(draft))
        assertFalse(store.contains(removed))
        assertEquals(setOf(draft), store.retainOnly(setOf(kept)).toSet())
    }
}
