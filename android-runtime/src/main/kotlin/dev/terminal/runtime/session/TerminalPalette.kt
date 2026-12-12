package dev.terminal.runtime.session

import java.util.Properties

/** Terminal protocol color defaults shared by the PTY owner and its renderers. */
object TerminalPalette {
    private val ansi = listOf(
        "#000000", "#CD0000", "#00CD00", "#CDCD00", "#6495ED", "#CD00CD", "#00CDCD", "#E5E5E5",
        "#7F7F7F", "#FF0000", "#00FF00", "#FFFF00", "#5C5CFF", "#FF00FF", "#00FFFF", "#FFFFFF",
    )
    fun resolve(read: (String, String) -> String, profile: List<String>? = null): List<String> {
        if (profile != null) return profile
        val selected = read("palette", "DROID_DARK")
        val base = when (selected) {
            "SOLARIZED_DARK" -> listOf("#839496", "#002B36", "#93A1A1")
            "AMOLED" -> listOf("#E6E6E6", "#000000", "#FFFFFF")
            else -> listOf("#F1F3F5", "#000000", "#FFFFFF")
        } + ansi
        if (selected != "CUSTOM") return base
        val keys = listOf("foreground", "background", "cursor") + (0..15).map { "color-$it" }
        return base.mapIndexed { index, fallback ->
            read("custom-palette-${keys[index]}", fallback).takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) } ?: fallback
        }
    }
    /**
     * ANSI colors tuned for light canvases: standard colors stay readable on a near-white
     * background, and "white" entries are mid greys instead of disappearing into the canvas.
     */
    private val lightAnsi = listOf(
        "#1F2328", "#C4262E", "#1A7F37", "#8A6100", "#0B5CD5", "#8E3FC2", "#0F7A8A", "#6E7781",
        "#57606A", "#E0393E", "#22863A", "#9A6B00", "#2F6FEB", "#A452D6", "#1B8A9A", "#8C959F",
    )
    private val solarizedLightAnsi = listOf(
        "#073642", "#DC322F", "#859900", "#B58900", "#268BD2", "#D33682", "#2AA198", "#93A1A1",
        "#002B36", "#CB4B16", "#586E75", "#657B83", "#839496", "#6C71C4", "#93A1A1", "#FDF6E3",
    )

    /**
     * The palette used while the app shows its light theme and light palettes are enabled
     * (globally or for the profile). [profile] is a profile's own light palette.
     */
    fun resolveLight(read: (String, String) -> String, profile: List<String>? = null): List<String> {
        if (profile != null) return profile
        val selected = read("light-palette", "TERM_LIGHT")
        val base = when (selected) {
            "SOLARIZED_LIGHT" -> listOf("#657B83", "#FDF6E3", "#586E75") + solarizedLightAnsi
            else -> listOf("#1F2328", "#FFFFFF", "#1F2328") + lightAnsi
        }
        if (selected != "CUSTOM") return base
        val keys = listOf("foreground", "background", "cursor") + (0..15).map { "color-$it" }
        return base.mapIndexed { index, fallback ->
            read("custom-light-palette-${keys[index]}", fallback).takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) } ?: fallback
        }
    }
    fun asProperties(colors: List<String>) = Properties().apply {
        require(colors.size == 19)
        listOf("foreground", "background", "cursor").forEachIndexed { index, key -> setProperty(key, colors[index]) }
        colors.drop(3).forEachIndexed { index, color -> setProperty("color$index", color) }
    }
}
