package dev.terminal.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.fonts.Font
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * App-owned font copies. A newly added font is identified by the SHA-256 of its bytes
 * ([APP_FONT_PREFIX]), so it never refers to the selected document again: deleting or moving the
 * original file, or losing the document provider, cannot remove it. Older entries stored the
 * document URI; [migrate] adopts their existing copy (or imports it once while still readable).
 */
internal class CustomTerminalFontStore(context: Context) {
    private val app = context.applicationContext
    private val directory = File(app.filesDir, "terminal-fonts")

    /** Copies and validates the selected document, then returns the app-owned font ID. */
    fun import(uri: Uri): String {
        check(directory.mkdirs() || directory.isDirectory)
        val temporary = File.createTempFile("font-", ".tmp", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            app.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Cannot open font" }
                FileOutputStream(temporary).use { output ->
                    DigestInputStream(input, digest).copyTo(output)
                    output.fd.sync()
                }
            }
            validate(temporary)
            val id = APP_FONT_PREFIX + hex(digest.digest())
            val target = appFile(id)
            if (!target.isFile) check(temporary.renameTo(target)) { "Cannot store font" }
            return id
        } finally {
            temporary.delete()
        }
    }

    fun load(id: String): Font {
        if (isAppFont(id)) return Font.Builder(appFile(id)).build()
        // An entry not yet migrated: use its copy, importing once only if none exists.
        val legacy = legacyFile(id)
        return Font.Builder(if (legacy.isFile) legacy else appFile(import(Uri.parse(id)))).build()
    }

    /** Deletes the copy. Callers remove a font only when no style still lists it. */
    fun remove(id: String) {
        if (isAppFont(id)) appFile(id).delete() else {
            legacyFile(id).delete()
            releaseDocument(id)
        }
    }

    /** Converts URI entries to app-owned IDs; entries whose bytes are unavailable stay unchanged. */
    fun migrate(fonts: List<CustomTerminalFont>): List<CustomTerminalFont> {
        if (fonts.all { isAppFont(it.uri) }) return fonts
        val adopted = mutableMapOf<String, String?>()
        return fonts.map { font ->
            if (isAppFont(font.uri)) font
            else adopted.getOrPut(font.uri) { adopt(font.uri) }?.let { font.copy(uri = it) } ?: font
        }.distinctBy { it.uri to it.style }
    }

    /** Reads the saved list, migrating and saving it once if it still has URI entries. */
    fun migrated(preferences: SharedPreferences): List<CustomTerminalFont> {
        val fonts = customTerminalFonts(preferences)
        val migrated = migrate(fonts)
        if (migrated != fonts) saveCustomTerminalFonts(preferences, migrated)
        return migrated
    }

    private fun adopt(uri: String): String? = runCatching {
        val legacy = legacyFile(uri)
        val id = if (legacy.isFile) {
            validate(legacy)
            val id = APP_FONT_PREFIX + hex(MessageDigest.getInstance("SHA-256").digest(legacy.readBytes()))
            val target = appFile(id)
            if (target.isFile) legacy.delete() else check(legacy.renameTo(target)) { "Cannot store font" }
            id
        } else import(Uri.parse(uri))
        releaseDocument(uri)
        id
    }.getOrNull()

    private fun validate(file: File) {
        val font = Font.Builder(file).build()
        require(OpenTypeCmap.codePointRanges(font.buffer, font.ttcIndex).isNotEmpty()) { "Invalid font" }
    }

    private fun releaseDocument(uri: String) {
        runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun appFile(id: String): File {
        val hash = id.removePrefix(APP_FONT_PREFIX)
        require(hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid font ID" }
        return File(directory, "$hash.ttf")
    }

    private fun legacyFile(uri: String) =
        File(directory, hex(MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))) + ".font")

    companion object {
        const val APP_FONT_PREFIX = "app-font:"
        fun isAppFont(id: String) = id.startsWith(APP_FONT_PREFIX)
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
