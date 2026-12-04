package dev.terminal.runtime.usb

/** Lower-case hexadecimal for USB/document payloads; one table lookup per nibble, no per-byte formatting. */
internal object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    fun encode(bytes: ByteArray, count: Int = bytes.size): String {
        require(count in 0..bytes.size) { "Invalid hex length" }
        val out = CharArray(count * 2)
        for (index in 0 until count) {
            val value = bytes[index].toInt() and 0xff
            out[index * 2] = DIGITS[value ushr 4]
            out[index * 2 + 1] = DIGITS[value and 0x0f]
        }
        return String(out)
    }
}
