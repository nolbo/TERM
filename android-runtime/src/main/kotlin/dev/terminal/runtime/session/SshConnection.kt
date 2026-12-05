package dev.terminal.runtime.session

import org.json.JSONObject

/**
 * Optional SSH destination of a profile. It is independent of the execution environment:
 * the session still starts in that environment and uses its `ssh` client. No password is
 * stored. The private key is either [identityFile], a path inside the environment, or
 * [identityKey], a key imported from device storage into app-private [SshKeyStore]. The
 * launch snapshot holds only the imported key's ID; its content is supplied per launch.
 */
data class SshConnection(
    val host: String,
    val port: Int? = null,
    val user: String = "",
    val identityFile: String = "",
    /** Additional ssh command-line arguments, interpreted with POSIX shell word syntax. */
    val options: String = "",
    /** Runs in the session shell before connecting; a non-zero status cancels the connection. */
    val localCommand: String = "",
    /** Runs on the server after connecting, then the remote login shell continues. */
    val remoteCommand: String = "",
    /** SHA-256 ID of an imported key in [SshKeyStore]; exclusive with [identityFile]. */
    val identityKey: String = "",
    /** File name shown for [identityKey]. */
    val identityKeyName: String = "",
) {
    init {
        val address = hostAddress
        require(address.isNotEmpty() && address.length <= 253 && !address.startsWith('-') &&
            address.all { it.isLetterOrDigit() || it in ".-_:%" }) { "SSH host must be a host name or IP address" }
        require(port == null || port in 1..65535) { "SSH port must be between 1 and 65535" }
        require(user.length <= 128 && user.none { it.isISOControl() || it.isWhitespace() } && !user.startsWith('-')) {
            "Invalid SSH user name"
        }
        require(identityFile.length <= 4096 && identityFile.none(Char::isISOControl)) { "Invalid SSH key path" }
        require(identityKey.isEmpty() || SshKeyStore.isKeyId(identityKey)) { "Invalid imported SSH key" }
        require(identityKey.isEmpty() || identityFile.isBlank()) { "Choose either an imported SSH key or a key path" }
        require(identityKeyName.length <= 128 && identityKeyName.none(Char::isISOControl)) { "Invalid SSH key name" }
        require(options.none { it.isISOControl() && it != '\t' }) { "SSH options must be a single line" }
        require('\u0000' !in localCommand && '\u0000' !in remoteCommand) { "NUL is not allowed" }
    }

    /** Host without IPv6 literal brackets, as ssh expects it in a separate argument. */
    val hostAddress: String get() = host.trim().removeSurrounding("[", "]")

    /** Short user-visible destination, e.g. `user@example.com:2222`. */
    val destination: String get() {
        val address = if (':' in hostAddress && port != null) "[$hostAddress]" else hostAddress
        return (if (user.isEmpty()) "" else "$user@") + address + (port?.let { ":$it" } ?: "")
    }

    /**
     * POSIX shell fragment that runs [localCommand] and then ssh. With a path key the shell is
     * replaced by ssh. An imported key arrives in [IDENTITY_ENV]; it is written to an owner-only
     * temporary file, removed from the environment, and the file is deleted when the shell exits.
     */
    fun script(): String = buildString {
        if (identityKey.isNotEmpty()) {
            append("[ -n \"\${$IDENTITY_ENV:-}\" ] || { echo 'Imported SSH key is unavailable' >&2; exit 1; }\n")
            append("__term_ssh_key=\$(mktemp -d \"\${TMPDIR:-/tmp}/term-ssh.XXXXXX\") || exit 1\n")
            append("trap 'rm -rf \"\$__term_ssh_key\"' EXIT\n")
            append("trap 'exit 129' HUP; trap 'exit 130' INT; trap 'exit 143' TERM\n")
            append("(umask 077 && printf '%s\\n' \"\$$IDENTITY_ENV\" > \"\$__term_ssh_key/id\") || exit 1\n")
            append("unset $IDENTITY_ENV\n")
        }
        if (localCommand.isNotBlank()) {
            append("{\n").append(localCommand).append("\n} || { status=\$?; ")
            append("printf 'SSH pre-connect command failed (exit %s)\\n' \"\$status\" >&2; exit \"\$status\"; }\n")
        }
        // The cleanup trap needs the shell to outlive ssh, so only a path key may exec.
        append(if (identityKey.isEmpty()) "exec ssh" else "ssh")
        if (remoteCommand.isNotBlank()) append(" -t")
        port?.let { append(" -p ").append(it) }
        if (user.isNotEmpty()) append(" -l ").append(quote(user))
        if (identityKey.isNotEmpty()) append(" -i \"\$__term_ssh_key/id\"")
        else if (identityFile.isNotBlank()) append(" -i ").append(shellPath(identityFile.trim()))
        if (options.isNotBlank()) append(' ').append(options.trim())
        append(' ').append(quote(hostAddress))
        if (remoteCommand.isNotBlank()) append(' ').append(quote(remoteCommand + "\nexec \$SHELL -l"))
        if (identityKey.isNotEmpty()) append("\nexit \$?")
    }

    fun toJson(): JSONObject = JSONObject().put("host", host).put("user", user).put("identityFile", identityFile)
        .put("identityKey", identityKey).put("identityKeyName", identityKeyName)
        .put("options", options).put("localCommand", localCommand).put("remoteCommand", remoteCommand)
        .apply { port?.let { put("port", it) } }

    companion object {
        /** Runtime-only variable carrying an imported key; never part of the stored launch snapshot. */
        const val IDENTITY_ENV = "TERM_SSH_IDENTITY"

        fun fromJson(json: JSONObject) = SshConnection(json.getString("host"),
            if (json.has("port") && !json.isNull("port")) json.getInt("port") else null,
            json.optString("user"), json.optString("identityFile"), json.optString("options"),
            json.optString("localCommand"), json.optString("remoteCommand"),
            json.optString("identityKey"), json.optString("identityKeyName"))

        /** Single-quotes [value] for a POSIX shell. */
        fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        /** ssh expands `~` from the passwd database, which is wrong on Android; use the session's HOME. */
        private fun shellPath(path: String): String = when {
            path == "~" -> "\"\$HOME\""
            path.startsWith("~/") -> "\"\$HOME\"" + quote(path.substring(1))
            else -> quote(path)
        }
    }
}
