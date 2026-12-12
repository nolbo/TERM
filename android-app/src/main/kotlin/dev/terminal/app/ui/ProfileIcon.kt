package dev.terminal.app.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.terminal.app.ProfileIconStore
import dev.terminal.app.R
import dev.terminal.runtime.session.SessionProfileIcon
import dev.terminal.runtime.session.SessionRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val iconCache = LruCache<String, ImageBitmap>(64)

internal fun profileIconDrawable(id: String): Int = when (id) {
    "auto" -> R.drawable.ic_term_auto_awesome
    "team_dashboard" -> R.drawable.ic_term_team_dashboard
    "folder_shared" -> R.drawable.ic_term_folder_shared
    "layers" -> R.drawable.ic_term_layers
    "deployed_code" -> R.drawable.ic_term_deployed_code
    "lan" -> R.drawable.ic_term_lan
    "native" -> R.drawable.ic_term_runtime_native
    "rootless" -> R.drawable.ic_term_runtime_rootless_group
    "debian" -> R.drawable.ic_term_runtime_debian
    "ubuntu" -> R.drawable.ic_term_runtime_ubuntu
    "arch" -> R.drawable.ic_term_runtime_arch
    "avf", "memory" -> R.drawable.ic_term_memory
    "keyboard" -> R.drawable.ic_term_keyboard
    "settings" -> R.drawable.ic_term_settings
    "search" -> R.drawable.ic_term_search
    "download" -> R.drawable.ic_term_download
    "check" -> R.drawable.ic_term_check_circle
    "cloud" -> R.drawable.ic_term_cloud
    "code" -> R.drawable.ic_term_code
    "rocket_launch" -> R.drawable.ic_term_rocket_launch
    "science" -> R.drawable.ic_term_science
    "palette" -> R.drawable.ic_term_palette
    "construction" -> R.drawable.ic_term_construction
    "folder" -> R.drawable.ic_term_folder
    "sports_esports" -> R.drawable.ic_term_sports_esports
    "menu_book" -> R.drawable.ic_term_menu_book
    "pets" -> R.drawable.ic_term_pets
    "public" -> R.drawable.ic_term_public
    "star" -> R.drawable.ic_term_star
    "bolt" -> R.drawable.ic_term_bolt
    "lightbulb" -> R.drawable.ic_term_lightbulb
    else -> BuiltInIconCatalog.symbols[id]?.first ?: R.drawable.ic_term_terminal
}

/** All surfaces share sizing and tint policy; full-color imports never get a tint filter. */
@Composable
internal fun ProfileIcon(icon: String, runtime: String, modifier: Modifier = Modifier,
    size: Dp = 24.dp, tint: Color = LocalContentColor.current, contentDescription: String? = null) {
    val selectedRuntime = SessionRuntime.fromWireName(runtime) ?: SessionRuntime.NATIVE
    val resolved = SessionProfileIcon.resolve(icon, selectedRuntime)
    val context = LocalContext.current.applicationContext
    var bitmap by remember(resolved) { mutableStateOf(iconCache.get(resolved)) }
    LaunchedEffect(resolved) {
        if (bitmap == null && SessionProfileIcon.isImage(resolved)) {
            bitmap = withContext(Dispatchers.IO) {
                runCatching { ProfileIconStore(context).file(resolved)?.takeIf { it.isFile }?.let {
                    BitmapFactory.decodeFile(it.path)?.asImageBitmap()
                } }.getOrNull()?.also { iconCache.put(resolved, it) }
            }
        }
    }
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        val loaded = bitmap
        if (loaded != null) Image(loaded, contentDescription, Modifier.size(size), contentScale = ContentScale.Fit,
            colorFilter = if (resolved.endsWith(":mask")) ColorFilter.tint(tint) else null)
        else Icon(painterResource(profileIconDrawable(if (SessionProfileIcon.isImage(resolved))
            SessionProfileIcon.resolve("auto", selectedRuntime) else resolved)), contentDescription,
            Modifier.size(size), tint = tint)
    }
}
