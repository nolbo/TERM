package dev.terminal.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLanguageTest {
    @Test fun `English tag selects English`() {
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en"))
    }

    @Test fun `Korean tag selects Korean`() {
        assertEquals(AppLanguage.KOREAN, AppLanguage.fromLanguageTag("ko"))
    }

    @Test fun `no app locale or an unsupported one follows the system language`() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag("fr"))
    }

    @Test fun `every choice has its own label`() {
        assertEquals(AppLanguage.entries.size, AppLanguage.entries.map { it.label }.toSet().size)
    }
}
