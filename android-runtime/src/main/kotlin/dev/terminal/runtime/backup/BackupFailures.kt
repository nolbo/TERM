package dev.terminal.runtime.backup

import java.io.EOFException
import java.io.IOException
import java.util.zip.ZipException

/**
 * Stable codes stored with a failed backup record ([errorCode]), so the app can explain the
 * failure in its own language instead of showing the runtime's developer text.
 */
object BackupErrorCode {
    const val INCOMPATIBLE = "INCOMPATIBLE"
    const val UNSUPPORTED_FORMAT = "UNSUPPORTED_FORMAT"
    const val WRONG_PASSWORD = "WRONG_PASSWORD"
    const val DAMAGED = "DAMAGED"
    const val BUSY = "BUSY"
}

/** The backup was made for another architecture or engine than this device can restore. */
class IncompatibleBackupException(message: String) : IllegalArgumentException(message)

/** The backup's format or version is not one this app reads. */
class UnsupportedBackupFormatException(message: String) : IllegalArgumentException(message)

/** An encrypted frame failed authentication: a wrong password or a damaged file. */
class BackupAuthenticationException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The environment's files changed while they were written; it is in use. */
class EnvironmentChangedDuringBackupException(message: String) : IllegalStateException(message)

/** The code for [failure] (searching a few causes), or "" when no specific explanation applies. */
fun backupErrorCode(failure: Throwable): String {
    var current: Throwable? = failure
    var depth = 0
    while (current != null && depth < 8) {
        when (current) {
            is IncompatibleBackupException -> return BackupErrorCode.INCOMPATIBLE
            is UnsupportedBackupFormatException -> return BackupErrorCode.UNSUPPORTED_FORMAT
            is BackupAuthenticationException -> return BackupErrorCode.WRONG_PASSWORD
            is EnvironmentChangedDuringBackupException -> return BackupErrorCode.BUSY
            is ZipException, is EOFException -> return BackupErrorCode.DAMAGED
        }
        if (current.cause === current) break
        current = current.cause
        depth++
    }
    return ""
}
