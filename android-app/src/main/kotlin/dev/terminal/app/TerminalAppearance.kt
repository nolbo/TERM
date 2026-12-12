package dev.terminal.app

import android.content.SharedPreferences
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.fonts.FontFamily
import android.util.TypedValue
import dev.terminal.view.TerminalFontFamily
import java.util.Properties
import java.util.WeakHashMap
import kotlin.math.roundToInt

/** Applies persisted renderer-only preferences; it never changes the runtime process. */
object TerminalAppearance {
    const val KEY_PADDING = "terminal-padding-dp"
    const val DEFAULT_PADDING_DP = 4
    val PADDING_RANGE = 0..32
    const val DEFAULT_FONT_SIZE_SP = 10
    const val KEY_PALETTE = "palette"
    const val KEY_FOLLOW_TUI_BACKGROUND = "follow-tui-background"
    const val CUSTOM_PALETTE = "CUSTOM"
    const val KEY_LIGHT_PALETTE = "light-palette"
    const val DEFAULT_LIGHT_PALETTE = "TERM_LIGHT"
    const val KEY_USE_LIGHT_PALETTE = "use-light-palette"
    private const val KEY_CUSTOM_LIGHT_PREFIX = "custom-light-palette-"
    private const val KEY_CUSTOM_FOREGROUND = "custom-palette-foreground"
    private const val KEY_CUSTOM_BACKGROUND = "custom-palette-background"
    private const val KEY_CUSTOM_CURSOR = "custom-palette-cursor"
    private const val KEY_CUSTOM_ANSI_PREFIX = "custom-palette-color-"

    data class PaletteColors(
        val foreground: String,
        val background: String,
        val cursor: String,
        val ansi: List<String>,
    ) {
        init {
            require(ansi.size == ANSI_COLOR_COUNT)
        }

        fun toList(): List<String> = listOf(foreground, background, cursor) + ansi

        fun asProperties(): Properties = Properties().apply {
            setProperty("foreground", foreground)
            setProperty("background", background)
            setProperty("cursor", cursor)
            ansi.forEachIndexed { index, color -> setProperty("color$index", color) }
        }
    }

    // Main-thread-only, per-view cache: it must not retain an Activity after destruction.
    private val appliedFonts = WeakHashMap<dev.terminal.view.TerminalView, List<CustomTerminalFont>>()

    fun paddingDp(preferences: SharedPreferences): Int =
        preferences.getInt(KEY_PADDING, DEFAULT_PADDING_DP).coerceIn(PADDING_RANGE)

