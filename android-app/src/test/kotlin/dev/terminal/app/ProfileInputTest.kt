package dev.terminal.app

import dev.terminal.app.ui.matchesListFilter
import dev.terminal.runtime.session.StorageRegistry
import org.junit.Assert.*
import org.junit.Test

class ProfileInputTest {
    private fun words(text: String) = (parseShellWords(text) as ShellWords.Parsed).words

    @Test fun shellWordsSplitOnWhitespaceAndHonourQuotes() {
        assertEquals(emptyList<String>(), words(""))
        assertEquals(emptyList<String>(), words("   \n "))
        assertEquals(listOf("-l"), words("-l"))
        assertEquals(listOf("-l", "-i"), words("  -l\t -i  "))
        assertEquals(listOf("--rcfile", "my rc"), words("--rcfile 'my rc'"))
        assertEquals(listOf("a\"b", "c\\d", "\$HOME", "x y"), words("\"a\\\"b\" \"c\\\\d\" \$HOME x\\ y"))
        assertEquals(listOf("it's"), words("'it'\\''s'"))
        assertEquals(listOf("", ""), words("'' \"\""))
        assertEquals(listOf("ab"), words("a\\\nb"))
        // Backslashes inside double quotes stay unless they escape a special character.
        assertEquals(listOf("a\\nb"), words("\"a\\nb\""))
    }

    @Test fun shellWordsReportUnclosedQuotesAndTrailingBackslash() {
        assertEquals(ShellWords.Invalid(ProfileInputError.UnclosedQuote), parseShellWords("'open"))
        assertEquals(ShellWords.Invalid(ProfileInputError.UnclosedQuote), parseShellWords("\"open"))
        assertEquals(ShellWords.Invalid(ProfileInputError.TrailingBackslash), parseShellWords("-l \\"))
    }

    @Test fun formattedWordsRoundTrip() {
        val samples = listOf(
            emptyList(), listOf("-l"), listOf("-l", "-i"), listOf("a b", "", "it's", "\$HOME", "~/x", "a\"b", "back\\slash",
                "tab\tand\nnewline", "--opt=value", "日本語"))
        samples.forEach { sample -> assertEquals(sample, words(formatShellWords(sample))) }
        assertEquals("-l", formatShellWords(listOf("-l")))
        assertEquals("--rcfile '/my rc'", formatShellWords(listOf("--rcfile", "/my rc")))
        assertEquals("''", formatShellWords(listOf("")))
    }

    @Test fun argumentValidationLimitsCount() {
        assertNull(validateShellArguments("-l"))
        assertNull(validateShellArguments(List(PROFILE_ARGUMENTS_MAX) { "a" }.joinToString(" ")))
        assertEquals(ProfileInputError.TooManyArguments(PROFILE_ARGUMENTS_MAX),
            validateShellArguments(List(PROFILE_ARGUMENTS_MAX + 1) { "a" }.joinToString(" ")))
        assertEquals(ProfileInputError.UnclosedQuote, validateShellArguments("'a"))
    }

    @Test fun environmentValidationReportsLineAndKey() {
        assertNull(validateEnvironmentText(""))
        assertNull(validateEnvironmentText("A=1\n\nB_2=x=y\n"))
        assertEquals(ProfileInputError.EnvironmentLineFormat(2), validateEnvironmentText("A=1\nB"))
        assertEquals(ProfileInputError.EnvironmentLineFormat(1), validateEnvironmentText("=1"))
        assertEquals(ProfileInputError.EnvironmentKeyInvalid("1A"), validateEnvironmentText("1A=x"))
        assertEquals(ProfileInputError.EnvironmentKeyInvalid("A B"), validateEnvironmentText("A B=x"))
        assertEquals(ProfileInputError.EnvironmentKeyReserved("DROID_X"), validateEnvironmentText("DROID_X=1"))
        assertEquals(ProfileInputError.EnvironmentKeyReserved("KITTY_WINDOW_ID"), validateEnvironmentText("KITTY_WINDOW_ID=1"))
        assertEquals(ProfileInputError.EnvironmentKeyDuplicate("A"), validateEnvironmentText("A=1\nA=2"))
        assertEquals(ProfileInputError.TooManyEnvironmentVariables(PROFILE_ENVIRONMENT_MAX),
            validateEnvironmentText((0..PROFILE_ENVIRONMENT_MAX).joinToString("\n") { "V$it=x" }))
        assertEquals(mapOf("A" to "b=c", "EMPTY" to ""), parseProfileEnvironment("A=b=c\nEMPTY=\n"))
    }

    @Test fun nameShellAndDirectoryFollowTheRuntimeRules() {
        assertEquals(ProfileInputError.NameLength, validateProfileName(" "))
        assertEquals(ProfileInputError.NameLength, validateProfileName("x".repeat(129)))
        assertNull(validateProfileName(" " + "x".repeat(128) + " "))
        assertEquals(ProfileInputError.ShellNotAbsolute, validateProfileShell("bash"))
        assertEquals(ProfileInputError.ShellNotAbsolute, validateProfileShell(""))
        assertNull(validateProfileShell("/bin/sh"))
        assertNull(validateWorkingDirectory(""))
        assertNull(validateWorkingDirectory("/home"))
        assertEquals(ProfileInputError.DirectoryNotAbsolute, validateWorkingDirectory("home"))
        assertEquals(ProfileInputError.NulCharacter, validateCommandText("a\u0000b"))
    }

