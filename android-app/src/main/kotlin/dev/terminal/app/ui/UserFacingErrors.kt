package dev.terminal.app.ui

import android.content.Context
import android.os.RemoteException
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.terminal.app.R
import dev.terminal.runtime.RuntimeLocalizedTextException
import dev.terminal.runtime.RuntimeUserMessage
import dev.terminal.runtime.RuntimeUserText

/**
 * A failure whose [message] is already localized and safe to show as-is.
 *
 * App-side validation and checks throw this (or a subclass) instead of exceptions with
 * developer text. Every other exception is treated as unknown and never shown verbatim.
 */
internal open class UserFacingException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The runtime service returned a non-empty error string. Its AIDL mutations return `""` on
 * success and a localized, user-presentable message on failure.
 */
internal class RuntimeServiceFailure(message: String) : UserFacingException(message)

/** The runtime service is not bound yet, or the binding was lost. */
internal class RuntimeUnavailableException : IllegalStateException("Runtime service unavailable")

/** Returns the bound runtime service, or throws [RuntimeUnavailableException]. */
internal fun <T : Any> requireRuntime(service: T?): T = service ?: throw RuntimeUnavailableException()

/** Converts an AIDL mutation result (`""` = success) into an exception the error helper can show. */
internal fun requireRuntimeSuccess(result: String?) {
    val message = result?.trim().orEmpty()
    if (message.isNotEmpty()) throw RuntimeServiceFailure(message)
}

/** How a failure is presented. */
internal sealed interface UserFacingError {
    /** A localized message produced by the app or the runtime service. */
    data class Message(val text: String) : UserFacingError
    /**
     * A runtime string resource thrown by runtime code running in this process (for example
     * [dev.terminal.runtime.RuntimeUserStateException]); resolved through the caller's Context.
     */
    data class RuntimeMessage(@param:StringRes val messageRes: Int, val formatArgs: List<Any>) : UserFacingError
    /** Binder death, a failed call or an unbound runtime service. */
    data object RuntimeDisconnected : UserFacingError
    /** Anything else: shown as the operation's fallback text and logged. */
    data object Unknown : UserFacingError
}

private const val MAX_CAUSE_DEPTH = 8

/** Pure classification of [failure], walking a few levels of causes (e.g. wrapped executor failures). */
internal fun classifyFailure(failure: Throwable): UserFacingError {
    var current: Throwable? = failure
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        when (current) {
            is UserFacingException -> current.message?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { return UserFacingError.Message(it) }
            is RuntimeUnavailableException, is RemoteException -> return UserFacingError.RuntimeDisconnected
            is RuntimeUserMessage -> return UserFacingError.RuntimeMessage(current.messageRes, current.formatArgs)
            is RuntimeLocalizedTextException -> current.message?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { return UserFacingError.Message(it) }
        }
        if (current.cause === current) break
        current = current.cause
        depth++
    }
    return UserFacingError.Unknown
}

/**
 * Pure message resolution; [disconnected], [fallback] and [runtimeText] (a runtime string
 * resource with its format arguments) supply the localized texts.
 */
internal fun resolveUserFacingMessage(failure: Throwable, disconnected: () -> String, fallback: () -> String,
    runtimeText: (Int, List<Any>) -> String = { res, args -> RuntimeUserText.format(res, args) }): String =
    when (val error = classifyFailure(failure)) {
        is UserFacingError.Message -> error.text
        is UserFacingError.RuntimeMessage -> runtimeText(error.messageRes, error.formatArgs)
        UserFacingError.RuntimeDisconnected -> disconnected()
        UserFacingError.Unknown -> fallback()
    }

/**
 * Resolves any failure into a non-null localized message.
 *
 * [fallback] names the failed operation (for example "프로필을 저장하지 못했습니다.") and is used
 * for unknown failures, which are logged instead of shown. Do not pass cancellation here: rethrow
 * [kotlinx.coroutines.CancellationException] instead of reporting it.
 */
internal fun Context.userFacingMessage(failure: Throwable, @StringRes fallback: Int = R.string.base_error_generic): String =
    resolveUserFacingMessage(failure,
        disconnected = { getString(R.string.runtime_disconnected) },
        fallback = {
            Log.w("TERM", "Unexpected operation failure", failure)
            getString(fallback)
        },
        // Through this Context, so the text follows the app language like the rest of the page.
        runtimeText = { res, args -> getString(res, *args.toTypedArray()) })

/**
 * Message for an AIDL mutation call wrapped in [runCatching]: `null` when the service returned `""`,
 * the service's localized text when it returned an error, or [userFacingMessage] when the call threw.
 */
internal fun Context.runtimeResultMessage(result: Result<String?>, @StringRes fallback: Int = R.string.base_error_generic): String? =
    result.fold(
        onSuccess = { it?.trim()?.takeIf(String::isNotEmpty) },
        onFailure = { userFacingMessage(it, fallback) },
    )

/** Composable convenience for [userFacingMessage]; resolves once per failure. */
@Composable
internal fun rememberUserFacingMessage(failure: Throwable, @StringRes fallback: Int = R.string.base_error_generic): String {
    val context = LocalContext.current
    return remember(failure, fallback, context) { context.userFacingMessage(failure, fallback) }
}
