package dev.terminal.protocol

import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class FileTransferTest {
    @Test fun verifyAcceptsOnlyAnIdenticalSha256() {
        val digest = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1, 2, 3))
        FileTransfer.verify(digest, digest.copyOf())
        assertTrue(runCatching { FileTransfer.verify(ByteArray(32), ByteArray(32) { 1 }) }.isFailure)
        assertTrue(runCatching { FileTransfer.verify(ByteArray(16), ByteArray(16)) }.isFailure)
    }
}
