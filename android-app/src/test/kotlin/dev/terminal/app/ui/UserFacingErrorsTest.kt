package dev.terminal.app.ui

import java.util.concurrent.ExecutionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UserFacingErrorsTest {
    private fun resolve(failure: Throwable) =
        resolveUserFacingMessage(failure, disconnected = { "disconnected" }, fallback = { "fallback" })

    @Test fun userFacingExceptionShowsItsMessage() {
        assertEquals("이름이 너무 깁니다.", resolve(UserFacingException("이름이 너무 깁니다.")))
    }

    @Test fun runtimeServiceFailureShowsServiceText() {
        assertEquals("실행환경이 삭제되었습니다.", resolve(RuntimeServiceFailure("실행환경이 삭제되었습니다.")))
    }

    @Test fun wrappedUserFacingExceptionIsFound() {
        assertEquals("message", resolve(ExecutionException(IllegalStateException(UserFacingException("message")))))
    }

    @Test fun blankUserFacingMessageFallsBack() {
        assertEquals("fallback", resolve(UserFacingException("  ")))
    }

    @Test fun unboundRuntimeIsDisconnected() {
        assertEquals("disconnected", resolve(RuntimeUnavailableException()))
        assertEquals(UserFacingError.RuntimeDisconnected, classifyFailure(RuntimeException(RuntimeUnavailableException())))
    }

    @Test fun developerExceptionTextIsNeverShown() {
        assertEquals("fallback", resolve(IllegalStateException("Storage size unavailable")))
        assertEquals("fallback", resolve(org.json.JSONException("Unterminated object at character 3")))
        assertEquals(UserFacingError.Unknown, classifyFailure(IllegalArgumentException("Unknown runtime: X")))
    }

    @Test fun runtimeUserMessagesThrownInThisProcessKeepTheirReason() {
        val occupied = dev.terminal.runtime.RuntimeUserStateException(42, "x")
        assertEquals(UserFacingError.RuntimeMessage(42, listOf("x")), classifyFailure(RuntimeException(occupied)))
        assertEquals("res:42[x]", resolveUserFacingMessage(occupied, disconnected = { "disconnected" },
            fallback = { "fallback" }, runtimeText = { res, args -> "res:$res$args" }))
        // Without a Context the runtime's diagnostic placeholder is used, never the fallback.
        assertEquals(dev.terminal.runtime.RuntimeUserText.format(42, listOf("x")), resolve(occupied))
        assertEquals("Storage is occupied.",
            resolve(RuntimeException(dev.terminal.runtime.RuntimeLocalizedTextException("Storage is occupied."))))
    }

    @Test fun selfReferencingCauseChainTerminates() {
        val looping = object : Exception("loop") { override val cause: Throwable get() = this }
        assertEquals(UserFacingError.Unknown, classifyFailure(looping))
    }

    @Test fun requireRuntimeSuccessThrowsOnlyForErrors() {
        requireRuntimeSuccess("")
        requireRuntimeSuccess(null)
        requireRuntimeSuccess("   ")
        val failure = assertThrows(RuntimeServiceFailure::class.java) { requireRuntimeSuccess(" 저장하지 못했습니다. ") }
        assertEquals("저장하지 못했습니다.", failure.message)
    }

    @Test fun requireRuntimeThrowsWhenUnbound() {
        assertEquals("service", requireRuntime("service"))
        assertThrows(RuntimeUnavailableException::class.java) { requireRuntime<String>(null) }
    }
}