    @Test fun sshFieldsAreValidatedWithSpecificErrors() {
        assertEquals(ProfileInputError.SshHostRequired, validateSshHost(" "))
        assertNull(validateSshHost("", required = false))
        assertEquals(ProfileInputError.SshHostInvalid, validateSshHost("bad host"))
        assertEquals(ProfileInputError.SshHostInvalid, validateSshHost("-oProxyCommand=x"))
        assertNull(validateSshHost("example.com"))
        assertNull(validateSshHost("[::1]"))
        assertNull(validateSshPort(""))
        assertNull(validateSshPort("22"))
        assertEquals(ProfileInputError.SshPortRange, validateSshPort("0"))
        assertEquals(ProfileInputError.SshPortRange, validateSshPort("65536"))
        assertEquals(ProfileInputError.SshPortRange, validateSshPort("ssh"))
        assertNull(validateSshUser(""))
        assertEquals(ProfileInputError.SshUserInvalid, validateSshUser("a b"))
        assertEquals(ProfileInputError.SshUserInvalid, validateSshUser("-l"))
        assertNull(validateSshIdentityPath("~/.ssh/id_ed25519"))
        assertEquals(ProfileInputError.SshOptionsMultiline, validateSshOptions("-v\n-v"))
    }

    @Test fun draftValidationListsProblemsInPageOrder() {
        val valid = ProfileDraftInput(name = "Dev", storageSelected = true, sshEnabled = false,
            shell = "/bin/sh", arguments = "-l", directory = "", startup = "", environment = "TERM=xterm")
        assertEquals(emptyList<Pair<ProfileInputField, ProfileInputError>>(), validateProfileDraft(valid))
        // An empty host only matters while SSH is on: this was the silent Save on device.
        assertEquals(listOf(ProfileInputField.SSH_HOST to ProfileInputError.SshHostRequired),
            validateProfileDraft(valid.copy(sshEnabled = true)))
        assertEquals(emptyList<Pair<ProfileInputField, ProfileInputError>>(),
            validateProfileDraft(valid.copy(sshHost = "", sshDeviceKeyMissing = true)))
        val problems = validateProfileDraft(valid.copy(name = "", storageSelected = false, sshEnabled = true,
            sshHost = "example.com", sshDeviceKeyMissing = true, arguments = "'", environment = "X"))
        assertEquals(listOf(ProfileInputField.NAME, ProfileInputField.STORAGE, ProfileInputField.SSH_KEY,
            ProfileInputField.ARGUMENTS, ProfileInputField.ENVIRONMENT), problems.map { it.first })
    }

    @Test fun launchCommandLimitsAreFlaggedOnTheFieldToShorten() {
        val valid = ProfileDraftInput(name = "Dev", storageSelected = true, sshEnabled = false,
            shell = "/bin/sh", arguments = "-l", directory = "", startup = "", environment = "")
        // SessionCommand rejects '=' in the program name.
        assertEquals(listOf(ProfileInputField.SHELL to ProfileInputError.ShellEquals),
            validateProfileDraft(valid.copy(shell = "/opt/x=y/sh")))
        // 40 arguments of 128 bytes each pass the count limit but not the 4096-byte command limit.
        val longArguments = List(40) { "a".repeat(128) }.joinToString(" ")
        assertEquals(listOf(ProfileInputField.ARGUMENTS to ProfileInputError.CommandTooLarge),
            validateProfileDraft(valid.copy(arguments = longArguments)))
        assertEquals(listOf(ProfileInputField.STARTUP to ProfileInputError.CommandTooLarge),
            validateProfileDraft(valid.copy(startup = "echo " + "b".repeat(5000))))
        assertEquals(ProfileInputField.SSH_REMOTE_COMMAND, launchCommandField(valid.copy(sshEnabled = true,
            sshHost = "example.com", sshRemoteCommand = "c".repeat(5000))))
        assertNull(launchCommandField(valid.copy(arguments = "-l -i")))
    }

    @Test fun defaultEnvironmentNamesUseEnvPrefixReplaceSymbolsAndStayUnique() {
        assertEquals("", defaultEnvironmentName(" "))
        assertEquals("env-Debian", defaultEnvironmentName(" Debian "))
        assertEquals("env-My_dev_box_1_", defaultEnvironmentName("My dev\t box (1)"))
        assertEquals("env-내_프로필_24.04-a_b", defaultEnvironmentName("내 프로필/24.04-a_b"))
        assertEquals("env-x_y", defaultEnvironmentName("x\uD83D\uDE00 y"))
        assertEquals("env-Debian_3", defaultEnvironmentName("Debian", listOf("env-Debian", "env-Debian_2")))
        val long = defaultEnvironmentName("a".repeat(200), listOf("env-" + "a".repeat(116)))
        assertEquals(StorageRegistry.MAX_NAME_LENGTH, long.length)
        assertTrue(long.endsWith("a_2"))
    }

    @Test fun listFilterMatchesEveryTermIgnoringCase() {
        assertTrue(matchesListFilter("", "anything"))
        assertTrue(matchesListFilter("  ", null))
        assertTrue(matchesListFilter("deb", "Debian", null))
        assertTrue(matchesListFilter("ssh example", "Server", "SSH", "user@example.com"))
        assertFalse(matchesListFilter("ssh other", "Server", "SSH", "user@example.com"))
        assertTrue(matchesListFilter("코드", "코드 블록", "code blocks"))
        assertFalse(matchesListFilter("x", null))
    }
}