    fun apply(
        preferences: SharedPreferences,
        terminalView: dev.terminal.view.TerminalView,
        fontSizeSp: Int = preferences.getInt(KEY_FONT_SIZE, DEFAULT_FONT_SIZE_SP),
        colors: PaletteColors = paletteColors(preferences),
        applyPalette: Boolean = true,
    ): Boolean {
        terminalView.setTextSize(
            fontSizeSpToPx(fontSizeSp) { value ->
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, terminalView.resources.displayMetrics)
            },
        )
        val fonts = CustomTerminalFontStore(terminalView.context).migrated(preferences)
        if (appliedFonts[terminalView] != fonts) {
            val loaded = loadFontFamily(fonts, terminalView.context)
            terminalView.setTypefaceFamily(loaded.family)
            // A temporary provider failure must not pin the fallback to this view forever.
            if (loaded.complete) appliedFonts[terminalView] = fonts else appliedFonts.remove(terminalView)
        }
        terminalView.setForceFixedWidth(true)
        terminalView.setNaturalWideGlyphRendering(true)
        if (!applyPalette) return false
        val paletteChanged = terminalView.currentSession?.emulator?.mColors?.setDefaultColors(colors.asProperties()) ?: false
        terminalView.setBackgroundColor(Color.parseColor(colors.background))
        return paletteChanged
    }

    fun fromPaletteList(colors: List<String>): PaletteColors {
        require(colors.size == 19 && colors.all(::isHexColor))
        return PaletteColors(colors[0], colors[1], colors[2], colors.drop(3))
    }

    fun profilePalette(preferences: SharedPreferences, profile: dev.terminal.runtime.session.SessionProfile?): PaletteColors =
        profile?.palette?.let(::fromPaletteList) ?: paletteColors(preferences)

    fun backgroundColor(preferences: SharedPreferences): Int =
        Color.parseColor(paletteColors(preferences).background)

    fun paletteColors(preferences: SharedPreferences): PaletteColors = fromPaletteList(
        dev.terminal.runtime.session.TerminalPalette.resolve({ key, fallback -> preferences.getString(key, fallback).orEmpty() }),
    )

    fun lightPaletteColors(preferences: SharedPreferences): PaletteColors = fromPaletteList(
        dev.terminal.runtime.session.TerminalPalette.resolveLight({ key, fallback -> preferences.getString(key, fallback).orEmpty() }),
    )

    /**
     * Whether [profile]'s sessions use their light palette: only while the app theme is light, and
     * only when the profile (or, when it follows the terminal setting, the global switch) enables it.
     */
    fun usesLightPalette(preferences: SharedPreferences, profile: dev.terminal.runtime.session.SessionProfile?,
        lightTheme: Boolean): Boolean =
        lightTheme && (profile?.useLightPalette ?: preferences.getBoolean(KEY_USE_LIGHT_PALETTE, false))

    /** The palette a session renders with for the current app theme. */
    fun sessionPalette(preferences: SharedPreferences, profile: dev.terminal.runtime.session.SessionProfile?,
        lightTheme: Boolean): PaletteColors =
        if (usesLightPalette(preferences, profile, lightTheme)) profileLightPalette(preferences, profile)
        else profilePalette(preferences, profile)

    fun profileLightPalette(preferences: SharedPreferences, profile: dev.terminal.runtime.session.SessionProfile?): PaletteColors =
        profile?.lightPalette?.let(::fromPaletteList) ?: lightPaletteColors(preferences)

    fun saveCustomLightPalette(preferences: SharedPreferences, colors: PaletteColors) {
        require(colors.toList().all(::isHexColor))
        preferences.edit().apply {
            putString("${KEY_CUSTOM_LIGHT_PREFIX}foreground", colors.foreground.uppercase())
            putString("${KEY_CUSTOM_LIGHT_PREFIX}background", colors.background.uppercase())
            putString("${KEY_CUSTOM_LIGHT_PREFIX}cursor", colors.cursor.uppercase())
            colors.ansi.forEachIndexed { index, color -> putString("${KEY_CUSTOM_LIGHT_PREFIX}color-$index", color.uppercase()) }
            putString(KEY_LIGHT_PALETTE, CUSTOM_PALETTE)
            apply()
        }
    }

    fun saveCustomPalette(preferences: SharedPreferences, colors: PaletteColors) {
        require(isHexColor(colors.foreground) && isHexColor(colors.background) && isHexColor(colors.cursor) && colors.ansi.all(::isHexColor))
        preferences.edit().apply {
            putString(KEY_CUSTOM_FOREGROUND, colors.foreground.uppercase())
            putString(KEY_CUSTOM_BACKGROUND, colors.background.uppercase())
            putString(KEY_CUSTOM_CURSOR, colors.cursor.uppercase())
            colors.ansi.forEachIndexed { index, color -> putString("$KEY_CUSTOM_ANSI_PREFIX$index", color.uppercase()) }
            putString(KEY_PALETTE, CUSTOM_PALETTE)
            apply()
        }
    }

    fun isHexColor(value: String): Boolean = value.matches(Regex("#[0-9a-fA-F]{6}"))

    private const val ANSI_COLOR_COUNT = 16

    internal fun invalidateCustomFonts() {
        appliedFonts.clear()
    }

    /**
     * Use custom fonts in list order according to their actual cmap coverage. The first usable
     * custom face also supplies the terminal cell metrics, and bundled Google Sans Code is the
     * final fallback. Unavailable or malformed documents are skipped.
     */
    internal fun fontFamily(
        preferences: SharedPreferences,
        context: Context,
    ): TerminalFontFamily = loadFontFamily(CustomTerminalFontStore(context).migrated(preferences), context).family

    private data class LoadedFontFamily(val family: TerminalFontFamily, val complete: Boolean)

    private fun loadFontFamily(fonts: List<CustomTerminalFont>, context: Context): LoadedFontFamily {
        val store = CustomTerminalFontStore(context)
        val customFaces = fonts.mapNotNull { font ->
            runCatching {
                val androidFont = store.load(font.uri)
                val ranges = OpenTypeCmap.codePointRanges(androidFont.buffer, androidFont.ttcIndex)
                if (ranges.isEmpty()) return@runCatching null
                val family = FontFamily.Builder(androidFont).build()
                val typeface = Typeface.CustomFallbackBuilder(family)
                    .setSystemFallback("monospace")
                    .build()
                font.style to TerminalFontFamily.FontFace(typeface, ranges)
            }.getOrNull()
        }
        return LoadedFontFamily(
            TerminalFontFamily(
                customFaces.filter { it.first == CustomTerminalFontStyle.REGULAR }.map { it.second },
                customFaces.filter { it.first == CustomTerminalFontStyle.ITALIC }.map { it.second },
                BundledFonts.googleSansCode(context),
            ),
            complete = customFaces.size == fonts.size,
        )
    }

    private const val KEY_FONT_SIZE = "font-size-sp"
}

internal fun fontSizeSpToPx(fontSizeSp: Int, convertToPixels: (Float) -> Float): Int =
    convertToPixels(fontSizeSp.toFloat()).roundToInt().coerceAtLeast(1)
