@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import android.app.Activity
import android.os.Build
import android.view.KeyEvent
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import dev.terminal.app.R
import dev.terminal.app.ProfileSection
import kotlin.math.roundToInt

/** The TERM palette's dark scheme: blue primary, blue-tinted neutrals (see TermDesign.kt). */
internal val TerminalDarkColors = termDarkColorScheme()

/** The TERM palette's light scheme, used when the app theme is light (see [dev.terminal.app.AppTheme]). */
internal val TerminalLightColors = termLightColorScheme()

/** Whether the current scheme is a light one (the app's light theme or a light terminal canvas). */
internal val lightColorSchemeActive: Boolean
    @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.background.luminance() > 0.5f

/**
 * Active, available, ready and in-progress state. With a blue primary these are the primary role's
 * tones, kept as named tokens so state colour stays explicit at call sites. Each token follows the
 * light or dark scheme in effect.
 */
internal val TerminalStatusBlue: Color
    @Composable @ReadOnlyComposable get() = terminalStatusBlue(lightColorSchemeActive)
internal val TerminalStatusBlueContainer: Color
    @Composable @ReadOnlyComposable get() = terminalStatusBlueContainer(lightColorSchemeActive)
internal val TerminalOnStatusBlueContainer: Color
    @Composable @ReadOnlyComposable get() = terminalOnStatusBlueContainer(lightColorSchemeActive)
internal fun terminalStatusBlue(light: Boolean) = TermKeys.Primary.tone(if (light) 40 else 72)
internal fun terminalStatusBlueContainer(light: Boolean) = TermKeys.Primary.tone(if (light) 90 else 30)
internal fun terminalOnStatusBlueContainer(light: Boolean) = TermKeys.Primary.tone(if (light) 10 else 92)
/**
 * Keeps list surfaces visibly rounded at rest while retaining Material Expressive's
 * state-specific shapes for press, focus, hover, selection, and drag transitions.
 */
@Composable
internal fun terminalListItemShapes(): ListItemShapes = ListItemDefaults.shapes(
    shape = if (LocalSettingsGroup.current) SettingsItemShape else MaterialTheme.shapes.extraLarge,
)

/** Disabled settings retain their surface and dim only their foreground content. */
@Composable
internal fun terminalSettingsListItemColors(containerColor: Color = settingsItemContainerColor()): ListItemColors {
    val disabledContent = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    return ListItemDefaults.colors(
        containerColor = containerColor,
        disabledContainerColor = containerColor,
        disabledContentColor = disabledContent,
        disabledSupportingContentColor = disabledContent,
        disabledOverlineContentColor = disabledContent,
        disabledLeadingContentColor = disabledContent,
        disabledTrailingContentColor = disabledContent,
    )
}

/**
 * Korean must wrap between phrases, not inside words ("버/릴까요?"). Android applies phrase-based
 * word breaking on API 33+; older versions ignore the word-break hint and keep their default.
 * Titles use balanced headings, body text high-quality paragraphs, and labels the simple strategy.
 */
