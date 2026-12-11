package dev.terminal.runtime.diagnostics

import org.junit.Assert.*
import org.junit.Test

class InstallFailureReportsTest {
    @Test fun signedRedirectQueriesAreRedactedButTheHostAndPathRemain() {
        val text = "FileNotFoundException: https://cdn.example/a/system.img.gz?X-Amz-Signature=secret&token=t1 failed\n" +
            "at https://plain.example/manifest.json"
        val redacted = redactUrlQueries(text)
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("t1"))
        assertTrue(redacted.contains("https://cdn.example/a/system.img.gz?[redacted] failed"))
        assertTrue(redacted.contains("https://plain.example/manifest.json"))
    }

    @Test fun reportKeepsTheCauseSectionsAndOmitsUnknownFields() {
        val error = IllegalStateException("Phase failed", java.io.IOException("dpkg exit code 1: E: broken"))
        val text = installFailureReportText(0, "AVF image installation failed", listOf(
            "Failure" to listOf("Phase" to "DOWNLOAD", "Artifact" to null, "Url" to "https://h/x?sig=1"),
            "Empty" to listOf("Missing" to null),
        ), error.stackTraceToString(), listOf("event=image.failed owner=s1"))
        assertTrue(text.startsWith("AVF image installation failed\nTime: "))
        assertTrue(text.contains("[Failure]\nPhase: DOWNLOAD\nUrl: https://h/x?[redacted]\n"))
        assertFalse(text.contains("Artifact"))
        assertFalse(text.contains("[Empty]"))
        assertTrue(text.contains("[Error]\njava.lang.IllegalStateException: Phase failed"))
        assertTrue(text.contains("Caused by: java.io.IOException: dpkg exit code 1: E: broken"))
        assertTrue(text.contains("[Recent AVF diagnostic events]\nevent=image.failed owner=s1"))
    }

    @Test fun missingErrorAndEventsAreStatedRatherThanSilentlyDropped() {
        val text = installFailureReportText(0, "Userspace Linux installation failed", emptyList(), null, emptyList())
        assertTrue(text.contains("No exception was captured."))
        assertTrue(text.contains("None recorded"))
        assertFalse(installFailureReportText(0, "t", emptyList(), null, null).contains("diagnostic events"))
    }
}
