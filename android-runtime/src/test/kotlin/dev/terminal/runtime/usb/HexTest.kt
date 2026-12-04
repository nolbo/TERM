package dev.terminal.runtime.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HexTest {
    @Test fun encodesEveryByteValueAsTheOldPerByteFormatDid() {
        val all = ByteArray(256) { it.toByte() }
        assertEquals(all.joinToString("") { "%02x".format(it.toInt() and 255) }, Hex.encode(all))
    }

    @Test fun encodesOnlyTheReadPrefix() {
        val bytes = byteArrayOf(0x0a, 0xff.toByte(), 0x10, 0x7f)
        assertEquals("0aff", Hex.encode(bytes, 2))
        assertEquals("", Hex.encode(bytes, 0))
        assertThrows(IllegalArgumentException::class.java) { Hex.encode(bytes, 5) }
        assertThrows(IllegalArgumentException::class.java) { Hex.encode(bytes, -1) }
    }
}
