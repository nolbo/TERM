package dev.terminal.app.ui

import dev.terminal.app.R
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalScreenStatusTest {
    @Test fun emptyRenameResetsOnlyAnExplicitName() {
        assertEquals(SessionRenameRequest.Reset, sessionRenameRequest("", hasExplicitTitle = true))
        assertEquals(SessionRenameRequest.Reset, sessionRenameRequest("   ", hasExplicitTitle = true))
        assertNull(sessionRenameRequest("", hasExplicitTitle = false))
    }

    @Test fun renameTrimsValidNamesAndRejectsInvalidOnes() {
        assertEquals(SessionRenameRequest.Rename("Build"), sessionRenameRequest("  Build ", hasExplicitTitle = false))
        assertNull(sessionRenameRequest("a\nb", hasExplicitTitle = true))
        assertNull(sessionRenameRequest("x".repeat(65), hasExplicitTitle = true))
    }

    @Test fun profileStatusFailuresAreClassified() {
        assertEquals(ProfileStatusFailure.RuntimeDisconnected, classifyProfileStatusFailure(RuntimeUnavailableException()))
        assertEquals(ProfileStatusFailure.EnvironmentMissing,
            classifyProfileStatusFailure(IllegalArgumentException("Environment has been deleted or is unavailable")))
        assertEquals(ProfileStatusFailure.Unknown, classifyProfileStatusFailure(IllegalStateException("boom")))
        assertEquals(R.string.term_profile_environment_missing, profileStatusFailureMessage(ProfileStatusFailure.EnvironmentMissing))
        assertEquals(R.string.runtime_disconnected, profileStatusFailureMessage(ProfileStatusFailure.RuntimeDisconnected))
    }

    @Test fun operationCodesAreLocalizedAndReadableNamesPassThrough() {
        assertEquals(R.string.operation_session_create, runtimeOperationLabel("SESSION_CREATE"))
        assertEquals(R.string.term_operation_rootless_setup, runtimeOperationLabel("ROOTLESS_SETUP"))
        assertEquals(R.string.term_operation_rootless_remove, runtimeOperationLabel("ROOTLESS_REMOVE"))
        assertEquals(R.string.term_operation_runtime, runtimeOperationLabel("SOME_NEW_CODE"))
        assertNull(runtimeOperationLabel("세션 이름 변경"))
    }

    @Test fun rootlessProgressSurvivesItsSavedForm() {
        val progress = RootlessProgressUi("DOWNLOAD", "Downloading", "rootfs", 0.5f, 10L, 20L, 100L, 200L, null)
        assertEquals(progress, parseRootlessProgress(JSONObject(rootlessProgressJson(progress).toString())))
        val finished = progress.copy(fraction = null, completedBytes = null, totalBytes = null, finishedAtElapsedMs = 300L)
        assertEquals(finished, parseRootlessProgress(rootlessProgressJson(finished)))
    }
}
