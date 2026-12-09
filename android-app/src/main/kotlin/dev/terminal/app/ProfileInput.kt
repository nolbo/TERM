package dev.terminal.app

import android.content.Context
import dev.terminal.runtime.session.SessionLaunchSpec
import dev.terminal.runtime.session.SshConnection
import dev.terminal.runtime.session.StorageRegistry

/** Profile editor fields that can be invalid, in page order. */
internal enum class ProfileInputField {
    NAME, STORAGE, SSH_HOST, SSH_PORT, SSH_USER, SSH_KEY, SSH_IDENTITY, SSH_OPTIONS,
    SSH_LOCAL_COMMAND, SSH_REMOTE_COMMAND, SHELL, ARGUMENTS, DIRECTORY, STARTUP, ENVIRONMENT,
}

/** Why a profile draft value is rejected; [profileInputMessage] turns it into localized text. */
internal sealed interface ProfileInputError {
    data object NameLength : ProfileInputError
    data object StorageMissing : ProfileInputError
    data object ShellNotAbsolute : ProfileInputError
    data object ShellEquals : ProfileInputError
    data object CommandTooLarge : ProfileInputError
    data object DirectoryNotAbsolute : ProfileInputError
    data object NulCharacter : ProfileInputError
    data object UnclosedQuote : ProfileInputError
    data object TrailingBackslash : ProfileInputError
    data class TooManyArguments(val limit: Int) : ProfileInputError
    data class EnvironmentLineFormat(val line: Int) : ProfileInputError
    data class EnvironmentKeyInvalid(val key: String) : ProfileInputError
    data class EnvironmentKeyReserved(val key: String) : ProfileInputError
    data class EnvironmentKeyDuplicate(val key: String) : ProfileInputError
    data class TooManyEnvironmentVariables(val limit: Int) : ProfileInputError
    data object SshHostRequired : ProfileInputError
    data object SshHostInvalid : ProfileInputError
    data object SshPortRange : ProfileInputError
    data object SshUserInvalid : ProfileInputError
    data object SshKeyMissing : ProfileInputError
    data object SshKeyPathInvalid : ProfileInputError
    data object SshOptionsMultiline : ProfileInputError
}

internal const val PROFILE_NAME_MAX_LENGTH = 128
/** The launch command is the shell plus up to four wrapper arguments plus these, within 64 arguments. */
internal const val PROFILE_ARGUMENTS_MAX = 59
internal const val PROFILE_ENVIRONMENT_MAX = 64
private val ENVIRONMENT_KEY = Regex("[A-Za-z_][A-Za-z0-9_]*")

internal fun validateProfileName(value: String): ProfileInputError? =
    if (value.isBlank() || value.trim().length > PROFILE_NAME_MAX_LENGTH) ProfileInputError.NameLength else null

internal fun validateProfileShell(value: String): ProfileInputError? = when {
    !value.startsWith('/') -> ProfileInputError.ShellNotAbsolute
    '\u0000' in value -> ProfileInputError.NulCharacter
    // The session command encoding rejects '=' in the program name.
    '=' in value -> ProfileInputError.ShellEquals
    else -> null
}

internal fun validateWorkingDirectory(value: String): ProfileInputError? = when {
    value.isNotEmpty() && !value.startsWith('/') -> ProfileInputError.DirectoryNotAbsolute
    '\u0000' in value -> ProfileInputError.NulCharacter
    else -> null
}

internal fun validateCommandText(value: String): ProfileInputError? =
    if ('\u0000' in value) ProfileInputError.NulCharacter else null

/** Result of [parseShellWords]: the words, or why the text cannot be split. */
internal sealed interface ShellWords {
    data class Parsed(val words: List<String>) : ShellWords
    data class Invalid(val error: ProfileInputError) : ShellWords
}

/**
 * Splits shell-style text into literal words: whitespace separates words, `'...'` is literal,
 * `"..."` honours `\"`, `\\`, `\$` and `` \` `` escapes, and a backslash outside quotes escapes the
 * next character. Nothing is expanded. `''` or `""` gives an empty argument.
 */
