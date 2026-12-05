package dev.terminal.app

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import dev.terminal.image.AvfImageRelease
import dev.terminal.image.AvfImageUpdateChecker
import dev.terminal.image.AvfImageUpdateKind
import dev.terminal.image.AvfImageUpdateResult
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Saved-state form of an update check result; null for no result. */
internal fun encodeAvfImageUpdateResult(result: AvfImageUpdateResult): String = when (result) {
    AvfImageUpdateResult.UpToDate -> "UP_TO_DATE"
    AvfImageUpdateResult.Unsupported -> "UNSUPPORTED"
    is AvfImageUpdateResult.Available -> "AVAILABLE:" + result.kind.name
}

internal fun decodeAvfImageUpdateResult(value: String): AvfImageUpdateResult? = when {
    value == "UP_TO_DATE" -> AvfImageUpdateResult.UpToDate
    value == "UNSUPPORTED" -> AvfImageUpdateResult.Unsupported
    value.startsWith("AVAILABLE:") -> AvfImageUpdateKind.entries.firstOrNull { it.name == value.removePrefix("AVAILABLE:") }
        ?.let { AvfImageUpdateResult.Available(it) }
    else -> null
}

private val AvfImageUpdateResultSaver = Saver<AvfImageUpdateResult?, String>(
    save = { it?.let(::encodeAvfImageUpdateResult) },
    restore = { decodeAvfImageUpdateResult(it) },
)

@Composable internal fun AvfImageUpdateSetting(
    root: Path,
    release: AvfImageRelease?,
    revision: Int,
    working: Boolean,
    canManage: Boolean,
    onUpdate: (String) -> Unit,
    checkUpdate: (Path, AvfImageRelease, Path, () -> Boolean) -> AvfImageUpdateResult = { image, candidate, cache, cancelled ->
        AvfImageUpdateChecker(cancelled).check(image, candidate, cache)
    },
) {
    val context = LocalContext.current
    val approved = avfImageUpdatesApproved(release, BuildConfig.DEBUG)
    val path = root.toString()
    var request by rememberSaveable(path) { mutableIntStateOf(0) }
    // The answer to a check survives recreation; [checkedRequest] keeps it from being repeated.
    var result by rememberSaveable(path, release, revision, working, stateSaver = AvfImageUpdateResultSaver) {
        mutableStateOf<AvfImageUpdateResult?>(null)
    }
    var checkedRequest by rememberSaveable(path, release, revision, working) { mutableIntStateOf(0) }
    var failed by rememberSaveable(path, release, revision, working) { mutableStateOf(false) }
    var checking by remember(root, release, revision, working) { mutableStateOf(false) }
    LaunchedEffect(root, release, revision, working, request) {
        if (request == 0 || !approved || working) {
            result = null
            failed = false
            return@LaunchedEffect
        }
        if (request == checkedRequest) return@LaunchedEffect
        result = null
        failed = false
        checking = true
        try {
            result = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                checkUpdate(root, requireNotNull(release), context.cacheDir.toPath()) { !job.isActive }
            }
            checkedRequest = request
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("TERM", "AVF image update check failed", error)
            failed = true
            checkedRequest = request
        } finally {
            checking = false
        }
    }
    EnvironmentActionSetting(R.string.avf_check_updates, R.drawable.ic_material_symbol_download_24,
        enabled = approved && !working && !checking,
        supporting = when {
            release == null -> R.string.avf_image_catalog_missing
            !approved -> R.string.avf_update_approval_required
            checking -> R.string.avf_update_checking
            failed -> R.string.avf_update_check_failed
            result == AvfImageUpdateResult.UpToDate -> R.string.avf_update_current
            result == AvfImageUpdateResult.Unsupported -> R.string.avf_update_unsupported
            result is AvfImageUpdateResult.Available -> R.string.avf_update_available
            else -> R.string.avf_update_check_help
        }, onClick = { request++ })
    (result as? AvfImageUpdateResult.Available)?.let { update ->
        val components = update.kind == AvfImageUpdateKind.COMPONENTS
        EnvironmentActionSetting(if (components) R.string.avf_update_components else R.string.avf_update_image,
            R.drawable.ic_material_symbol_download_24, enabled = approved && canManage && !working && !checking,
            supporting = if (components) R.string.avf_update_components_help else R.string.avf_update_image_help,
            onClick = { onUpdate(if (components) "UPDATE_COMPONENTS" else "UPDATE_IMAGE") })
    }
}
