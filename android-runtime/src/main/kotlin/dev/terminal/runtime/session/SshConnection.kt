package dev.terminal.runtime.session

import org.json.JSONObject

/**
 * Optional SSH destination of a profile. It is independent of the execution environment:
 * the session still starts in that environment and uses its `ssh` client. No password or
 * key material is stored; [identityFile] is a path inside the environment.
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

    /** POSIX shell fragment that runs [localCommand] and then replaces the shell with ssh. */
    fun script(): String = buildString {
        if (localCommand.isNotBlank()) {
            append("{\n").append(localCommand).append("\n} || { status=\$?; ")
            append("printf 'SSH pre-connect command failed (exit %s)\\n' \"\$status\" >&2; exit \"\$status\"; }\n")
        }
        append("exec ssh")
        if (remoteCommand.isNotBlank()) append(" -t")
        port?.let { append(" -p ").append(it) }
        if (user.isNotEmpty()) append(" -l ").append(quote(user))
        if (identityFile.isNotBlank()) append(" -i ").append(shellPath(identityFile.trim()))
        if (options.isNotBlank()) append(' ').append(options.trim())
        append(' ').append(quote(hostAddress))
        if (remoteCommand.isNotBlank()) append(' ').append(quote(remoteCommand + "\nexec \$SHELL -l"))
    }

    fun toJson(): JSONObject = JSONObject().put("host", host).put("user", user).put("identityFile", identityFile)
        .put("options", options).put("localCommand", localCommand).put("remoteCommand", remoteCommand)
        .apply { port?.let { put("port", it) } }

    companion object {
        fun fromJson(json: JSONObject) = SshConnection(json.getString("host"),
            if (json.has("port") && !json.isNull("port")) json.getInt("port") else null,
            json.optString("user"), json.optString("identityFile"), json.optString("options"),
            json.optString("localCommand"), json.optString("remoteCommand"))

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
