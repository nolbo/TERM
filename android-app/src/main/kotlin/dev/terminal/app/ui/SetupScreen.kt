@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.terminal.app.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class SetupRuntime(
    val title: Int,
    val description: Int,
    @param:DrawableRes val icon: Int,
)

/**
 * Onboarding. The light comes from the cursor of the app mark at the top: it forms around the
 * cursor and draws out along the cursor's line (see [drawTermCursorLight]). The headline sits under
 * the mark, the three runtimes and the start button gather at the bottom within reach, and the
 * blocks rise in one after another as the light forms.
 */
@Composable
fun SetupScreen(onStart: () -> Unit) {
    val runtimes = listOf(
        SetupRuntime(R.string.runtime_native_title,
            R.string.setup_native_description, profileIconDrawable("native")),
        SetupRuntime(R.string.runtime_rootless_title,
            R.string.setup_rootless_description, profileIconDrawable("rootless")),
        SetupRuntime(R.string.runtime_avf_title,
            R.string.setup_avf_description, profileIconDrawable("avf")),
    )
    val context = LocalContext.current
    val animate = remember {
        android.provider.Settings.Global.getFloat(context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }
    val key = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(Unit) { key.animateTo(1f, spring(dampingRatio = 1f, stiffness = 18f)) }
    val breath = if (animate) rememberInfiniteTransition(label = "setupBreath").animateFloat(0f, 1f,
        infiniteRepeatable(tween(5_200, easing = LinearEasing)), label = "setupBreathPhase") else null
    // Hero, runtimes and button enter in turn: 0, 1..3, 4.
    val entrances = remember { List(5) { Animatable(if (animate) 0f else 1f) } }
    LaunchedEffect(Unit) {
        entrances.forEachIndexed { index, entrance ->
            launch {
                delay(120L + 90L * index)
                entrance.animateTo(1f, spring(dampingRatio = 1f, stiffness = 120f))
            }
        }
    }
    var cursor by remember { mutableStateOf<Offset?>(null) }
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val density = LocalDensity.current
    val rise = with(density) { 24.dp.toPx() }
    fun Modifier.entrance(index: Int) = graphicsLayer {
        val t = entrances[index].value
        alpha = t
        translationY = (1f - t) * rise
    }
    // The light continues under the navigation bar, so the system's three-button scrim stays off.
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? android.app.Activity)?.window
        val q = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
        if (window != null && q) window.isNavigationBarContrastEnforced = false
        onDispose { if (window != null && q) window.isNavigationBarContrastEnforced = true }
    }
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).drawBehind {
        val anchor = cursor ?: return@drawBehind
        val phase = breath?.value ?: 0f
        drawTermCursorLight(anchor, key.value, kotlin.math.sin(2.0 * Math.PI * phase).toFloat(), dark)
    }) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                val heroTop = (maxHeight * 0.16f).coerceAtLeast(32.dp)
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight).padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.SpaceBetween) {
                    // The hero sits about a sixth of the way down, leaving the light room around the mark.
                    Column(Modifier.padding(top = heroTop, bottom = 40.dp).entrance(0)) {
                        // The mark is the light source; its cursor anchors the background light.
                        Icon(painterResource(R.drawable.ic_notification_terminal), null,
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(56.dp).onGloballyPositioned {
                                val origin = it.positionInRoot()
                                cursor = Offset(origin.x + it.size.width * TermMarkCursor.x,
                                    origin.y + it.size.height * TermMarkCursor.y)
                            })
                        Spacer(Modifier.height(40.dp))
                        Text(stringResource(R.string.app_name).uppercase(), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.setup_headline), style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.onBackground)
                    }
                    Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(28.dp)) {
                        runtimes.forEachIndexed { index, runtime ->
                            SetupRuntimeSummary(runtime, Modifier.entrance(index + 1))
                        }
                    }
                }
            }
            Box(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp)
                .entrance(4), contentAlignment = Alignment.Center) {
                Button(
                    onClick = onStart,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.width(12.dp))
                    Icon(painterResource(R.drawable.ic_term_chevron_right), null, modifier = Modifier.size(24.dp))
                }
            }
        }
    }
    }
}

/** One runtime: its mark in the accent colour, then the name and a short description. */
@Composable
private fun SetupRuntimeSummary(runtime: SetupRuntime, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Icon(painterResource(runtime.icon), null, tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 2.dp).size(24.dp))
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(runtime.title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(runtime.description), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
