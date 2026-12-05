package dev.terminal.runtime.session

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * App-private copies of SSH private keys picked from device storage. Keys are named by the
 * SHA-256 of their normalized text, readable only by the app UID, and never copied into
 * launch snapshots, backups or diagnostics. Sessions receive the content per launch through
 * [SshConnection.IDENTITY_ENV], because Userspace Linux and AVF cannot see app storage.
 */
class SshKeyStore(private val root: File) {
    /** Validates and stores [bytes]; returns the key ID. Identical keys share one copy. */
    fun import(bytes: ByteArray): String {
        val text = normalize(bytes)
        val id = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val target = file(id)
        if (target.isFile && target.readText() == text) { target.setLastModified(System.currentTimeMillis()); return id }
        check(root.isDirectory || root.mkdirs()) { "Cannot create SSH key storage" }
        root.setReadable(false, false); root.setWritable(false, false); root.setExecutable(false, false)
        root.setReadable(true, true); root.setWritable(true, true); root.setExecutable(true, true)
        val temporary = File.createTempFile("import", ".tmp", root)
        try {
            ownerOnly(temporary)
            temporary.writeText(text)
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            ownerOnly(target)
        } finally {
            temporary.delete()
        }
        return id
    }

    /** Key text for a launch, or null when the copy was removed. */
    fun read(id: String): String? = if (isKeyId(id)) file(id).takeIf(File::isFile)?.readText() else null

    fun contains(id: String): Boolean = isKeyId(id) && file(id).isFile

    /**
     * Deletes stored keys whose ID is not in [referenced]; returns the deleted IDs. Files written
     * at or after [keepModifiedAfter] (epoch ms) survive so an unsaved editor draft keeps its import.
     */
    fun retainOnly(referenced: Set<String>, keepModifiedAfter: Long = Long.MAX_VALUE): List<String> =
        root.listFiles().orEmpty().filter { it.lastModified() < keepModifiedAfter }.mapNotNull { stored ->
            val id = stored.name.removeSuffix(SUFFIX)
            when {
                stored.name.endsWith(".tmp") -> { stored.delete(); null }
                stored.name.endsWith(SUFFIX) && isKeyId(id) && id !in referenced -> id.takeIf { stored.delete() }
                else -> null
            }
        }

    private fun file(id: String) = File(root, id + SUFFIX)

    private fun ownerOnly(file: File) {
        file.setReadable(false, false); file.setWritable(false, false); file.setExecutable(false, false)
        file.setReadable(true, true); file.setWritable(true, true)
    }

    companion object {
        /** Fits the 4096-byte per-variable session environment limit; RSA-4096 OpenSSH keys are ~3.4 KB. */
        const val MAX_BYTES = 4096
        private const val SUFFIX = ".key"
        private const val DIRECTORY = "ssh-keys"

        /** The single app-private store; the UI process and runtime service share the app UID. */
        fun inFilesDir(filesDir: File) = SshKeyStore(File(filesDir, DIRECTORY))
        private val ID = Regex("[0-9a-f]{64}")

        fun isKeyId(value: String) = ID.matches(value)

        /** Accepts PEM/OpenSSH private keys; rejects public keys, binaries and oversized files. */
        fun normalize(bytes: ByteArray): String {
            require(bytes.size <= MAX_BYTES) { "SSH key file must be at most $MAX_BYTES bytes" }
            val text = String(bytes, Charsets.UTF_8).replace("\r\n", "\n").trim()
            require(text.toByteArray().size <= MAX_BYTES && text.none { it.isISOControl() && it != '\n' }) {
                "SSH key file must be a text private key"
            }
            val lines = text.lines()
            require(lines.first().matches(Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")) &&
                lines.last().matches(Regex("-----END [A-Z0-9 ]*PRIVATE KEY-----"))) { "Not an SSH private key file" }
            return text
        }
    }
}