internal fun Typography.withPhraseLineBreaks(): Typography {
    val heading = LineBreak.Heading.copy(wordBreak = LineBreak.WordBreak.Phrase)
    val paragraph = LineBreak.Paragraph.copy(wordBreak = LineBreak.WordBreak.Phrase)
    val label = LineBreak.Simple.copy(wordBreak = LineBreak.WordBreak.Phrase)
    // Material's type scale adds tracking tuned for Roboto Latin (bodyLarge +0.5sp, labels up to
    // +0.5sp). On Hangul set in Noto Sans KR's full-width cells that reads as loose spacing, most
    // visibly in short settings titles, so UI styles use the fonts' own spacing.
    fun TextStyle.h() = copy(lineBreak = heading, letterSpacing = 0.sp)
    fun TextStyle.p() = copy(lineBreak = paragraph, letterSpacing = 0.sp)
    fun TextStyle.l() = copy(lineBreak = label, letterSpacing = 0.sp)
    return Typography(
        displayLarge = displayLarge.h(), displayMedium = displayMedium.h(), displaySmall = displaySmall.h(),
        headlineLarge = headlineLarge.h(), headlineMedium = headlineMedium.h(), headlineSmall = headlineSmall.h(),
        titleLarge = titleLarge.h(), titleMedium = titleMedium.h(), titleSmall = titleSmall.h(),
        bodyLarge = bodyLarge.p(), bodyMedium = bodyMedium.p(), bodySmall = bodySmall.p(),
        labelLarge = labelLarge.l(), labelMedium = labelMedium.l(), labelSmall = labelSmall.l(),
        displayLargeEmphasized = displayLargeEmphasized.h(), displayMediumEmphasized = displayMediumEmphasized.h(),
        displaySmallEmphasized = displaySmallEmphasized.h(), headlineLargeEmphasized = headlineLargeEmphasized.h(),
        headlineMediumEmphasized = headlineMediumEmphasized.h(), headlineSmallEmphasized = headlineSmallEmphasized.h(),
        titleLargeEmphasized = titleLargeEmphasized.h(), titleMediumEmphasized = titleMediumEmphasized.h(),
        titleSmallEmphasized = titleSmallEmphasized.h(), bodyLargeEmphasized = bodyLargeEmphasized.p(),
        bodyMediumEmphasized = bodyMediumEmphasized.p(), bodySmallEmphasized = bodySmallEmphasized.p(),
        labelLargeEmphasized = labelLargeEmphasized.l(), labelMediumEmphasized = labelMediumEmphasized.l(),
        labelSmallEmphasized = labelSmallEmphasized.l(),
    )
}

@Composable
fun DroidTheme(
    systemBarBackground: Color? = null,
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    val typography = remember { Typography(fontFamily = GoogleSansFontFamily).withPhraseLineBreaks() }
    // The app's own night mode (AppTheme) arrives as the configuration's uiMode.
    val dark = isSystemInDarkTheme()
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val darkIcons = systemBarBackground?.let { TerminalChromeColors(it).darkSystemIcons } ?: !dark
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = darkIcons
            isAppearanceLightNavigationBars = darkIcons
        }
    }
    CompositionLocalProvider(LocalTerminalMonospaceFontFamily provides GoogleSansCodeFontFamily) {
        MaterialExpressiveTheme(
            colorScheme = if (dark) TerminalDarkColors else TerminalLightColors,
            motionScheme = MotionScheme.expressive(),
            typography = typography,
            shapes = Shapes(),
            content = content,
        )
    }
}

/**
 * Height of the band at the top of a [SettingsPageScaffold] page (status bar plus the pinned back
 * button row) that floating-header content scrolls under. Scroll-into-view targets stay below it.
 */
internal val LocalSettingsHeaderHeight = staticCompositionLocalOf { 0.dp }

/**
 * Part of a [SettingsPageScaffold] page's bottom padding that a scrolling container moves inside
 * its scroll (see [scrollViewport]): the floating toolbar/FAB band, if any, and the navigation bar.
 * Rows then stay visible around and under the toolbar and the navigation bar's edge fade instead of
 * stopping above a blank band. Zero while the keyboard is open, so a focused field is still brought
 * into view above the toolbar.
 */
internal val LocalSettingsToolbarInset = compositionLocalOf { 0.dp }

/**
 * Viewport padding for a scrolling container in a [SettingsPageScaffold]: this padding without
 * [LocalSettingsToolbarInset]. Add that inset to the bottom of the scrolled content (after
 * `verticalScroll`, or in a `LazyColumn`'s `contentPadding`) so the last row still clears the toolbar.
 */
@Composable
@ReadOnlyComposable
internal fun PaddingValues.scrollViewport(): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(direction),
        top = calculateTopPadding(),
        end = calculateEndPadding(direction),
        bottom = (calculateBottomPadding() - LocalSettingsToolbarInset.current).coerceAtLeast(0.dp),
    )
}

/** Gap between the last scrollable content and the top of a floating toolbar or FAB. */
private val FloatingContentGap = 16.dp

/**
 * Bottom space the content must leave free: the system bar, the keyboard, and the floating
 * toolbar/FAB (whose top edge is [fabTopFromBottom] above the page bottom) plus [gap].
 * Values are in any single unit (px or dp); [fabTopFromBottom] is null without a FAB.
 */
