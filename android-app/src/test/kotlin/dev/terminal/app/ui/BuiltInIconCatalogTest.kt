package dev.terminal.app.ui

import dev.terminal.runtime.icon.BuiltInIcon
import dev.terminal.runtime.session.SessionProfileIcon
import dev.terminal.runtime.workspace.WorkspaceIcon
import org.junit.Assert.*
import org.junit.Test

class BuiltInIconCatalogTest {
    @Test fun everyRuntimeIdentityIsShownExactlyOnceInTheCatalog() {
        val shown = BuiltInIconCatalog.categories.flatMap { it.ids }
        assertEquals("No duplicate choices", shown.size, shown.toSet().size)
        assertEquals(BuiltInIcon.ids.toSet(), shown.toSet())
        assertEquals(BuiltInIcon.ids.size, BuiltInIcon.ids.toSet().size)
    }

    @Test fun originalChoicesKeepTheirOrderAndNewSymbolsAreAccepted() {
        val original = listOf("auto", "team_dashboard", "terminal", "folder_shared", "layers", "deployed_code",
            "lan", "memory", "keyboard", "settings", "search", "download", "check",
            "native", "rootless", "debian", "ubuntu", "arch", "avf",
            "cloud", "code", "rocket_launch", "science", "palette", "construction", "folder",
            "sports_esports", "menu_book", "pets", "public", "star", "bolt", "lightbulb")
        assertEquals(original, BuiltInIcon.ids.take(original.size))
        assertEquals(original, BuiltInIconCatalog.categories.first().ids)
        assertTrue(BuiltInIconCatalog.symbols.size >= 150)
        BuiltInIconCatalog.symbols.keys.forEach { id ->
            assertTrue(id, id !in original)
            WorkspaceIcon.validate(id)
            SessionProfileIcon.validate(id)
        }
    }
}
