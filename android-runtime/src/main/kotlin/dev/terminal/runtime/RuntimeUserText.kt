package dev.terminal.runtime

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes

/**
 * A failure the user can act on. Its text is a runtime string resource, so the service can
 * return it over AIDL in the app's language. Any other failure is internal: the service logs it
 * and reports [R.string.l10n_rt_error_generic] instead of exception text or class names.
 */
interface RuntimeUserMessage {
    @get:StringRes val messageRes: Int
    val formatArgs: List<Any>
}

/** Thrown where `require` would be: invalid input or a choice the user can change. */
class RuntimeUserArgumentException(
    @StringRes override val messageRes: Int,
    vararg args: Any,
    cause: Throwable? = null,
) : IllegalArgumentException(null as String?, cause), RuntimeUserMessage {
    override val formatArgs: List<Any> = args.toList()
    override val message: String get() = RuntimeUserText.format(messageRes, formatArgs)
}

/** Thrown where `check`/`error` would be: the current state blocks the operation. */
class RuntimeUserStateException(
    @StringRes override val messageRes: Int,
    vararg args: Any,
    cause: Throwable? = null,
) : IllegalStateException(null as String?, cause), RuntimeUserMessage {
    override val formatArgs: List<Any> = args.toList()
    override val message: String get() = RuntimeUserText.format(messageRes, formatArgs)
}

/** Text the runtime service already localized (an AIDL result), carried through another process's failure path. */
class RuntimeLocalizedTextException(text: String) : IllegalStateException(text)

/** `require` with a localized, user-facing message. */
fun requireUser(value: Boolean, @StringRes messageRes: Int, vararg args: Any) {
    if (!value) throw RuntimeUserArgumentException(messageRes, *args)
}

/** `check` with a localized, user-facing message. */
fun checkUser(value: Boolean, @StringRes messageRes: Int, vararg args: Any) {
    if (!value) throw RuntimeUserStateException(messageRes, *args)
}

/**
 * Localized display text (progress details, status reasons, notification text) for code without
 * a Context; resolved through [RuntimeUserText], so a JVM test sees the diagnostic placeholder.
 */
fun runtimeText(@StringRes messageRes: Int, vararg args: Any): String = RuntimeUserText.format(messageRes, args.toList())

/**
 * Status or state text for this failure (Rootless status reasons, failed runtime states): its
 * user-facing message, text the runtime already localized, or, after logging the failure, the
 * localized [fallback]. Never developer exception text.
 */
fun Throwable.runtimeStatusText(@StringRes fallback: Int, vararg args: Any): String {
    runtimeUserMessage()?.let { return RuntimeUserText.format(it.messageRes, it.formatArgs) }
    causes().firstOrNull { it is RuntimeLocalizedTextException }?.message?.takeIf(String::isNotBlank)?.let { return it }
    Log.w(RuntimeUserText.TAG, "Runtime status failure", this)
    return runtimeText(fallback, *args)
}

/** `error` with a localized, user-facing message. */
fun userError(@StringRes messageRes: Int, vararg args: Any): Nothing = throw RuntimeUserStateException(messageRes, *args)

/** The first user-facing failure in this failure's cause chain (at most 8 deep), or null. */
fun Throwable.runtimeUserMessage(): RuntimeUserMessage? = causes().firstNotNullOfOrNull { it as? RuntimeUserMessage }

private fun Throwable.causes(): Sequence<Throwable> =
    generateSequence(this) { failure -> failure.cause?.takeUnless { it === failure } }.take(MAX_CAUSE_DEPTH)

/**
 * Presentable text for [failure]: its user-facing message, or the generic message after
 * logging the internal failure. Never exception text or a class name.
 */
fun Context.runtimeFailureText(failure: Throwable): String {
    failure.runtimeUserMessage()?.let { return RuntimeLanguage.localized(this).getString(it.messageRes, *it.formatArgs.toTypedArray()) }
    failure.causes().firstOrNull { it is RuntimeLocalizedTextException }?.message?.takeIf(String::isNotBlank)?.let { return it }
    Log.w(RuntimeUserText.TAG, "Runtime operation failed", failure)
    return RuntimeLanguage.localized(this).getString(R.string.l10n_rt_error_generic)
}

/**
 * Process-wide resources for [RuntimeUserMessage.messageRes], so code that reads
 * `Throwable.message` (state and status text) also gets localized text. Every runtime entry
 * point with a Context installs it; before that the message is a diagnostic placeholder.
 */
object RuntimeUserText {
    internal const val TAG = "TERM"
    @Volatile private var context: Context? = null

    fun install(context: Context) {
        if (this.context == null) this.context = context.applicationContext ?: context
    }

    fun format(@StringRes messageRes: Int, args: List<Any>): String = formatOrNull(messageRes, args)
        ?: ("runtime-message:$messageRes" + if (args.isEmpty()) "" else args.joinToString(prefix = " [", postfix = "]"))

    /** Localized text, or null before [install] (JVM tests, or a process without a runtime entry point). */
    fun formatOrNull(@StringRes messageRes: Int, args: List<Any>): String? =
        context?.let { runCatching { RuntimeLanguage.localized(it).getString(messageRes, *args.toTypedArray()) }.getOrNull() }
}

private const val MAX_CAUSE_DEPTH = 8
