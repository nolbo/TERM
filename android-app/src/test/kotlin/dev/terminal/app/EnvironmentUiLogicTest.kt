package dev.terminal.app

import dev.terminal.image.AvfImageUpdateKind
import dev.terminal.image.AvfImageUpdateResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnvironmentUiLogicTest {
    @Test fun environmentNameProblems() {
        assertEquals(EnvironmentNameProblem.Empty, environmentNameProblem(""))
        assertEquals(EnvironmentNameProblem.Empty, environmentNameProblem("   "))
        assertEquals(EnvironmentNameProblem.ControlCharacter, environmentNameProblem("a\nb"))
        assertEquals(EnvironmentNameProblem.TooLong, environmentNameProblem("abcd", maxLength = 3))
        // Surrounding spaces are trimmed when saving, so they do not count toward the limit.
        assertNull(environmentNameProblem("  abc  ", maxLength = 3))
        assertNull(environmentNameProblem("Debian"))
    }

    @Test fun sessionsShowTitlesNotIds() {
        assertEquals("build", environmentSessionTitle(" build ", "Untitled"))
        assertEquals("Untitled", environmentSessionTitle("  ", "Untitled"))
    }

    @Test fun exportProblemsFollowTheFormOrder() {
        fun problem(destination: Boolean = true, consent: Boolean = false, encrypted: Boolean = true,
            password: String = "password", confirmation: String = "password") =
            backupExportProblem(destination, consent, encrypted, password, confirmation)
        assertEquals(BackupExportProblem.Destination, problem(destination = false, password = ""))
        assertEquals(BackupExportProblem.SharedConsent, problem(consent = true, password = ""))
        assertEquals(BackupExportProblem.PasswordShort, problem(password = "short", confirmation = "short"))
        assertEquals(BackupExportProblem.PasswordMismatch, problem(confirmation = "different"))
        assertNull(problem())
        assertNull(problem(encrypted = false, password = "", confirmation = "x"))
    }

    @Test fun backupFileNamesUseTheEnvironmentName() {
        assertEquals("TERM-My_Env.termbackup", backupFileName("My/Env"))
        assertEquals("TERM-데비안 1.termbackup", backupFileName("데비안 1"))
        assertEquals("TERM.termbackup", backupFileName(null))
        assertEquals("TERM.termbackup", backupFileName("   "))
        assertEquals("TERM-${"a".repeat(64)}.termbackup", backupFileName("a".repeat(100)))
    }

    @Test fun backupRecordSubjects() {
        val names = mapOf("env-1" to "Work")
        fun record(operation: String, request: JSONObject.() -> Unit = {}, source: String? = null) = JSONObject()
            .put("request", JSONObject().put("operation", operation).apply(request))
            .apply { source?.let { put("manifest", JSONObject().put("source", JSONObject().put("name", it))) } }
        assertEquals("Work", backupRecordSubject(record("EXPORT", { put("environmentId", "env-1") }), names))
        assertNull(backupRecordSubject(record("EXPORT", { put("environmentId", "gone") }), names))
        assertEquals("Restored", backupRecordSubject(record("RESTORE", { put("name", "Restored") }, source = "Original"), names))
        assertEquals("Original", backupRecordSubject(record("RESTORE", source = "Original"), names))
        assertEquals("Original", backupRecordSubject(record("INSPECT", source = "Original"), names))
        assertNull(backupRecordSubject(JSONObject(), names))
    }

    @Test fun backupFailuresAreLocalizedPerOperation() {
        assertEquals(R.string.env_backup_interrupted, backupFailureMessage("INTERRUPTED", "EXPORT"))
        assertEquals(R.string.env_backup_export_failed, backupFailureMessage("FAILED", "EXPORT"))
        assertEquals(R.string.env_backup_inspect_failed, backupFailureMessage("FAILED", "INSPECT"))
        assertEquals(R.string.env_backup_restore_failed, backupFailureMessage("FAILED", "RESTORE"))
        assertNull(backupFailureMessage("RUNNING", "EXPORT"))
        assertNull(backupFailureMessage("SUCCEEDED", "RESTORE"))
        assertNull(backupFailureMessage("CANCELLED", "EXPORT"))
        // A specific cause replaces the per-operation text; an unknown code keeps it.
        assertEquals(R.string.env_backup_error_incompatible, backupFailureMessage("FAILED", "INSPECT", "INCOMPATIBLE"))
        assertEquals(R.string.env_backup_error_unsupported_format, backupFailureMessage("FAILED", "RESTORE", "UNSUPPORTED_FORMAT"))
        assertEquals(R.string.env_backup_error_wrong_password, backupFailureMessage("FAILED", "INSPECT", "WRONG_PASSWORD"))
        assertEquals(R.string.env_backup_error_damaged, backupFailureMessage("FAILED", "RESTORE", "DAMAGED"))
        assertEquals(R.string.env_backup_error_busy, backupFailureMessage("FAILED", "EXPORT", "BUSY"))
        assertEquals(R.string.env_backup_restore_failed, backupFailureMessage("FAILED", "RESTORE", "SOMETHING_NEW"))
        assertNull(backupFailureMessage("SUCCEEDED", "RESTORE", "BUSY"))
    }

    @Test fun updateCheckResultsSurviveSavedState() {
        listOf(AvfImageUpdateResult.UpToDate, AvfImageUpdateResult.Unsupported,
            AvfImageUpdateResult.Available(AvfImageUpdateKind.COMPONENTS), AvfImageUpdateResult.Available(AvfImageUpdateKind.IMAGE))
            .forEach { assertEquals(it, decodeAvfImageUpdateResult(encodeAvfImageUpdateResult(it))) }
        assertNull(decodeAvfImageUpdateResult("AVAILABLE:UNKNOWN"))
        assertNull(decodeAvfImageUpdateResult(""))
    }

    @Test fun sharedFileNamesStayInsideTheInbox() {
        assertEquals("report_2024.pdf", safeSharedFileName("report 2024.pdf", 7))
        assertEquals("shared-7", safeSharedFileName(null, 7))
        assertEquals("shared-7", safeSharedFileName("  ", 7))
        assertEquals("shared-7", safeSharedFileName("..", 7))
        assertEquals("shared-7", safeSharedFileName("한글", 7))
        assertEquals(120, safeSharedFileName("a".repeat(300), 7).length)
    }
}