internal fun settingsContentBottom(systemBottom: Float, imeBottom: Float, fabTopFromBottom: Float?, gap: Float): Float =
    maxOf(systemBottom, imeBottom, fabTopFromBottom?.let { it + gap } ?: 0f)

/**
 * Common settings/editor page: large collapsing title (a heading for accessibility), pinned back
 * button, page snackbar and inset handling.
 *
 * The [PaddingValues] given to [content] already include the navigation bar, the keyboard (IME)
 * and, when [floatingActionButton] draws something, the floating toolbar/FAB plus a 16dp gap,
 * so the last row is never covered. A scrolling container applies `padding.scrollViewport()` and
 * adds [LocalSettingsToolbarInset] to its scrolled content's bottom, so content scrolls visibly
 * under the floating toolbar and the navigation bar; a non-scrolling page may use `padding` as is.
 * Do not add `imePadding()` or a manual `FloatingToolbarDefaults.ContainerSize` margin.
 *
 * Snackbars appear above the floating toolbar and the keyboard. [content] and
 * [floatingActionButton] can reach them through [LocalPageSnackbar]. [snackbarMessage] is shown
 * once as an error snackbar when it changes to a non-null value, then [onSnackbarMessageShown]
 * runs (clear the message there so the same text can be reported again).
 *
 * The collapsed title scrolls away after the large title and the content runs up under the status bar
 * and the pinned back button; [LocalSettingsHeaderHeight] gives that covered band so code that scrolls
 * something into view can keep it below the button.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPageScaffold(
    title: String,
    onBack: () -> Unit,
    floatingActionButton: @Composable () -> Unit = {},
    floatingActionButtonPosition: FabPosition = FabPosition.End,
    snackbarHostState: SnackbarHostState? = null,
    snackbarMessage: String? = null,
    onSnackbarMessageShown: () -> Unit = {},
    // False for pages whose own content carries their identity (the update screen): only the back
    // button stays, and [title] is still announced to accessibility services as the pane title.
    showTitle: Boolean = true,
    // False for pages with their own lighting at the bottom edge (the update screen's glow).
    navigationBarFade: Boolean = true,
    content: @Composable (PaddingValues) -> Unit,
) {
    val ownSnackbarHost = remember { SnackbarHostState() }
    val pageSnackbar = rememberPageSnackbar(snackbarHostState ?: ownSnackbarHost)
    val currentOnShown by rememberUpdatedState(onSnackbarMessageShown)
    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let {
            pageSnackbar.showError(it)
            currentOnShown()
        }
    }
    var pageBottomPx by remember { mutableIntStateOf(0) }
    var fabTopPx by remember { mutableIntStateOf(0) }
    var fabHeightPx by remember { mutableIntStateOf(0) }
    val headerState = rememberTopAppBarState()
    val contentHeaderState = rememberTopAppBarState()
    val density = LocalDensity.current
    val fadeThreshold = with(density) { 4.dp.toPx() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        state = headerState, canScroll = { contentHeaderState.heightOffset == 0f })
    val contentScrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        state = contentHeaderState, canScroll = { headerState.collapsedFraction == 1f },
        snapAnimationSpec = null)
    val systemInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val layoutDirection = LocalLayoutDirection.current
    val topInset = with(density) { systemInsets.getTop(this).toDp() }
    val smallHeaderHeight = TopAppBarDefaults.LargeAppBarCollapsedHeight + topInset
    val contentHeaderLimit = with(density) { -smallHeaderHeight.toPx() }
    // Keep the first 4dp opaque, then fade in proportion to the remaining header space.
    val floatingFraction = ((-contentHeaderState.heightOffset - fadeThreshold) /
        (-contentHeaderLimit - fadeThreshold)).coerceIn(0f, 1f)
    SideEffect {
        contentHeaderState.heightOffsetLimit = contentHeaderLimit
        contentHeaderState.heightOffset = contentHeaderState.heightOffset.coerceIn(contentHeaderLimit, 0f)
    }
    val systemBottom = with(density) { systemInsets.getBottom(this).toDp() }
    val imeBottom = with(density) { WindowInsets.ime.getBottom(this).toDp() }
    // An unplaced (absent) FAB still reports its zero size, so a stale position is never used.
    val fabTopFromBottom = if (fabHeightPx == 0) null else with(density) { (pageBottomPx - fabTopPx).coerceAtLeast(0).toDp() }
    val contentBottom = settingsContentBottom(systemBottom.value, imeBottom.value, fabTopFromBottom?.value,
        FloatingContentGap.value).dp
    val snackbarBottom = settingsContentBottom(systemBottom.value, imeBottom.value, fabTopFromBottom?.value, 0f).dp
    // Content scrolls behind the toolbar and the navigation bar. With the keyboard open the viewport
    // keeps ending above the lifted toolbar for focused fields.
    val toolbarInset = if (imeBottom > systemBottom) 0.dp else contentBottom
    CompositionLocalProvider(LocalPageSnackbar provides pageSnackbar, LocalSettingsHeaderHeight provides smallHeaderHeight,
        LocalSettingsToolbarInset provides toolbarInset) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .onGloballyPositioned { pageBottomPx = (it.positionInRoot().y + it.size.height).roundToInt() }
        .semantics { isTraversalGroup = true; if (!showTitle) paneTitle = title }) {
        Scaffold(
            // Content moves one pixel per scroll pixel; the title fades as the large bar collapses.
            modifier = Modifier.nestedScroll(contentScrollBehavior.nestedScrollConnection)
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            // Measured so the content can reserve the toolbar's height; an empty slot measures 0.
            floatingActionButton = {
                Box(Modifier.onSizeChanged { fabHeightPx = it.height }
                    .onGloballyPositioned { fabTopPx = it.positionInRoot().y.roundToInt() }) { floatingActionButton() }
            },
            floatingActionButtonPosition = floatingActionButtonPosition,
            // Top space belongs to the two header stages, including the initial status-bar inset.
            contentWindowInsets = systemInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            topBar = {
                if (showTitle && floatingFraction < 1f) LargeTopAppBar(
                    // Material crossfades the large/small titles; extra scrolling fades the small title.
                    modifier = Modifier.graphicsLayer { alpha = 1f - floatingFraction },
                    title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() }) },
                    // Reserve space aligned with the separately pinned circular back button.
                    navigationIcon = { Spacer(Modifier.padding(horizontal = 12.dp).size(48.dp)) },
                    windowInsets = systemInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    scrollBehavior = scrollBehavior,
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = Color.Transparent,
                    ),
                ) else Spacer(Modifier.fillMaxWidth().height(smallHeaderHeight))
            },
            // Keep Surface's inherited tonal elevation from painting an opaque header backdrop.
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
            content = { padding ->
                // The keyboard is already part of the bottom padding; nested imePadding() adds nothing.
                Box(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.ime)) {
                    content(PaddingValues(
                        start = padding.calculateStartPadding(layoutDirection),
                        top = (padding.calculateTopPadding() + with(density) { contentHeaderState.heightOffset.toDp() }).coerceAtLeast(0.dp),
                        end = padding.calculateEndPadding(layoutDirection),
                        bottom = maxOf(padding.calculateBottomPadding(), contentBottom),
                    ))
                    // Full-strength edge fade above content, below the transparent bar and its title.
                    Box(Modifier.fillMaxWidth().height(smallHeaderHeight).background(Brush.verticalGradient(
                        0f to MaterialTheme.colorScheme.background,
                        0.2f to MaterialTheme.colorScheme.background.copy(alpha = 0.9f),
                        0.6f to MaterialTheme.colorScheme.background.copy(alpha = 0.38f),
                        1f to Color.Transparent,
                    )))
                    // Content scrolling behind the navigation bar fades out the same way at the bottom.
                    if (navigationBarFade && imeBottom <= systemBottom) NavigationBarEdgeFade(MaterialTheme.colorScheme.background, systemBottom,
                        Modifier.align(Alignment.BottomCenter))
                }
            },
        )
        FilledIconButton(
            onClick = onBack,
            modifier = Modifier.align(Alignment.TopStart)
                .windowInsetsPadding(systemInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 16.dp, top = 8.dp).size(48.dp)
                .graphicsLayer {
                    shape = CircleShape
                    // Material elevation level 2, introduced only as content reaches the floating button.
                    shadowElevation = with(density) { (3.dp * contentHeaderState.collapsedFraction).toPx() }
                }
                .semantics { traversalIndex = -1f },
            shape = CircleShape,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) {
            Icon(painterResource(R.drawable.ic_term_arrow_back), stringResource(R.string.back))
        }
        // Outside the Scaffold so it clears both a keyboard-lifted toolbar and the keyboard itself.
        SnackbarHost(pageSnackbar.hostState, Modifier.align(Alignment.BottomCenter)
            .windowInsetsPadding(systemInsets.only(WindowInsetsSides.Horizontal))
            .padding(bottom = snackbarBottom))
    }
    }
}

/**
 * Fade over the navigation bar for edge-to-edge scrolling content: the settings header fade
 * mirrored, opaque at the screen edge and clear at the bar's top. Draws nothing without a bar.
 */
