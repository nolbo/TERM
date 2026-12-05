package dev.terminal.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomTerminalFontsTest {
    @Test fun customFontsRoundTripInPriorityOrderAndDeduplicateUris() {
        val fonts = listOf(
            CustomTerminalFont("content://fonts/first", "First.ttf"),
            CustomTerminalFont("content://fonts/second", "Second.otf"),
            CustomTerminalFont("content://fonts/first", "Duplicate.ttf"),
        )

        assertEquals(fonts.take(2), parseCustomTerminalFonts(serializeCustomTerminalFonts(fonts)))
    }

    @Test fun malformedEntriesAreIgnoredWithoutChangingOtherPriorities() {
        val parsed = parseCustomTerminalFonts("""[{"uri":"content://fonts/a","name":"A.ttf"},{"name":"missing"},false,{"uri":"content://fonts/b","name":"B.ttf"}]""")

        assertEquals(listOf("content://fonts/a", "content://fonts/b"), parsed.map { it.uri })
    }

    @Test fun italicFontsRoundTripSeparatelyFromRegularFonts() {
        val fonts = listOf(
            CustomTerminalFont("content://fonts/regular", "Regular.ttf"),
            CustomTerminalFont("content://fonts/italic", "Italic.ttf", CustomTerminalFontStyle.ITALIC),
        )

        assertEquals(fonts, parseCustomTerminalFonts(serializeCustomTerminalFonts(fonts)))
        assertEquals(CustomTerminalFontStyle.REGULAR, parseCustomTerminalFonts("""[{"uri":"content://fonts/old","name":"Old.ttf"}]""").single().style)
    }

    @Test fun reorderChangesOnlyTheEditedStyle() {
        val italic = CustomTerminalFontStyle.ITALIC
        val fonts = listOf(
            CustomTerminalFont("a", "A"),
            CustomTerminalFont("x", "X", italic),
            CustomTerminalFont("b", "B"),
            CustomTerminalFont("c", "C"),
            CustomTerminalFont("y", "Y", italic),
        )

        assertEquals(listOf("c", "x", "a", "b", "y"),
            reorderCustomTerminalFonts(fonts, CustomTerminalFontStyle.REGULAR, listOf("c", "a", "b")).map { it.uri })
        assertEquals(listOf("a", "y", "b", "c", "x"), reorderCustomTerminalFonts(fonts, italic, listOf("y", "x")).map { it.uri })
        assertTrue("A stale or partial order is ignored",
            reorderCustomTerminalFonts(fonts, CustomTerminalFontStyle.REGULAR, listOf("b", "a")) === fonts)
    }

    @Test fun addingAppendsOnceAndRemovingKeepsTheOtherStyle() {
        val regular = CustomTerminalFont("app-font:a", "A.ttf")
        val italic = regular.copy(style = CustomTerminalFontStyle.ITALIC)
        val other = CustomTerminalFont("app-font:b", "B.ttf")
        val added = addCustomTerminalFont(listOf(regular, other), italic)
        assertEquals(listOf(regular, other, italic), added)
        assertEquals(added, addCustomTerminalFont(added, regular.copy(name = "Again.ttf")))
        val removed = removeCustomTerminalFont(added, regular)
        assertEquals(listOf(other, italic), removed)
        assertTrue("The copy stays while another style lists it", removed.any { it.uri == regular.uri })
    }

    @Test fun importFailuresMapToSpecificMessagesAndNeverToExceptionText() {
        assertEquals(R.string.settings_font_import_unreadable,
            CustomTerminalFontStore.importFailureMessage(FontImportException(FontImportFailure.UNREADABLE)))
        assertEquals(R.string.settings_font_import_invalid,
            CustomTerminalFontStore.importFailureMessage(FontImportException(FontImportFailure.INVALID)))
        assertEquals(R.string.settings_font_import_storage,
            CustomTerminalFontStore.importFailureMessage(FontImportException(FontImportFailure.STORAGE)))
        assertEquals(R.string.custom_font_import_error,
            CustomTerminalFontStore.importFailureMessage(IllegalStateException("raw")))
    }

    @Test fun numberDialogsAcceptOnlyTheRealRule() {
        val memory = AVF_MANUAL_MEMORY_RANGE
        assertEquals(0, integerSettingValue("0", memory, zeroIsAutomatic = true))
        assertEquals(null, integerSettingValue("100", memory, zeroIsAutomatic = true))
        assertEquals(512, integerSettingValue(" 512 ", memory, zeroIsAutomatic = true))
        assertEquals(32768, integerSettingValue("32768", memory, zeroIsAutomatic = true))
        assertEquals(null, integerSettingValue("32769", memory, zeroIsAutomatic = true))
        assertEquals(null, integerSettingValue("0", 4..72, zeroIsAutomatic = false))
        assertEquals(null, integerSettingValue("", 4..72, zeroIsAutomatic = false))
        assertEquals(null, integerSettingValue("1e3", 4..72, zeroIsAutomatic = false))
        assertEquals(12, integerSettingValue("12", 4..72, zeroIsAutomatic = false))
    }

    @Test fun sourceReadFailuresAreUnreadableWhileWriteFailuresStayStorageErrors() {
        val failingSource = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("provider gone")
        }
        val read = runCatching { SourceReadFailures(failingSource).copyTo(java.io.ByteArrayOutputStream()) }
        assertEquals(FontImportFailure.UNREADABLE, (read.exceptionOrNull() as FontImportException).reason)

        val fullDisk = object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("ENOSPC")
        }
        val write = runCatching { SourceReadFailures(java.io.ByteArrayInputStream(byteArrayOf(1, 2))).copyTo(fullDisk) }
        // Not a FontImportException: the caller maps it to STORAGE.
        assertTrue(write.exceptionOrNull() is java.io.IOException)
    }
}
