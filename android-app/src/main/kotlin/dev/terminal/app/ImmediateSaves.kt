package dev.terminal.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Saves a settings page's changes as they are made. One save runs at a time; a change made while a
 * save runs replaces the queued value, so only the latest one is written next. Controls stay usable
 * while [applying].
 *
 * [save] returns a localized failure message, or null on success. A failure goes to [onFailed],
 * drops the queued value and any [afterApplying] action, and bumps [reverts] so the page shows the
 * last saved value again. [onFinished] runs once no save is left, after success or failure.
 */
internal class ImmediateSaves<T : Any>(
    private val scope: CoroutineScope,
    private val save: suspend (T) -> String?,
    private val onFailed: (String) -> Unit,
    private val onFinished: () -> Unit = {},
) {
    var applying by mutableStateOf(false)
        private set
    var reverts by mutableIntStateOf(0)
        private set
    private var queued: T? = null
    private var after: (() -> Unit)? = null

    fun apply(value: T) {
        queued = value
        if (applying) return
        applying = true
        scope.launch {
            var failure: String? = null
            while (failure == null) {
                val next = queued ?: break
                queued = null
                failure = save(next)
            }
            applying = false
            val action = after
            after = null
            if (failure != null) {
                queued = null
                reverts++
                onFailed(failure)
            } else action?.invoke()
            onFinished()
        }
    }

    /** Runs [action] once queued changes are saved, so leaving or deleting never overtakes them. */
    fun afterApplying(action: () -> Unit) {
        if (applying) after = action else action()
    }
}
