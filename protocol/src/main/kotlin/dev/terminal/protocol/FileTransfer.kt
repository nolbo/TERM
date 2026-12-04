package dev.terminal.protocol

import java.security.MessageDigest

/**
 * Remnant of TFT1 (guest vsock 40505). The host no longer opens that stream; only the shared
 * SHA-256 check used by local folder copies and the greeting magic used by device fixtures remain.
 */
object FileTransfer {
    const val MAGIC = 0x54465431
    fun verify(expected: ByteArray, actual: ByteArray) { require(expected.size == 32 && MessageDigest.isEqual(expected, actual)) { "SHA-256 verification failed" } }
}