internal fun parseShellWords(text: String): ShellWords {
    val words = mutableListOf<String>()
    val current = StringBuilder()
    var inWord = false
    var index = 0
    while (index < text.length) {
        val char = text[index]
        when {
            char == '\'' -> {
                val end = text.indexOf('\'', index + 1)
                if (end < 0) return ShellWords.Invalid(ProfileInputError.UnclosedQuote)
                current.append(text, index + 1, end)
                inWord = true
                index = end
            }
            char == '"' -> {
                var cursor = index + 1
                var closed = false
                while (cursor < text.length) {
                    val inner = text[cursor]
                    if (inner == '"') { closed = true; break }
                    if (inner == '\\' && cursor + 1 < text.length && text[cursor + 1] in "\"\\$`") {
                        current.append(text[cursor + 1])
                        cursor += 2
                        continue
                    }
                    current.append(inner)
                    cursor++
                }
                if (!closed) return ShellWords.Invalid(ProfileInputError.UnclosedQuote)
                inWord = true
                index = cursor
            }
            char == '\\' -> {
                if (index + 1 >= text.length) return ShellWords.Invalid(ProfileInputError.TrailingBackslash)
                val next = text[index + 1]
                // A backslash-newline is a line continuation, as in a shell.
                if (next != '\n') { current.append(next); inWord = true }
                index++
            }
            char.isWhitespace() -> if (inWord) {
                words += current.toString()
                current.clear()
                inWord = false
            }
            else -> { current.append(char); inWord = true }
        }
        index++
    }
    if (inWord) words += current.toString()
    return ShellWords.Parsed(words)
}

private val PLAIN_WORD = Regex("[A-Za-z0-9_@%+=:,./~^-]+")

/** Formats [words] so that [parseShellWords] returns them unchanged; plain words stay unquoted. */
internal fun formatShellWords(words: List<String>): String = words.joinToString(" ") { word ->
    when {
        word.isEmpty() -> "''"
        // A leading ~ is literal here, but quoting keeps it from looking like a home path.
        PLAIN_WORD.matches(word) && !word.startsWith('~') -> word
        else -> "'" + word.replace("'", "'\\''") + "'"
    }
}

internal fun validateShellArguments(text: String): ProfileInputError? = when (val parsed = parseShellWords(text)) {
    is ShellWords.Invalid -> parsed.error
    is ShellWords.Parsed -> when {
        parsed.words.size > PROFILE_ARGUMENTS_MAX -> ProfileInputError.TooManyArguments(PROFILE_ARGUMENTS_MAX)
        parsed.words.any { '\u0000' in it } -> ProfileInputError.NulCharacter
        else -> null
    }
}

/** Parses validated argument text; throws [IllegalArgumentException] for invalid text. */
internal fun parseProfileArguments(text: String): List<String> = when (val parsed = parseShellWords(text)) {
    is ShellWords.Parsed -> parsed.words
    is ShellWords.Invalid -> throw IllegalArgumentException("Invalid shell arguments")
}

/** Result of [parseEnvironmentText]: the variables, or the first problem in line order. */
internal sealed interface EnvironmentEntries {
    data class Parsed(val values: Map<String, String>) : EnvironmentEntries
    data class Invalid(val error: ProfileInputError) : EnvironmentEntries
}

/** `KEY=value` per line; blank lines are ignored and the value may contain `=`. Mirrors the runtime rules. */
internal fun parseEnvironmentText(text: String): EnvironmentEntries {
    val values = LinkedHashMap<String, String>()
    text.lines().forEachIndexed { index, line ->
        if (line.isBlank()) return@forEachIndexed
        val separator = line.indexOf('=')
        if (separator <= 0) return EnvironmentEntries.Invalid(ProfileInputError.EnvironmentLineFormat(index + 1))
        val key = line.substring(0, separator)
        val value = line.substring(separator + 1)
        val error = when {
            !ENVIRONMENT_KEY.matches(key) -> ProfileInputError.EnvironmentKeyInvalid(key.trim())
            key.startsWith("DROID_") || key.startsWith("TERMINAL_USB_") || key == "KITTY_WINDOW_ID" ->
                ProfileInputError.EnvironmentKeyReserved(key)
            key in values -> ProfileInputError.EnvironmentKeyDuplicate(key)
            '\u0000' in value -> ProfileInputError.NulCharacter
            else -> null
        }
        if (error != null) return EnvironmentEntries.Invalid(error)
        values[key] = value
    }
    if (values.size > PROFILE_ENVIRONMENT_MAX) return EnvironmentEntries.Invalid(ProfileInputError.TooManyEnvironmentVariables(PROFILE_ENVIRONMENT_MAX))
    return EnvironmentEntries.Parsed(values)
}

internal fun validateEnvironmentText(text: String): ProfileInputError? =
    (parseEnvironmentText(text) as? EnvironmentEntries.Invalid)?.error

/** Parses validated environment text; throws [IllegalArgumentException] for invalid text. */
internal fun parseProfileEnvironment(text: String): Map<String, String> = when (val parsed = parseEnvironmentText(text)) {
    is EnvironmentEntries.Parsed -> parsed.values
    is EnvironmentEntries.Invalid -> throw IllegalArgumentException("Invalid environment variables")
}

