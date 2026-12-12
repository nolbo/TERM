package dev.terminal.designlab

import org.junit.Assert.assertTrue
import org.junit.Test

class TermPaletteTest {
    private val schemes = mapOf("dark" to TermDarkScheme, "light" to TermLightScheme)

    @Test
    fun textRolesMeetContrast() {
        val failures = schemes.flatMap { (name, scheme) ->
            TextRolePairs.mapNotNull { pair ->
                val ratio = contrast(pair.fg(scheme), pair.bg(scheme))
                println("%-6s %-46s %5.2f".format(name, pair.name, ratio))
                if (ratio < pair.min) "$name ${pair.name} = %.2f < ${pair.min}".format(ratio) else null
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun accentsKeepChromaInBothThemes() {
        schemes.forEach { (name, s) ->
            val roles = mapOf(
                "primary" to s.primary, "primaryContainer" to s.primaryContainer,
                "secondary" to s.secondary, "secondaryContainer" to s.secondaryContainer,
                "tertiary" to s.tertiary, "tertiaryContainer" to s.tertiaryContainer,
                "surface" to s.surface, "surfaceContainerHigh" to s.surfaceContainerHigh,
            )
            roles.forEach { (role, c) -> println("%-6s %-22s chroma %5.1f".format(name, role, chromaOf(c))) }
            // Saturation must not fade in either theme: blue accents and containers stay vivid.
            assertTrue("$name primary", chromaOf(s.primary) >= 45.0)
            assertTrue("$name primaryContainer", chromaOf(s.primaryContainer) >= 33.0)
            assertTrue("$name secondary", chromaOf(s.secondary) >= 38.0)
            assertTrue("$name secondaryContainer", chromaOf(s.secondaryContainer) >= 30.0)
            // Surfaces are tinted, not grey (light near-white is gamut-limited to ~5).
            assertTrue("$name surfaceContainerHigh", chromaOf(s.surfaceContainerHigh) >= 8.0)
        }
    }

    @Test
    fun onColourPairsStayAboveSixToOne() {
        schemes.forEach { (name, s) ->
            listOf(s.onPrimary to s.primary, s.onSecondary to s.secondary, s.onTertiary to s.tertiary, s.onError to s.error,
                s.onPrimaryContainer to s.primaryContainer, s.onSecondaryContainer to s.secondaryContainer,
                s.onTertiaryContainer to s.tertiaryContainer, s.onErrorContainer to s.errorContainer,
            ).forEach { (fg, bg) -> assertTrue("$name ${contrast(fg, bg)}", contrast(fg, bg) >= 6.0) }
        }
    }
}