@Composable
internal fun NavigationBarEdgeFade(color: Color, height: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    // The fade replaces the system's three-button navigation scrim, which would otherwise cover it.
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window
        if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        onDispose {
            if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = true
        }
    }
    if (height <= 0.dp) return
    Box(modifier.fillMaxWidth().height(height).background(Brush.verticalGradient(
        0f to color.copy(alpha = 0f),
        0.4f to color.copy(alpha = 0.38f),
        0.8f to color.copy(alpha = 0.9f),
        1f to color,
    )))
}

data class SessionUi(
    val id: String,
    val runtime: String,
    val title: String,
    val state: String,
    val exitCode: Int? = null,
    val hasExplicitTabTitle: Boolean = false,
    val initialTitle: String = title,
    val subtitle: String? = null,
    val profileId: String? = null,
    val launchSpec: dev.terminal.runtime.session.SessionLaunchSpec? = null,
    val pendingLaunch: Boolean = false,
    val launchRequestId: String? = null,
    val launchError: String? = null,
)

data class RuntimeChoiceUi(
    val id: String, val available: Boolean, val detail: String, val installable: Boolean = false,
    val environmentRequired: Boolean = false, val state: String = "", val progress: RootlessProgressUi? = null,
    val canCancelInstallation: Boolean = false,
)