/** The SSH rules come from the runtime's [SshConnection] so the editor and the launch agree. */
internal fun validateSshHost(value: String, required: Boolean = true): ProfileInputError? = when {
    value.isBlank() -> if (required) ProfileInputError.SshHostRequired else null
    runCatching { SshConnection(value.trim()) }.isFailure -> ProfileInputError.SshHostInvalid
    else -> null
}

internal fun validateSshPort(value: String): ProfileInputError? =
    if (value.isBlank() || value.trim().toIntOrNull() in 1..65535) null else ProfileInputError.SshPortRange

internal fun validateSshUser(value: String): ProfileInputError? =
    if (runCatching { SshConnection("localhost", user = value.trim()) }.isSuccess) null else ProfileInputError.SshUserInvalid

internal fun validateSshIdentityPath(value: String): ProfileInputError? =
    if (runCatching { SshConnection("localhost", identityFile = value.trim()) }.isSuccess) null else ProfileInputError.SshKeyPathInvalid

internal fun validateSshOptions(value: String): ProfileInputError? =
    if (runCatching { SshConnection("localhost", options = value.trim()) }.isSuccess) null else ProfileInputError.SshOptionsMultiline

internal fun sshHostValid(value: String): Boolean = validateSshHost(value) == null
internal fun sshPortValid(value: String): Boolean = validateSshPort(value) == null

/** Everything the Save pre-check needs from the editor draft. */
internal data class ProfileDraftInput(
    val name: String,
    val storageSelected: Boolean,
    val sshEnabled: Boolean,
    val sshHost: String = "",
    val sshPort: String = "",
    val sshUser: String = "",
    val sshDeviceKeyMissing: Boolean = false,
    /** The in-environment key path, or null when another key source is selected. */
    val sshIdentityPath: String? = null,
    /** The imported key's ID when that key source is selected; the launch script then copies the key. */
    val sshIdentityKey: String = "",
    val sshOptions: String = "",
    val sshLocalCommand: String = "",
    val sshRemoteCommand: String = "",
    val shell: String,
    val arguments: String,
    val directory: String,
    val startup: String,
    val environment: String,
)

/** Every invalid field of [draft] in page order; empty when the draft can be saved. */
internal fun validateProfileDraft(draft: ProfileDraftInput): List<Pair<ProfileInputField, ProfileInputError>> = buildList {
    fun check(field: ProfileInputField, error: ProfileInputError?) { if (error != null) add(field to error) }
    check(ProfileInputField.NAME, validateProfileName(draft.name))
    check(ProfileInputField.STORAGE, if (draft.storageSelected) null else ProfileInputError.StorageMissing)
    if (draft.sshEnabled) {
        check(ProfileInputField.SSH_HOST, validateSshHost(draft.sshHost))
        check(ProfileInputField.SSH_PORT, validateSshPort(draft.sshPort))
        check(ProfileInputField.SSH_USER, validateSshUser(draft.sshUser))
        check(ProfileInputField.SSH_KEY, if (draft.sshDeviceKeyMissing) ProfileInputError.SshKeyMissing else null)
        draft.sshIdentityPath?.let { check(ProfileInputField.SSH_IDENTITY, validateSshIdentityPath(it)) }
        check(ProfileInputField.SSH_OPTIONS, validateSshOptions(draft.sshOptions))
        check(ProfileInputField.SSH_LOCAL_COMMAND, validateCommandText(draft.sshLocalCommand))
        check(ProfileInputField.SSH_REMOTE_COMMAND, validateCommandText(draft.sshRemoteCommand))
    }
    check(ProfileInputField.SHELL, validateProfileShell(draft.shell))
    check(ProfileInputField.ARGUMENTS, validateShellArguments(draft.arguments))
    check(ProfileInputField.DIRECTORY, validateWorkingDirectory(draft.directory))
    check(ProfileInputField.STARTUP, validateCommandText(draft.startup))
    check(ProfileInputField.ENVIRONMENT, validateEnvironmentText(draft.environment))
    // The combined launch command only once every part of it is valid on its own.
    if (isEmpty()) launchCommandField(draft)?.let { add(it to ProfileInputError.CommandTooLarge) }
}

/**
 * The field to shorten when the launch command built from [draft] exceeds the session command
 * limits (see [SessionLaunchSpec.validateCommand]), or null when it fits.
 */
