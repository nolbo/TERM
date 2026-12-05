package dev.terminal.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.view.TerminalFontFamily
import dev.terminal.view.TerminalView
import java.io.File
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomFontPersistenceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun importedRegularAndItalicFontsSurviveSourceLossAndReload() {
        val regular = sourceFont()
        val italic = File.createTempFile("custom-italic-", ".ttf", context.cacheDir).apply {
            context.resources.openRawResource(R.font.google_sans_italic).use { input ->
                outputStream().use { input.copyTo(it) }
            }
        }
        val store = CustomTerminalFontStore(context)
        // Entries name the app-owned copy, never the selected document.
        val fonts = listOf(
            CustomTerminalFont(store.import(Uri.fromFile(regular)), "Regular"),
            CustomTerminalFont(store.import(Uri.fromFile(italic)), "Italic", CustomTerminalFontStyle.ITALIC),
        )
        val preferencesName = "font-persistence-${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        try {
            assertTrue(fonts.all { CustomTerminalFontStore.isAppFont(it.uri) })
            assertFalse(fonts.any { it.uri.contains(regular.name) || it.uri.contains(italic.name) })
            saveCustomTerminalFonts(preferences, fonts)
            val before = TerminalAppearance.fontFamily(preferences, context)
            val regularPixels = pixels(face(before, false))
            val italicPixels = pixels(face(before, true))
            assertFalse(regularPixels.contentEquals(pixels(BundledFonts.googleSansCode(context))))
            assertFalse(italicPixels.contentEquals(pixels(Typeface.create(BundledFonts.googleSansCode(context), Typeface.ITALIC))))
            assertTrue(regular.delete())
            assertTrue(italic.delete())

            val restoredPreferences = context.createPackageContext(context.packageName, 0)
                .getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
            val after = TerminalAppearance.fontFamily(restoredPreferences, context)
            assertEquals(fonts, customTerminalFonts(restoredPreferences))
            assertArrayEquals(regularPixels, pixels(face(after, false)))
            assertArrayEquals(italicPixels, pixels(face(after, true)))
        } finally {
            fonts.forEach { CustomTerminalFontStore(context).remove(it.uri) }
            regular.delete()
            italic.delete()
            preferences.edit().clear().commit()
        }
    }

    @Test fun legacyUriEntriesMoveToAppFontsWithoutChangingOrderOrStyle() {
        val source = sourceFont()
        val uri = Uri.fromFile(source).toString()
        val fonts = listOf(
            CustomTerminalFont(uri, "Legacy italic", CustomTerminalFontStyle.ITALIC),
            CustomTerminalFont(uri, "Legacy regular"),
        )
        val preferences = context.getSharedPreferences("font-migration-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        try {
            saveCustomTerminalFonts(preferences, fonts)
            val before = TerminalAppearance.fontFamily(preferences, context)
            val expected = pixels(before.primaryTypeface)
            assertNotSame(BundledFonts.googleSansCode(context), before.primaryTypeface)
            val migrated = customTerminalFonts(preferences)
            assertEquals(fonts.map { it.name to it.style }, migrated.map { it.name to it.style })
            assertTrue(migrated.all { CustomTerminalFontStore.isAppFont(it.uri) })
            assertEquals("Both styles share one copy", 1, migrated.map { it.uri }.distinct().size)
            assertTrue(source.delete())
            val after = TerminalAppearance.fontFamily(preferences, context)
            assertEquals(migrated, customTerminalFonts(preferences))
            assertArrayEquals(expected, pixels(after.primaryTypeface))
        } finally {
            customTerminalFonts(preferences).forEach { CustomTerminalFontStore(context).remove(it.uri) }
            CustomTerminalFontStore(context).remove(uri)
            source.delete()
            preferences.edit().clear().commit()
        }
    }

    @Test fun failedReimportPreservesThePreviouslyStoredFont() {
        val source = sourceFont()
        val uri = Uri.fromFile(source)
        val store = CustomTerminalFontStore(context)
        var id: String? = null
        try {
            id = store.import(uri)
            val expected = bytes(store.load(id))
            source.writeText("not a font")
            assertTrue(runCatching { store.import(uri) }.isFailure)
            assertArrayEquals(expected, bytes(store.load(id)))
            assertTrue(source.delete())
            assertArrayEquals(expected, bytes(CustomTerminalFontStore(context).load(id)))
        } finally {
            id?.let(store::remove)
            source.delete()
        }
    }

    @Test fun unavailableFontIsRetriedOnTheSameViewWithoutChangingPreferences() {
        val source = File(context.cacheDir, "recover-font-${UUID.randomUUID()}.ttf")
        val font = CustomTerminalFont(Uri.fromFile(source).toString(), "Temporarily unavailable")
        val preferences = context.getSharedPreferences("font-retry-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        try {
            saveCustomTerminalFonts(preferences, listOf(font))
            instrumentation.runOnMainSync {
                val view = TerminalView(context, null)
                val rendererField = TerminalView::class.java.getDeclaredField("mRenderer").apply { isAccessible = true }
                TerminalAppearance.apply(preferences, view)
                val fallbackRenderer = rendererField.get(view)
                val typefaceField = fallbackRenderer.javaClass.getDeclaredField("mTypeface").apply { isAccessible = true }
                assertSame(BundledFonts.googleSansCode(context), typefaceField.get(fallbackRenderer))

                File("/system/fonts/Roboto-Regular.ttf").copyTo(source)
                TerminalAppearance.apply(preferences, view)
                val recoveredRenderer = rendererField.get(view)
                assertNotSame(fallbackRenderer, recoveredRenderer)
                assertNotSame(BundledFonts.googleSansCode(context), typefaceField.get(recoveredRenderer))
                val recovered = customTerminalFonts(preferences).single()
                assertEquals(font.name, recovered.name)
                assertTrue("A readable legacy entry is moved to an app copy", CustomTerminalFontStore.isAppFont(recovered.uri))
                TerminalAppearance.apply(preferences, view)
                assertSame("Successful fonts must still reuse the renderer", recoveredRenderer, rendererField.get(view))
            }
        } finally {
            customTerminalFonts(preferences).forEach { CustomTerminalFontStore(context).remove(it.uri) }
            CustomTerminalFontStore(context).remove(font.uri)
            source.delete()
            preferences.edit().clear().commit()
        }
    }

    private fun bytes(font: android.graphics.fonts.Font): ByteArray =
        font.buffer.duplicate().let { buffer -> ByteArray(buffer.remaining()).also { buffer.get(it) } }

    private fun sourceFont(): File = File.createTempFile("custom-font-", ".ttf", context.cacheDir).apply {
        File("/system/fonts/Roboto-Regular.ttf").copyTo(this, overwrite = true)
    }

    private fun face(family: TerminalFontFamily, italic: Boolean): Typeface {
        val text = "MW09 abc".toCharArray()
        return family.getTypefaceForText(text, 0, text.size, false, italic)
    }

    private fun pixels(typeface: Typeface): IntArray {
        val bitmap = Bitmap.createBitmap(400, 64, Bitmap.Config.ARGB_8888)
        return try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface; textSize = 32f }
            Canvas(bitmap).drawText("MW09 abc", 8f, 42f, paint)
            IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally {
            bitmap.recycle()
        }
    }
}