@DrawableRes
internal fun runtimeTabIcon(runtimeId: String): Int = when (runtimeId) {
    "NATIVE" -> R.drawable.ic_runtime_native
    "ROOTLESS" -> R.drawable.ic_runtime_debian
    "ROOTLESS_UBUNTU" -> R.drawable.ic_runtime_ubuntu
    "ROOTLESS_ARCH" -> R.drawable.ic_runtime_arch
    "AVF" -> R.drawable.ic_term_memory
    else -> R.drawable.ic_term_terminal
}

internal fun runtimeTitleResource(runtimeId: String): Int = when (runtimeId) {
    "ROOTLESS" -> R.string.runtime_debian_title
    "ROOTLESS_UBUNTU" -> R.string.runtime_ubuntu_title
    "ROOTLESS_ARCH" -> R.string.runtime_arch_title
    "AVF" -> R.string.runtime_avf_title
    else -> R.string.runtime_native_title
}

@Composable
fun RenameSessionDialog(
    session: SessionUi,
    onRename: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialTitle = if (session.hasExplicitTabTitle) session.title else ""
    var draft by rememberSaveable(session.id, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initialTitle, TextRange(initialTitle.length)))
    }
    // An empty name drops the explicit name; the tab then follows its automatic title again.
    val request = sessionRenameRequest(draft.text, session.hasExplicitTabTitle)
    val showError = draft.text.isNotBlank() && request == null
    val focusRequester = remember(session.id) { FocusRequester() }
    val haptics = LocalTerminalHaptics.current
    val submit: () -> Unit = {
        request?.let {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            onRename(when (it) {
                is SessionRenameRequest.Rename -> it.title
                SessionRenameRequest.Reset -> ""
            })
        }
        Unit
    }

    LaunchedEffect(session.id) { focusRequester.requestFocus() }
    TextEntryAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.rename_session_title),
        content = {
            OutlinedTextField(
                value = draft,
                // Validation explains over-long titles; this only bounds huge pastes, which are cut, not dropped.
                onValueChange = { draft = if (it.text.length <= 256) it
                    else it.copy(text = it.text.take(256), selection = TextRange(256), composition = null) },
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                label = { Text(stringResource(R.string.rename_session_label)) },
                isError = showError,
                supportingText = {
                    Text(stringResource(if (showError) R.string.rename_session_error else R.string.term_rename_reset_hint))
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        },
        confirmButton = {
            Button(onClick = submit, shapes = ButtonDefaults.shapes(), enabled = request != null) {
                Text(stringResource(if (request == SessionRenameRequest.Reset) R.string.term_rename_reset_action
                    else R.string.rename_session_action))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun TerminalEmptyState(
    status: String?,
    error: String?,
    modifier: Modifier = Modifier,
) {
    // Only the app mark, plus connection status or the last error when present. New sessions start
    // from the session area (new session button / tab screen), so the page has no action of its own.
    // The mark uses the setup screen's quiet treatment: no surface, onSurfaceVariant at 40 %.
    // Scrolls on short or landscape windows; the caller keeps it above the toolbar sheet.
    BoxWithConstraints(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                .padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(painterResource(R.drawable.ic_notification_terminal), stringResource(R.string.empty_terminal_title),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), modifier = Modifier.size(TermLogoSize))
            // Blue marks the in-progress connection; failures use the error colour.
            status?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = TerminalStatusBlue, strokeWidth = 2.dp)
                    Text(it, color = TerminalStatusBlue, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                }
            }
            error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(16.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center)
            }
        }
    }
}