internal fun launchCommandField(draft: ProfileDraftInput): ProfileInputField? {
    val ssh = if (!draft.sshEnabled) null else runCatching {
        SshConnection(draft.sshHost.trim(), draft.sshPort.trim().takeIf(String::isNotEmpty)?.toInt(),
            draft.sshUser.trim(), draft.sshIdentityPath?.trim().orEmpty(), draft.sshOptions.trim(),
            draft.sshLocalCommand, draft.sshRemoteCommand,
            identityKey = draft.sshIdentityKey)
    }.getOrElse { return null }
    val arguments = (parseShellWords(draft.arguments) as? ShellWords.Parsed)?.words ?: return null
    val fits = runCatching { SessionLaunchSpec.validateCommand(draft.shell, arguments, draft.startup, ssh) }.isSuccess
    if (fits) return null
    fun size(text: String) = text.toByteArray().size
    return when {
        ssh != null -> listOf(ProfileInputField.STARTUP to draft.startup,
            ProfileInputField.SSH_LOCAL_COMMAND to draft.sshLocalCommand,
            ProfileInputField.SSH_REMOTE_COMMAND to draft.sshRemoteCommand).maxBy { size(it.second) }.first
        draft.startup.isBlank() || size(draft.arguments) >= size(draft.startup) -> ProfileInputField.ARGUMENTS
        else -> ProfileInputField.STARTUP
    }
}

/** Localized text for [error]. */
internal fun Context.profileInputMessage(error: ProfileInputError): String = when (error) {
    ProfileInputError.NameLength -> getString(R.string.profile_error_name_length)
    ProfileInputError.StorageMissing -> getString(R.string.profile_error_storage_missing)
    ProfileInputError.ShellNotAbsolute -> getString(R.string.profile_error_shell_absolute)
    ProfileInputError.ShellEquals -> getString(R.string.profile_error_shell_equals)
    ProfileInputError.CommandTooLarge -> getString(R.string.profile_error_command_too_large)
    ProfileInputError.DirectoryNotAbsolute -> getString(R.string.profile_error_directory_absolute)
    ProfileInputError.NulCharacter -> getString(R.string.profile_error_nul)
    ProfileInputError.UnclosedQuote -> getString(R.string.profile_error_arguments_quote)
    ProfileInputError.TrailingBackslash -> getString(R.string.profile_error_arguments_backslash)
    is ProfileInputError.TooManyArguments ->
        resources.getQuantityString(R.plurals.profile_error_arguments_too_many, error.limit, error.limit)
    is ProfileInputError.EnvironmentLineFormat -> getString(R.string.profile_error_environment_format, error.line)
    is ProfileInputError.EnvironmentKeyInvalid -> getString(R.string.profile_error_environment_key, error.key)
    is ProfileInputError.EnvironmentKeyReserved -> getString(R.string.profile_error_environment_reserved, error.key)
    is ProfileInputError.EnvironmentKeyDuplicate -> getString(R.string.profile_error_environment_duplicate, error.key)
    is ProfileInputError.TooManyEnvironmentVariables ->
        resources.getQuantityString(R.plurals.profile_error_environment_too_many, error.limit, error.limit)
    ProfileInputError.SshHostRequired -> getString(R.string.profile_error_ssh_host_required)
    ProfileInputError.SshHostInvalid -> getString(R.string.profile_error_ssh_host_invalid)
    ProfileInputError.SshPortRange -> getString(R.string.profile_error_ssh_port)
    ProfileInputError.SshUserInvalid -> getString(R.string.profile_error_ssh_user)
    ProfileInputError.SshKeyMissing -> getString(R.string.profile_ssh_key_required)
    ProfileInputError.SshKeyPathInvalid -> getString(R.string.profile_error_ssh_key_path)
    ProfileInputError.SshOptionsMultiline -> getString(R.string.profile_error_ssh_options)
}

/**
 * Default name of a profile's new Environment: `env-{profile name}`. Characters other than
 * letters, digits, `-`, `_` and `.` (whitespace, parentheses and other symbols) become `_`; a run of
 * consecutive such characters becomes a single `_`.
 * A taken name gets `_2`, `_3`, ... within the storage name limit. Blank when [profileName] is blank.
 */
internal fun defaultEnvironmentName(profileName: String, existingNames: Collection<String> = emptyList()): String {
    val trimmed = profileName.trim()
    if (trimmed.isEmpty()) return ""
    val sanitized = buildString {
        var replacing = false
        trimmed.codePoints().forEach {
            val kept = Character.isLetterOrDigit(it) || it == '-'.code || it == '_'.code || it == '.'.code
            if (kept) appendCodePoint(it) else if (!replacing) append('_')
            replacing = !kept
        }
    }
    fun bounded(value: String, limit: Int): String =
        if (value.length <= limit) value else value.take(limit).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
    val base = bounded("env-$sanitized", StorageRegistry.MAX_NAME_LENGTH)
    val occupied = existingNames.toHashSet()
    var candidate = base
    var number = 2
    while (candidate in occupied) {
        val suffix = "_${number++}"
        candidate = bounded(base, StorageRegistry.MAX_NAME_LENGTH - suffix.length) + suffix
    }
    return candidate
}
