package dev.terminal.app.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import android.widget.Toast
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import dev.terminal.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The page's snackbar channel. [SettingsPageScaffold] provides one through [LocalPageSnackbar];
 * its snackbars sit above the floating toolbar and the keyboard.
 *
 * [show] replaces the visible snackbar instead of queueing behind it, and is safe to call from
 * click handlers and coroutine callbacks while the page is composed.
 */
@Stable
internal class PageSnackbar(val hostState: SnackbarHostState, private val scope: CoroutineScope) {
    fun show(message: String, long: Boolean = false, actionLabel: String? = null, onAction: () -> Unit = {}) {
        scope.launch {
            hostState.currentSnackbarData?.dismiss()
            val result = hostState.showSnackbar(message, actionLabel = actionLabel,
                duration = if (long || actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short)
            if (result == SnackbarResult.ActionPerformed) onAction()
        }
    }

    /** Errors stay a little longer than confirmations. */
    fun showError(message: String) = show(message, long = true)
}

/** Null outside [SettingsPageScaffold]. */
internal val LocalPageSnackbar = staticCompositionLocalOf<PageSnackbar?> { null }

@Composable
internal fun rememberPageSnackbar(hostState: SnackbarHostState = remember { SnackbarHostState() }): PageSnackbar {
    val scope = rememberCoroutineScope()
    return remember(hostState, scope) { PageSnackbar(hostState, scope) }
}

/** Android 13+ shows its own clipboard confirmation, so the app confirms only on older versions. */
internal fun systemShowsClipboardConfirmation(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= 33

/**
 * Copies [text] and confirms exactly once: nothing on Android 13+ (the system shows a chip),
 * otherwise a snackbar on [snackbar] or, without one, a toast. A failed copy is always reported.
 * [sensitive] hides the content from the system clipboard preview (Android 13+).
 */
internal fun copyToClipboard(context: Context, label: String, text: String, snackbar: PageSnackbar? = null,
    sensitive: Boolean = false): Boolean {
    val copied = runCatching {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }.onFailure { Log.w("TERM", "Clipboard copy failed", it) }.isSuccess
    when {
        !copied -> showCopyFailed(context, snackbar)
        !systemShowsClipboardConfirmation() -> showFeedback(context, snackbar, context.getString(R.string.base_copied), error = false)
    }
    return copied
}

/** Opens [uri] with ACTION_VIEW; reports [showNoAppForLink] when no app can handle it. */
internal fun openLink(context: Context, uri: Uri, snackbar: PageSnackbar? = null): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        .apply { if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
    true
} catch (_: ActivityNotFoundException) {
    showNoAppForLink(context, snackbar)
    false
}

/** The standard "no app can open this link" message, on [snackbar] or as a toast. */
internal fun showNoAppForLink(context: Context, snackbar: PageSnackbar? = null) =
    showFeedback(context, snackbar, context.getString(R.string.base_no_app_for_link), error = true)

/** The standard copy-failure message, on [snackbar] or as a toast; for content that is no longer available. */
internal fun showCopyFailed(context: Context, snackbar: PageSnackbar? = null) =
    showFeedback(context, snackbar, context.getString(R.string.base_copy_failed), error = true)

private fun showFeedback(context: Context, snackbar: PageSnackbar?, message: String, error: Boolean) {
    if (snackbar != null) {
        if (error) snackbar.showError(message) else snackbar.show(message)
    } else {
        Toast.makeText(context, message, if (error) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }
}