sealed interface TerminalToolbarKey {
    data class Shortcut(val value: String) : TerminalToolbarKey
    data object Control : TerminalToolbarKey
    data object Alt : TerminalToolbarKey
    data object Shift : TerminalToolbarKey
    data class KeyCode(val value: Int) : TerminalToolbarKey
    data class CodePoint(val value: Int) : TerminalToolbarKey
}

@Composable
fun RootlessSetupDialog(
    runtimeType: String,
    status: String,
    detail: String,
    running: Boolean,
    error: String?,
    onRetry: () -> Unit,
    progress: RootlessProgressUi? = null,
    onCancelInstall: (() -> Unit)? = null,
    cancelling: Boolean = false,
    cancelled: Boolean = false,
    onDismiss: () -> Unit,
) {
    RootlessInstallProgress(
        title = stringResource(R.string.rootless_installation_title, stringResource(runtimeTitleResource(runtimeType))),
        status = status, detail = detail, running = running, progress = progress,
        error = error, onCancelInstall = onCancelInstall, cancelling = cancelling, cancelled = cancelled, onRetry = onRetry,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun sessionStateLabel(state: String): String = stringResource(
    when (state) {
        "CREATED" -> R.string.session_state_created
        "RUNNING" -> R.string.session_state_running
        "EXITED" -> R.string.session_state_exited
        "PREPARING" -> R.string.avf_session_preparing_state
        "LAUNCH_FAILED" -> R.string.avf_session_failed_state
        else -> R.string.session_state_unknown
    },
)

@Composable
internal fun SettingsOverview(onBack: () -> Unit, onOpen: (SettingsSearchTarget) -> Unit, hasAvfPrivileges: Boolean,
    labsVisible: Boolean) {
    // The language category shows the current choice (including "system default"), not the options.
    val languageLabel = stringResource(dev.terminal.app.AppLanguage.selected().label)
    val context = LocalContext.current
    // Choosing the theme the configuration already shows recreates nothing, so the label is state.
    var appTheme by remember { mutableStateOf(dev.terminal.app.AppTheme.selected(context)) }
    val themeLabel = stringResource(appTheme.label)
    val onTheme: (dev.terminal.app.AppTheme) -> Unit = { theme ->
        if (theme != appTheme) { appTheme = theme; theme.apply(context) }
    }
    val rows = visibleSettingsSearchEntries(hasAvfPrivileges, dev.terminal.app.BuildConfig.DEBUG, labsVisible).map { entry ->
        val summary = when {
            entry.path.isNotEmpty() -> entry.summary?.let { stringResource(it) }.orEmpty()
            entry.target.screen == "language" -> languageLabel
            entry.target.screen == "theme" -> themeLabel
            else -> entry.summary?.let { stringResource(it) }.orEmpty()
        }
        LocalizedSettingsEntry(entry, stringResource(entry.title), summary,
            entry.path.map { stringResource(it) }.joinToString(" › "))
    }
    var query by rememberSaveable { mutableStateOf("") }
    val visibleRows = if (query.isBlank()) rows.filter { it.entry.path.isEmpty() }
        else rows.filter { it.matches(query) }
    val keyboard = LocalSoftwareKeyboardController.current
    // The search field is the first list item: it scrolls away with the page like other settings content.
    // The scaffold padding ends above the keyboard, so the last result can still be scrolled into view.
    SettingsPageScaffold(stringResource(R.string.settings), onBack) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding.scrollViewport()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
            verticalArrangement = Arrangement.spacedBy(if (query.isBlank()) 16.dp else 8.dp),
        ) {
            item(key = "search") {
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = CircleShape,
                    placeholder = { Text(stringResource(R.string.settings_search_hint)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_term_search), contentDescription = null)
                    },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }, shapes = IconButtonDefaults.shapes()) {
                                Icon(
                                    painterResource(R.drawable.ic_term_close),
                                    stringResource(R.string.settings_search_clear),
                                )
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
            }
            if (visibleRows.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.settings_search_no_results),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            } else if (query.isBlank()) {
                val groups = listOf(listOf("environments", "profiles", "workspaces"),
                    listOf("shared-folders"), listOf("language", "theme", "terminal"),
                    listOf("rootless", "avf"), listOf("labs"), listOf("diagnostics", "updates", "about"), listOf("debug"))
                    .map { screens -> visibleRows.filter { it.entry.target.screen in screens } }
                    .filter { it.isNotEmpty() }
                items(groups, key = { "group:${it.first().entry.target.screen}" }) { group ->
                    SettingsGroup {
                        group.forEach { destination -> SettingsOverviewRow(destination, onOpen, appTheme, onTheme) }
                    }
                }
            } else {
                items(visibleRows, key = { "${it.entry.target.screen}:${it.entry.title}" }) { destination ->
                    SettingsOverviewRow(destination, onOpen, appTheme, onTheme)
                }
            }
        }
    }
}

@Composable
private fun SettingsOverviewRow(destination: LocalizedSettingsEntry, onOpen: (SettingsSearchTarget) -> Unit,
    appTheme: dev.terminal.app.AppTheme, onTheme: (dev.terminal.app.AppTheme) -> Unit) {
    // Rows show only the title: no per-item description and no container behind the icon. Search
    // results keep their location path so same-named items stay distinguishable; the language and
    // theme rows keep their current choice as a trailing value.
    val isCategory = destination.entry.path.isEmpty()
    val screen = destination.entry.target.screen
    val value = destination.summary.takeIf { isCategory && (screen == "language" || screen == "theme") && it.isNotEmpty() }
    // App language and theme open their choices in place instead of a separate screen.
    val languageMenu = screen == "language"
    val themeMenu = screen == "theme" && isCategory
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    Box {
    ListItem(
        onClick = { if (languageMenu || themeMenu) menuOpen = true else onOpen(destination.entry.target) },
        supportingContent = destination.path.takeIf { it.isNotEmpty() }?.let { path -> { Text(path) } },
        leadingContent = { Icon(painterResource(destination.entry.icon), contentDescription = null, modifier = Modifier.size(24.dp)) },
        trailingContent = when {
            !isCategory -> { { SettingsChevron() } }
            value != null -> { { Text(value, style = MaterialTheme.typography.bodyMedium) } }
            else -> null
        },
        verticalAlignment = Alignment.CenterVertically,
        shapes = terminalListItemShapes(),
        colors = ListItemDefaults.colors(containerColor = settingsItemColor),
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
    ) { Text(destination.title) }
    if (languageMenu) Box(Modifier.align(Alignment.BottomEnd)) {
        val selected = dev.terminal.app.AppLanguage.selected()
        val choices = dev.terminal.app.AppLanguage.entries
        DropdownMenuPopup(expanded = menuOpen, onDismissRequest = { menuOpen = false }) { PrimarySelectionColors {
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                choices.forEachIndexed { index, language ->
                    SelectableDropdownMenuItem(selected = language == selected,
                        shapes = MenuDefaults.itemShape(index, choices.size),
                        text = { Text(stringResource(language.label)) },
                        onClick = {
                            menuOpen = false
                            if (language != selected) language.apply(context)
                        },
                        trailingContent = { if (language == selected) Icon(painterResource(R.drawable.ic_term_check), null,
                            modifier = Modifier.size(MenuDefaults.TrailingIconSize)) })
                }
            }
        } }
    }
    if (themeMenu) Box(Modifier.align(Alignment.BottomEnd)) {
        val selected = appTheme
        val choices = dev.terminal.app.AppTheme.entries
        DropdownMenuPopup(expanded = menuOpen, onDismissRequest = { menuOpen = false }) { PrimarySelectionColors {
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                choices.forEachIndexed { index, theme ->
                    SelectableDropdownMenuItem(selected = theme == selected,
                        shapes = MenuDefaults.itemShape(index, choices.size),
                        text = { Text(stringResource(theme.label)) },
                        onClick = {
                            menuOpen = false
                            onTheme(theme)
                        },
                        trailingContent = { if (theme == selected) Icon(painterResource(R.drawable.ic_term_check), null,
                            modifier = Modifier.size(MenuDefaults.TrailingIconSize)) })
                }
            }
        } }
    }
    }
}

@Composable
internal fun CrashScreen(onBack: () -> Unit, report: String, onCopy: (PageSnackbar?) -> Unit, onDelete: () -> Unit,
    canCopy: Boolean = true, deleting: Boolean = false, deleteError: String? = null, onDeleteErrorShown: () -> Unit = {},
    installFailure: Boolean = false) {
    var confirmDeletion by rememberSaveable { mutableStateOf(false) }
    // The confirmation stays open while deleting; a failure closes it and shows the page snackbar.
    var deleteSubmitted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(deleting) { if (!deleting && deleteSubmitted) { deleteSubmitted = false; confirmDeletion = false } }
    SettingsPageScaffold(
        title = stringResource(if (installFailure) R.string.install_report_title else R.string.crash_report_title),
        onBack = onBack,
        snackbarMessage = deleteError,
        onSnackbarMessageShown = onDeleteErrorShown,
        floatingActionButtonPosition = FabPosition.Center,
        floatingActionButton = {
            val snackbar = LocalPageSnackbar.current
            HorizontalFloatingToolbar(expanded = true, expandedShadowElevation = FloatingToolbarShadow) {
                FloatingToolbarAction(stringResource(R.string.copy_error), R.drawable.ic_term_content_copy,
                    enabled = canCopy && !deleting, onClick = { onCopy(snackbar) })
                FloatingToolbarSeparator()
                FloatingToolbarAction(stringResource(R.string.crash_report_delete), R.drawable.ic_term_delete,
                    enabled = canCopy && !deleting, destructive = true, onClick = { confirmDeletion = true })
            }
        },
    ) { padding ->
        // Scrolled content reserves the floating toolbar so it stays visible around the toolbar.
        Column(
            Modifier.fillMaxSize().padding(padding.scrollViewport()).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Text(stringResource(if (installFailure) R.string.install_report_intro else R.string.crash_report_intro), modifier = Modifier.padding(horizontal = 4.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer(Modifier.fillMaxWidth()) {
                Text(report, fontFamily = LocalTerminalMonospaceFontFamily.current,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (confirmDeletion) DestructiveConfirmDialog(
        title = stringResource(R.string.integ_crash_report_delete_title),
        message = stringResource(R.string.crash_report_delete_confirmation),
        confirmLabel = stringResource(R.string.delete),
        onConfirm = { deleteSubmitted = true; onDelete() },
        onDismiss = { confirmDeletion = false },
        inProgress = deleting,
        confirmEnabled = canCopy,
    )
}
