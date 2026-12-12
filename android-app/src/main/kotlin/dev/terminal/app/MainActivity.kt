@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app

import android.Manifest
import androidx.annotation.StringRes
import android.content.pm.PackageManager
import android.os.Build
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import org.json.JSONArray
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.terminal.view.TerminalView
import dev.terminal.app.ui.termFormingGlow
import dev.terminal.app.ui.TerminalToolbar
import dev.terminal.app.ui.TerminalSessionBar
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import dev.terminal.app.ui.TabSwitcherScreen
import dev.terminal.app.ui.TabOverview
import dev.terminal.app.ui.FloatingSessionBar
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.layout.onSizeChanged
import dev.terminal.app.ui.TwoFingerSwipe
import dev.terminal.app.ui.sessionBarHeight
import dev.terminal.app.ui.twoFingerVerticalSwipe
import dev.terminal.app.ui.TerminalToolbarLayout
import dev.terminal.app.ui.ToolbarHotkeys
import dev.terminal.app.ui.ToolbarHistoryTool
import androidx.compose.foundation.layout.BoxWithConstraints
import dev.terminal.app.ui.RootlessSetupDialog
import dev.terminal.app.ui.RootlessProgressUi
import dev.terminal.app.ui.RenameSessionDialog
import dev.terminal.app.ui.RuntimeChoiceUi
import dev.terminal.app.ui.TerminalPaneState
import dev.terminal.app.ui.SplitDirection
import dev.terminal.app.ui.KEY_TERMINAL_LAYOUTS
import dev.terminal.app.ui.encodeTerminalLayouts
import dev.terminal.app.ui.parseTerminalLayouts
import dev.terminal.app.ui.reconcileWorkspaceLayouts
import dev.terminal.app.ui.SessionUi
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.ToolbarSessionsTool
import dev.terminal.app.ui.TerminalEmptyState
import dev.terminal.app.ui.TerminalHapticPreferences
import dev.terminal.app.ui.TerminalToolbarKey
import dev.terminal.app.ui.rootlessRuntimeIds
import dev.terminal.app.ui.runtimeTitleResource
import dev.terminal.app.ui.parseRuntimeChoices
import dev.terminal.app.ui.KEY_SESSION_TAB_ORDER
import dev.terminal.app.ui.orderSessionTabs
import dev.terminal.app.ui.parseSessionTabOrder
import dev.terminal.app.ui.parseSessions
import dev.terminal.app.ui.sessionWithDisplayTitles
import dev.terminal.app.ui.failSessionTermination
import dev.terminal.app.ui.reconcileSessionTabs
import dev.terminal.app.ui.requestSessionTermination
import dev.terminal.app.ui.validatedSessionTitle
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.ipc.IRuntimeChangeListener
import dev.terminal.runtime.ipc.IRuntimeStateListener
import dev.terminal.runtime.lifecycle.VmRuntimeService
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import dev.terminal.app.ui.ProfileInstallationState
import dev.terminal.app.ui.ProfileInstallationStatus
import dev.terminal.app.ui.ProfileInstallationDialog

/** Compose console projection. Runtime and shell ownership stay in :vmhost. */
import android.content.ActivityNotFoundException
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Looper
import android.util.TypedValue
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import dev.terminal.app.ui.AvfImageInstallationUi
import dev.terminal.app.ui.AvfSessionLaunchPane
import dev.terminal.app.ui.LocalTerminalHaptics
import dev.terminal.app.ui.TerminalChromeColors
import dev.terminal.app.ui.TerminalDarkColors
import dev.terminal.app.ui.TerminalLightColors
import androidx.compose.foundation.isSystemInDarkTheme
import dev.terminal.app.ui.TerminalSheetBackdrop
import dev.terminal.app.ui.ToolbarTaskCompletion
import dev.terminal.app.ui.WorkspaceMoveDialog
import dev.terminal.app.ui.DestructiveConfirmDialog
import dev.terminal.app.ui.LocalPageSnackbar
import dev.terminal.app.ui.ProfileStatusFailure
import dev.terminal.app.ui.TerminalStatusChip
import dev.terminal.app.ui.ToolbarHeightReporter
import dev.terminal.app.ui.aboveBottomInset
import dev.terminal.app.ui.classifyProfileStatusFailure
import dev.terminal.app.ui.parseRootlessProgress
import dev.terminal.app.ui.profileStatusFailureMessage
import dev.terminal.app.ui.rememberPageSnackbar
import dev.terminal.app.ui.rootlessProgressJson
import dev.terminal.app.ui.runtimeOperationLabel
import dev.terminal.app.ui.userFacingMessage
import dev.terminal.app.ui.workspaceFilterName
import dev.terminal.app.ui.avfLaunchTab
import dev.terminal.app.ui.avfLaunchTabReplacements
import dev.terminal.runtime.image.AvfImageInstallMonitor
import dev.terminal.runtime.image.AvfImageInstallSnapshot
import dev.terminal.runtime.lifecycle.BoundedCallbackQueue
import dev.terminal.runtime.lifecycle.RuntimeOperations
import dev.terminal.runtime.lifecycle.ReconnectBackoff
import dev.terminal.runtime.notifications.SessionNotificationSettings
import dev.terminal.runtime.rootless.RootlessPhase
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.SessionLaunchSpec
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.workspace.Workspace
import dev.terminal.runtime.workspace.WorkspaceLaunch
import dev.terminal.runtime.workspace.WorkspaceRegistry
import org.json.JSONObject

class MainActivity : TerminalActivity() {
    private var sessions by mutableStateOf(emptyList<SessionUi>())
    private var workspaceState by mutableStateOf(WorkspaceRegistry.State())
    private var workspaceMoveSession by mutableStateOf<SessionUi?>(null)
    private val avfLaunches = AvfLaunchRequests()
    private var selectedLaunchWorkspace: String? = null
    private var workspaceStartupQueue by mutableStateOf(emptyList<WorkspaceStartupLaunch>())
    private var workspaceStartupConnected by mutableStateOf(false)

    private fun queueWorkspaceStartups(state: WorkspaceRegistry.State) {
        val pending = workspaceStartupQueue.mapTo(mutableSetOf()) { it.workspaceId }
        avfLaunches.unconfirmed.mapNotNullTo(pending) { avfLaunches.workspaces[it.launchRequestId] }
        if (profileLaunchToCheck != null || profileInstallToConfirm != null || profileInstallationToLaunch != null || rootlessInstallInFlight) {
            selectedLaunchWorkspace?.let(pending::add)
        }
        pending += resolvingStartupWorkspaces
        val launches = state.startupLaunches(pending)
        if (launches.isEmpty()) return
        val generation = bindingGeneration
        resolvingStartupWorkspaces += state.selected
        refreshProfiles { loaded ->
            if (generation != bindingGeneration) {
                resolvingStartupWorkspaces -= state.selected
                return@refreshProfiles
            }
            lifecycleScope.launch {
                // Resolving takes the cross-process registry lock; keep it off the main thread.
                val requests = withContext(Dispatchers.IO) {
                    launches.map { launch ->
                        val profile = loaded.firstOrNull { it.id == launch.profileId }
                            ?: return@map Result.failure(MissingWorkspaceProfile())
                        runCatching { WorkspaceStartupLaunch(state.selected, launch.resolve(profile, sessionProfiles::resolve)) }
                    }
                }
                resolvingStartupWorkspaces -= state.selected
                if (generation != bindingGeneration) return@launch
                requests.forEach { result ->
                    result.exceptionOrNull()?.let { error ->
                        feedbackMessage = if (error is MissingWorkspaceProfile) getString(R.string.workspace_profile_missing)
                            else userFacingMessage(error, R.string.term_workspace_launch_failed)
                    }
                }
                workspaceStartupQueue = workspaceStartupQueue + requests.mapNotNull { it.getOrNull() }
            }
        }
    }
    private class MissingWorkspaceProfile : Exception()
    /** Workspaces whose startup launches are being resolved off the main thread. */
    private val resolvingStartupWorkspaces = mutableSetOf<String>()
    private fun runWorkspaceStartups() {
        if (!workspaceSessionStateKnown) return
        safeRuntimeCall { service ->
            val state = WorkspaceRegistry.State.parse(service.workspacesJson)
            if (state.workspaces.none { it.id == state.selected && !it.temporary } ||
                sessions.any { workspaceIncludes(it, state) }) return@safeRuntimeCall
            // Default sessions start only in an empty Workspace; like a new tab, they get the screen.
            hideSessionBarAfterNewTab = true
            queueWorkspaceStartups(state)
        }
    }
    private fun workspaceIncludes(session: SessionUi): Boolean = workspaceIncludes(session, workspaceState)
    private fun workspaceIncludes(session: SessionUi, state: WorkspaceRegistry.State): Boolean {
        val pendingWorkspace = if (session.pendingLaunch) avfLaunches.workspaces[session.launchRequestId] else null
        return if (pendingWorkspace != null) when (state.selected) {
            "all" -> true
            "unassigned" -> false
            else -> state.selected == pendingWorkspace
        } else state.includes(session.id)
    }
    private fun applyWorkspaces(result: Result<WorkspaceRegistry.State>) {
        result.onSuccess { workspaceState = it }
            .onFailure { feedbackMessage = userFacingMessage(it, R.string.term_workspaces_load_failed) }
    }
    /** Reads the workspace registry on [Dispatchers.IO]; [then] runs on the main thread. */
    private fun refreshWorkspacesAsync(then: () -> Unit = {}) {
        val service = runtime ?: return
        val generation = bindingGeneration
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { WorkspaceRegistry.State.parse(service.workspacesJson) }
            }
            if (generation != bindingGeneration) return@launch
            applyWorkspaces(result)
            then()
        }
    }
    private var runtimeChoicesRequest = 0L
    private var runtimeChoicesApplied = 0L
    /** Reads runtime status on [Dispatchers.IO]; a newer request's result always wins. */
    private fun refreshRuntimeChoices(onFailure: () -> Unit = {}) {
        val service = runtime ?: return
        val generation = bindingGeneration
        val ticket = ++runtimeChoicesRequest
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { service.runtimeStatusJson } }
            if (generation != bindingGeneration || ticket < runtimeChoicesApplied) return@launch
            result.onSuccess { json ->
                runtimeChoicesApplied = ticket
                updateRuntimeChoices(json)
            }.onFailure { onFailure() }
        }
    }
    /**
     * Runs a workspace registry mutation and the following registry read in order on [workspaceCalls];
     * [onSuccess] receives the updated registry on the main thread when the service reported no error.
     */
    private fun workspaceMutation(onSuccess: (WorkspaceRegistry.State) -> Unit = {}, action: (IRuntimeService) -> String) {
        runtimeRetry.reset()
        val service = runtime ?: return reportRuntimeUnavailable()
        val generation = bindingGeneration
        lifecycleScope.launch {
            val result = withContext(workspaceCalls) {
                runCatching { action(service) to WorkspaceRegistry.State.parse(service.workspacesJson) }
            }
            if (generation != bindingGeneration) return@launch
            result.onSuccess { (error, state) ->
                workspaceState = state
                if (error.isNotEmpty()) feedbackMessage = error else onSuccess(state)
                selectVisibleWorkspaceSession()
            }.onFailure {
                feedbackMessage = userFacingMessage(it, R.string.term_workspace_change_failed)
                handleRuntimeDisconnect()
            }
        }
    }
    /** Selecting a Workspace never starts its startup launches; only Run default sessions does. */
    private fun selectWorkspaceFilter(filter: String) {
        rememberWorkspaceLayout()
        workspaceMutation { service -> service.selectWorkspace(filter) }
    }
    private fun selectVisibleWorkspaceSession(preferred: String? = null) {
        if (!workspaceSessionStateKnown) return
        val visible = sessions.filter(::workspaceIncludes)
        val target = workspaceState.selected
        if (layoutWorkspaceId != target) {
            panelRenderers.keys.forEach { it.saveSessionScrollPosition() }
            rememberWorkspaceLayout()
        }
        workspaceLayouts = reconcileWorkspaceLayouts(workspaceLayouts, sessions, workspaceState)
        val seed = if (layoutWorkspaceId == target) paneState else workspaceLayouts[target]
            ?: TerminalPaneState(first = preferred ?: activeSessionId)
        val restoring = layoutWorkspaceId != target
        layoutWorkspaceId = target
        val candidates = if (restoring) visible.filter { it.pendingLaunch || it.state == "RUNNING" } else visible
        applyPaneState(seed.reconcile(candidates, workspaceState.memberships, preferred))
        ensureVisibleSessionMirrors()
    }
    private var runtimeSessionRows = emptyList<SessionUi>()
    private var sessionTabOrder = emptyList<String>()
    private var profiles by mutableStateOf(emptyList<SessionProfile>())
    private var profileEnvironments by mutableStateOf(emptyMap<EnvironmentId, Environment>())
    private var profileInstallationStatuses by mutableStateOf(emptyMap<EnvironmentId, ProfileInstallationStatus>())
    private var profileLaunchToCheck by mutableStateOf<SessionLaunchSpec?>(null)
    private var profileLaunchCheckRevision by mutableStateOf(0L)
    private var profileInstallToConfirm by mutableStateOf<SessionLaunchSpec?>(null)
    private var profileInstallationToLaunch by mutableStateOf<SessionLaunchSpec?>(null)
    private var rootlessLaunchSpec: SessionLaunchSpec? = null
    private fun selectProfile(profile: SessionProfile) {
        selectLaunchSpec(sessionProfiles.resolve(profile))
    }
    private fun selectWorkspaceLaunch(launch: WorkspaceLaunch) {
        val profile = profiles.firstOrNull { it.id == launch.profileId }
        if (profile == null) { feedbackMessage = getString(R.string.workspace_profile_missing); return }
        runCatching { selectLaunchSpec(launch.resolve(profile, sessionProfiles::resolve)) }
            .onFailure { feedbackMessage = userFacingMessage(it, R.string.term_workspace_launch_failed) }
    }
    private fun selectLaunchSpec(spec: SessionLaunchSpec,
        workspaceId: String? = workspaceState.selected.takeUnless { it in setOf("all", "unassigned") },
        workspaceStartup: Boolean = false) {
        if (!workspaceStartup) workspaceStartupQueue = emptyList()
        runtimeError = null
        selectedLaunchWorkspace = workspaceId
        sessionProfilePickerVisible = false
        profileInstallToConfirm = null
        profileLaunchToCheck = null
        profileLaunchCheckRevision += 1
        if (spec.runtime == SessionRuntime.NATIVE) createSession(spec)
        else if (rootlessInstallInFlight && rootlessLaunchSpec?.environmentId == spec.environmentId) rootlessVisible = true
        else profileLaunchToCheck = spec
    }

    private fun launchCheckedProfile(spec: SessionLaunchSpec, status: ProfileInstallationStatus) {
        when (status.state) {
            ProfileInstallationState.MISSING -> profileInstallToConfirm = spec
            ProfileInstallationState.INSTALLED, ProfileInstallationState.INSTALLING -> {
                if (spec.runtime.wireName in rootlessRuntimeIds && !status.available) {
                    showRootlessProfilePreparation(spec, installationApproved = false)
                } else createSession(spec)
            }
            else -> feedbackMessage = getString(R.string.profile_installation_unknown)
        }
    }

    private fun approveProfileInstallation() {
        val spec = profileInstallToConfirm ?: return
        profileInstallToConfirm = null
        profileInstallationToLaunch = spec
    }

    private fun showRootlessProfilePreparation(spec: SessionLaunchSpec, installationApproved: Boolean) {
        if (rootlessLaunchSpec?.environmentId != spec.environmentId) rootlessInstallInFlight = false
        rootlessLaunchSpec = spec
        rootlessInstallRuntime = spec.runtime.wireName
        rootlessVisible = true
        beginRootlessInstall(installationApproved)
    }
    private var notificationSessionId: String? = null
    private var paneState by mutableStateOf(TerminalPaneState())
    private val activeSessionId get() = paneState.focusedSessionId
    private var workspaceLayouts = emptyMap<String, TerminalPaneState>()
    private var layoutWorkspaceId: String? = null
    private var ignoreInitialRuntimeFocus = false
    /** Runtime binding as shown to the user; never an error text. */
    private enum class RuntimeConnection { Connected, Connecting, Reconnecting }
    private var runtimeConnection by mutableStateOf(RuntimeConnection.Connecting)
    /** The last operation failure, shown in the empty state until the next launch or session. */
    private var runtimeError by mutableStateOf<String?>(null)
    /** Start time (elapsed realtime) of each AVF launch request created here. */
    private val avfLaunchStartedAt = mutableMapOf<String, Long>()
    /** AVF launch requests the user cancelled after the runtime received them; their results are dismissed. */
    private val cancelledAvfLaunches = mutableSetOf<String>()
    private val cancelCleanupRequested = mutableSetOf<String>()
    /**
     * Cancelled requests not yet confirmed by a snapshot of the current binding (restored from an
     * earlier Activity or a lost connection); the first snapshot forgets those it no longer reports.
     */
    private val unverifiedCancelledAvfLaunches = mutableSetOf<String>()
    /** Workspace registry calls take a cross-process lock; run them in order, off the main thread. */
    private val workspaceCalls: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var feedbackMessage by mutableStateOf<String?>(null)
    private var sessionProfilePickerVisible by mutableStateOf(false)
    private var avfLaunchFailure by mutableStateOf<String?>(null)
    private var pendingRename by mutableStateOf<SessionUi?>(null)
    private var pendingTermination by mutableStateOf<SessionUi?>(null)
    private data class WorkspaceTerminationRequest(val filter: String, val sessionIds: List<String>)
    private var pendingWorkspaceTermination by mutableStateOf<WorkspaceTerminationRequest?>(null)
    private var terminatingSessionIds by mutableStateOf(emptySet<String>())
    private var rootlessVisible by mutableStateOf(false)
    private var rootlessRunning by mutableStateOf(false)
    private var rootlessCanCancel by mutableStateOf(false)
    private var rootlessCancelling by mutableStateOf(false)
    private var rootlessStatus by mutableStateOf("")
    private var rootlessProgress by mutableStateOf<RootlessProgressUi?>(null)
    private var avfImageInstallations by mutableStateOf(emptyList<AvfImageInstallSnapshot>())
    private var rootlessDetail by mutableStateOf("")
    private var rootlessError by mutableStateOf<String?>(null)
    private var hotkeyLayout by mutableStateOf(HotkeyLayout())
    private var toolbarConfig by mutableStateOf(ToolbarConfig())
    private var controlPressed by mutableStateOf(false)
    private var altPressed by mutableStateOf(false)
    private var shiftPressed by mutableStateOf(false)
    private var terminalChromeColors by mutableStateOf(TerminalChromeColors(Color.Black))
    private val terminalSheetBackdrop = TerminalSheetBackdrop()
    private var followTuiBackground = false
    private inner class PanelRenderer(val view: TerminalView) {
        var paletteSessionId: String? = null
        /** The shown session renders its light-mode palette, so the toolbar and session area turn light. */
        var lightChrome = false
        val transition = TerminalPaletteTransition(followTuiBackground = { followTuiBackground }, lightChrome = { lightChrome }) { colors ->
            terminalSheetBackdrop.update(view, colors.background)
            terminalPaneLayout?.setPaneBackground(view, colors.background.toArgb())
            if (terminalView === view) terminalChromeColors = colors
        }
        val updateChrome = object : Runnable {
            override fun run() {
                mainHandler.removeCallbacks(this)
                val delay = view.currentSession?.emulator?.synchronizedOutputDelayMillis ?: return
                if (delay > 0) mainHandler.postDelayed(this, delay)
                else transition.update(view)
            }
        }
    }
    private val panelRenderers = mutableMapOf<TerminalView, PanelRenderer>()
    private var terminalPaddingDp by mutableStateOf(TerminalAppearance.DEFAULT_PADDING_DP)
    private var applicationTerminalTitles by mutableStateOf(emptyMap<String, String>())
    private var toolbarSheetMode by mutableStateOf(ToolbarSheetMode.Default)
    /** Floating session controls; hidden only by a two-finger swipe over an open session. */
    private var sessionBarVisible by mutableStateOf(true)
    /** Floating tabs show only icons and buttons; double tapping the active tab toggles it. */
    private var sessionTabsCollapsed by mutableStateOf(false)
    /** Full-screen tab overview opened from the tab switcher button. */
    private var tabSwitcherVisible by mutableStateOf(false)
    /**
     * A tab created from the overview, or the first sessions of an empty filter (its new-session
     * menu or default sessions), hide the floating controls once their terminal shows.
     */
    private var hideSessionBarAfterNewTab by mutableStateOf(false)
    private var sessionAreaPinned by mutableStateOf(false)

    @Volatile private var runtime: IRuntimeService? = null
    private var bound = false
    private var bindingRequested = false
    private var activityStarted = false
    private var activityResumed = false
    private var taskCompletions by mutableStateOf(emptyList<ToolbarTaskCompletion>())
    private var taskCompletionVisible by mutableStateOf(false)
    private var toolbarInputActive by mutableStateOf(false)
    private var rootlessInstallRuntime by mutableStateOf("ROOTLESS")
    private var rootlessInstallInFlight by mutableStateOf(false)
    private var rootlessSessionsBeforeInstall = emptySet<String>()
    private var terminalPaneLayout: TerminalPaneLayout? = null
    private val terminalView: TerminalView? get() {
        val session = activeSessionId?.let { terminalSessions[it] } ?: return null
        return terminalPaneLayout?.terminal(paneState.focusedPaneIndex)?.takeIf { it.currentSession === session }
    }
    internal fun focusedTerminalView(): TerminalView? = terminalView
    private var keyboardRequested = false
    @Volatile private var bindingGeneration = 0L
    private var lastSessionRevision = -1L
    private var workspaceSessionStateKnown by mutableStateOf(false)
    private var listener: IRuntimeStateListener? = null
    private val mainHandler by lazy { Handler(mainLooper) }
    /** Profile-picker status reads: conflated, consumed by one loop, so at most one read is in flight. */
    private val profileStatusRefreshes = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val softwareChangeSubscription by lazy {
        RuntimeChangeSubscription<IRuntimeService, IRuntimeChangeListener>(IRuntimeChangeListener.TOPIC_ENVIRONMENT_SOFTWARE,
            newListener = { deliver -> object : IRuntimeChangeListener.Stub() {
                override fun onStateChanged(topics: Int) = deliver(topics)
            } },
            register = { service, topics, listener -> service.registerChangeListener(topics, listener) },
            unregister = { service, listener -> service.unregisterChangeListener(listener) },
            background = RuntimeCalls::execute, main = { mainHandler.post(it) },
            onChanged = { profileStatusRefreshes.trySend(Unit) })
    }

    /**
     * Queues unregistration behind any pending registration on [RuntimeCalls], so a screen that
     * stops while connecting never leaves its observers registered. Never blocks the main thread.
     */
    private fun releaseRuntimeListeners(service: IRuntimeService?) {
        softwareChangeSubscription.disconnect()
        val current = listener ?: return
        service ?: return
        RuntimeCalls.execute { runCatching { service.unregisterListener(current) } }
    }
    private val terminalStore by lazy { (application as TerminalApplication).terminalSessions }
    /** Stateless facade over the profile registry; one instance serves the whole Activity. */
    private val sessionProfiles by lazy { SessionProfiles(this) }
    private val terminalSessions get() = terminalStore.sessions
    private lateinit var terminalInputCallbacks: TerminalInputCallbacks
    private val terminalModifiers = TerminalModifierState()

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) feedbackMessage = getString(R.string.notification_permission_denied)
    }

    private fun createRuntimeListener(generation: Long) = object : IRuntimeStateListener.Stub() {
        override fun onSessionTaskCompletionsChanged(completionsJson: String) = runOnUiThread {
            if (generation == bindingGeneration) {
                val pending = JSONArray(completionsJson)
                taskCompletions = List(pending.length()) { index ->
                    val item = pending.getJSONObject(index)
                    ToolbarTaskCompletion(item.getLong("id"), item.getString("title"),
                        if (item.isNull("exitCode")) null else item.getInt("exitCode"),
                        item.optString("sessionId").ifEmpty { null })
                }
            }
        }
        override fun onRuntimeChoicesChanged() = runOnUiThread {
            if (generation == bindingGeneration) refreshRuntimeChoices()
        }

        override fun onSessionFocusRequested(sessionId: String) = runOnUiThread {
            if (generation == bindingGeneration) {
                if (avfLaunches.focusHandoffs.remove(sessionId) && activeSessionId != sessionId) return@runOnUiThread
                if (ignoreInitialRuntimeFocus) ignoreInitialRuntimeFocus = false
                else if (workspaceState.includes(sessionId)) attach(sessionId)
            }
        }
        override fun onSessionsChanged(revision: Long, sessionsJson: String) {
            // Binder thread: read the matching workspace registry here, never on the main thread.
            val service = runtime
            val workspaces = if (generation == bindingGeneration && service != null) runCatching {
                WorkspaceRegistry.State.parse(service.workspacesJson)
            } else null
            runOnUiThread {
                if (generation == bindingGeneration) {
                    prefetchedWorkspaces = workspaces
                    renderSessions(revision, sessionsJson)
                }
            }
        }

        override fun onTerminalOutput(sessionId: String, bytes: ByteArray, replay: Boolean) = Unit

        override fun onSessionExited(sessionId: String, exitCode: Int) = runOnUiThread {
            if (generation == bindingGeneration) {
                runtimeSessionRows = runtimeSessionRows.map { if (it.id == sessionId) it.copy(state = "EXITED", exitCode = exitCode) else it }
                renderSessionProjection()
            }
        }

        override fun onSessionTerminationFailed(sessionId: String, message: String) = runOnUiThread {
            if (generation == bindingGeneration) {
                terminatingSessionIds = failSessionTermination(terminatingSessionIds, sessionId)
                // A cancelled AVF launch whose result could not be closed becomes visible again.
                runtimeSessionRows.firstOrNull { it.id == sessionId }?.launchRequestId
                    ?.takeIf { it in cancelledAvfLaunches }?.let { requestId ->
                        cancelledAvfLaunches -= requestId
                        cancelCleanupRequested -= requestId
                        persistAvfCancellations()
                        renderSessionProjection()
                    }
                val feedback = getString(R.string.operation_failed, getString(R.string.terminate),
                    message.ifBlank { getString(R.string.term_terminate_failed) })
                runtimeError = feedback
                feedbackMessage = feedback
            }
        }

        override fun onRootlessProgress(runtimeType: String, phase: String, detail: String) = runOnUiThread {
            if (generation != bindingGeneration) return@runOnUiThread
            val storageId = rootlessLaunchSpec?.storageId ?: "legacy"
            val progressKey = if (storageId == "legacy") rootlessInstallRuntime else "$rootlessInstallRuntime:$storageId"
            if (runtimeType != progressKey) return@runOnUiThread
            if (phase == RootlessPhase.CANCELLED.displayName) {
                rootlessRunning = false
                rootlessCanCancel = false
                rootlessCancelling = false
                rootlessInstallInFlight = false
                rootlessStatus = getString(R.string.install_cancelled)
                rootlessDetail = detail
                rootlessError = null
                rootlessProgress = rootlessProgress?.copy(phase = "CANCELLED", label = rootlessStatus,
                    detail = detail, fraction = null, completedBytes = null, totalBytes = null,
                    finishedAtElapsedMs = SystemClock.elapsedRealtime())
                return@runOnUiThread
            }
            if (rootlessLaunchSpec?.storageId?.let { it != "legacy" } == true) {
                rootlessCanCancel = phase != RootlessPhase.READY.displayName
                rootlessStatus = phase
                rootlessDetail = detail
                return@runOnUiThread
            }
            refreshRuntimeChoices(onFailure = {
                rootlessStatus = phase
                rootlessDetail = detail
            })
        }

        override fun onOperationError(operation: String, message: String) = runOnUiThread {
            if (generation != bindingGeneration) return@runOnUiThread
            if (operation == BoundedCallbackQueue.RESYNC_REQUIRED) {
                handleRuntimeDisconnect()
                return@runOnUiThread
            }
            val operationCode = operation.substringBefore(':')
            if (operationCode == RuntimeOperations.SESSION_CREATE &&
                operation.substringAfter(':', "").substringBefore(':') == "AVF") {
                val requestId = operation.split(':').getOrNull(3)
                    // Search the unfiltered rows so a cancelled launch's failure is matched and dismissed.
                    ?: (runtimeSessionRows + avfLaunches.unconfirmed)
                        .lastOrNull { it.runtime == "AVF" && it.pendingLaunch && it.launchError == message }
                        ?.let { it.launchRequestId ?: it.id }
                // A launch the user cancelled is dismissed silently.
                if (requestId != null && requestId in cancelledAvfLaunches) return@runOnUiThread
                showAvfLaunchFailure(message, requestId)
                return@runOnUiThread
            }
            // Codes are localized; the service sends other operation names as readable text.
            val operationName = runtimeOperationLabel(operationCode)?.let { getString(it) } ?: operationCode
            val feedback = getString(R.string.operation_failed, operationName,
                message.ifBlank { getString(R.string.base_error_generic) })
            runtimeError = feedback
            feedbackMessage = feedback
            if ((rootlessInstallInFlight || rootlessVisible) && operation.substringAfter(':', "").substringBefore(':') == rootlessInstallRuntime &&
                operation.substringAfter(':', "").substringAfter(':', "legacy") == (rootlessLaunchSpec?.storageId ?: "legacy")) {
                rootlessInstallInFlight = false
                rootlessRunning = false
                rootlessStatus = getString(R.string.rootless_install_failed)
                rootlessError = message
                rootlessVisible = true
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (!activityStarted) {
                runCatching { unbindService(this) }
                bindingRequested = false
                return
            }
            runtimeRetry.reset()
            val connected = IRuntimeService.Stub.asInterface(service)
            runtime = connected
            bound = true
            workspaceStartupConnected = true
            val currentListener = checkNotNull(listener)
            val notificationTarget = notificationSessionId
            ignoreInitialRuntimeFocus = notificationTarget == null && activeSessionId != null
            val connectedGeneration = bindingGeneration
            // The connect sequence runs on the serial runtime-call thread; registration waits for the
            // runtime's session registry. Main-thread ordering is preserved by posting: the Workspace
            // state is posted before registration starts, every replayed callback is posted (via
            // runOnUiThread) before registerListener returns, and the completion is posted last.
            RuntimeCalls.execute {
                // The runtime registry retains the selected Workspace across UI lifetime.
                // Apply it before listener replay; ordinary app entry must not reset it.
                val workspaces = runCatching { WorkspaceRegistry.State.parse(connected.workspacesJson) }
                mainHandler.post { if (connectedGeneration == bindingGeneration) applyWorkspaces(workspaces) }
                val connectedState = runCatching {
                    connected.registerListener(currentListener)
                    connected.runtimeStatusJson
                }
                mainHandler.post {
                    if (connectedGeneration != bindingGeneration) return@post
                    connectedState.onSuccess { runtimeStatus ->
                        // Registration also replayed the service's last focused tab; those initial
                        // callbacks have drained before this runnable.
                        ignoreInitialRuntimeFocus = false
                        updateSessionNotificationFocus()
                        // An explicit notification target wins after the replay.
                        if (notificationTarget != null && sessions.any { it.id == notificationTarget }) {
                            notificationSessionId = null
                            attach(notificationTarget)
                        }
                        softwareChangeSubscription.connect(connected)
                        updateRuntimeChoices(runtimeStatus)
                        runtimeConnection = RuntimeConnection.Connected
                        runtimeError = null
                        submitPendingAvfLaunches()
                        handleLaunchIntent(intent)
                    }.onFailure { handleRuntimeDisconnect() }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            handleRuntimeDisconnect()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("terminal-toolbar-mode", toolbarSheetMode.name)
        outState.putBoolean("session-bar-visible", sessionBarVisible)
        outState.putBoolean("tab-switcher-visible", tabSwitcherVisible)
        rememberWorkspaceLayout()
        outState.putString(KEY_TERMINAL_LAYOUTS, encodeTerminalLayouts(workspaceLayouts))
        activeSessionId?.let { outState.putString("active-session", it) }
        workspaceMoveSession?.let {
            outState.putString("workspace-move-session", it.id)
            outState.putString("workspace-move-title", it.title)
        }
        rootlessLaunchSpec?.let { outState.putString("pending-rootless-profile-launch", it.toJson().toString()) }
        outState.putBoolean("rootless-launch-in-flight", rootlessInstallInFlight)
        outState.putStringArrayList("rootless-sessions-before-install", ArrayList(rootlessSessionsBeforeInstall))
        profileLaunchToCheck?.let { outState.putString("profile-installation-check", it.toJson().toString()) }
        profileInstallToConfirm?.let { outState.putString("profile-installation-confirm", it.toJson().toString()) }
        profileInstallationToLaunch?.let { outState.putString("profile-installation-approved", it.toJson().toString()) }
        notificationSessionId?.let { outState.putString("notification-target", it) }
        avfLaunches.save(outState)
        outState.putString("avf-launch-failure", avfLaunchFailure)
        outState.putString("launch-workspace", selectedLaunchWorkspace)
        outState.putString("workspace-startup-queue", encodeWorkspaceStartupLaunches(workspaceStartupQueue))
        saveTransientState(outState)
        super.onSaveInstanceState(outState)
    }

    /** Open dialogs, confirmations, install progress and latched modifiers survive recreation and process death. */
    private fun saveTransientState(outState: Bundle) {
        pendingRename?.let {
            outState.putString("pending-rename", it.id)
            outState.putString("pending-rename-title", it.title)
            outState.putBoolean("pending-rename-explicit", it.hasExplicitTabTitle)
        }
        pendingTermination?.let {
            outState.putString("pending-termination", it.id)
            outState.putString("pending-termination-title", it.title)
        }
        pendingWorkspaceTermination?.let {
            outState.putString("pending-workspace-termination", it.filter)
            outState.putStringArrayList("pending-workspace-termination-ids", ArrayList(it.sessionIds))
        }
        outState.putBoolean("session-profile-picker-visible", sessionProfilePickerVisible)
        outState.putBoolean("rootless-visible", rootlessVisible)
        outState.putBoolean("rootless-running", rootlessRunning)
        outState.putBoolean("rootless-can-cancel", rootlessCanCancel)
        outState.putBoolean("rootless-cancelling", rootlessCancelling)
        outState.putString("rootless-install-runtime", rootlessInstallRuntime)
        outState.putString("rootless-status", rootlessStatus)
        outState.putString("rootless-detail", rootlessDetail)
        outState.putString("rootless-error", rootlessError)
        rootlessProgress?.let { outState.putString("rootless-progress", rootlessProgressJson(it).toString()) }
        outState.putBooleanArray("terminal-modifiers", booleanArrayOf(terminalModifiers.controlPressed,
            terminalModifiers.altPressed, terminalModifiers.shiftPressed))
        outState.putString("avf-launch-started", JSONObject().apply {
            avfLaunchStartedAt.forEach { (id, started) -> put(id, started) }
        }.toString())
        outState.putStringArrayList("avf-launch-cancelled", ArrayList(cancelledAvfLaunches))
    }

    private fun restoreTransientState(saved: Bundle) {
        pendingRename = saved.getString("pending-rename")?.let { id ->
            SessionUi(id, "", saved.getString("pending-rename-title").orEmpty(), "UNKNOWN",
                hasExplicitTabTitle = saved.getBoolean("pending-rename-explicit"))
        }
        pendingTermination = saved.getString("pending-termination")?.let { id ->
            SessionUi(id, "", saved.getString("pending-termination-title").orEmpty(), "UNKNOWN")
        }
        pendingWorkspaceTermination = saved.getString("pending-workspace-termination")?.let { filter ->
            WorkspaceTerminationRequest(filter, saved.getStringArrayList("pending-workspace-termination-ids").orEmpty())
        }
        sessionProfilePickerVisible = saved.getBoolean("session-profile-picker-visible")
        rootlessVisible = saved.getBoolean("rootless-visible")
        rootlessRunning = saved.getBoolean("rootless-running", rootlessInstallInFlight)
        rootlessCanCancel = saved.getBoolean("rootless-can-cancel")
        rootlessCancelling = saved.getBoolean("rootless-cancelling")
        saved.getString("rootless-install-runtime")?.let { rootlessInstallRuntime = it }
        saved.getString("rootless-status")?.let { rootlessStatus = it }
        saved.getString("rootless-detail")?.let { rootlessDetail = it }
        rootlessError = saved.getString("rootless-error")
        rootlessProgress = saved.getString("rootless-progress")?.let { encoded ->
            runCatching { parseRootlessProgress(JSONObject(encoded)) }.getOrNull()
        }
        saved.getBooleanArray("terminal-modifiers")?.takeIf { it.size == 3 }?.let { (control, alt, shift) ->
            terminalModifiers.controlPressed = control
            terminalModifiers.altPressed = alt
            terminalModifiers.shiftPressed = shift
            syncModifierState()
        }
        saved.getString("avf-launch-started")?.let { encoded ->
            runCatching {
                val started = JSONObject(encoded)
                started.keys().forEach { id -> avfLaunchStartedAt[id] = started.getLong(id) }
            }
        }
        cancelledAvfLaunches += saved.getStringArrayList("avf-launch-cancelled").orEmpty()
    }

    /** Cancelled AVF launches outlive this Activity: the runtime keeps booting the VM after it finishes. */
    private fun restorePersistedAvfCancellations() {
        val stored = getSharedPreferences("terminal-ui-state", MODE_PRIVATE)
            .getStringSet(KEY_CANCELLED_AVF_LAUNCHES, null).orEmpty()
        unverifiedCancelledAvfLaunches += stored - cancelledAvfLaunches
        cancelledAvfLaunches += stored
    }

    private fun persistAvfCancellations() {
        getSharedPreferences("terminal-ui-state", MODE_PRIVATE).edit()
            .putStringSet(KEY_CANCELLED_AVF_LAUNCHES, cancelledAvfLaunches.toSet()).apply()
    }

    private fun observeTerminalSessions() {
        terminalStore.observe(this, onCopy = { id, text ->
            copyNativeClipboard(this, id, text,
                activityResumed && window.decorView.hasWindowFocus() && activeSessionId == id)
        }) { id ->
            val session = terminalSessions[id]
            if (session != null) {
                updateApplicationTerminalTitle(id, session.title)
                panelRenderers.keys.filter { it.currentSession === session }.forEach { view ->
                    terminalStore.restoreViewport(view)
                    view.onScreenUpdated()
                    panelRenderers[view]?.updateChrome?.run()
                }
            } else if (id in paneState.sessionIds) {
                ensureVisibleSessionMirrors()
                terminalPaneLayout?.requestLayout()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AvfImageInstallMonitor(this).observe(this) { avfImageInstallations = it }
        sessionTabOrder = parseSessionTabOrder(
            getSharedPreferences("terminal-ui-state", MODE_PRIVATE).getString(KEY_SESSION_TAB_ORDER, null))
        toolbarSheetMode = savedInstanceState?.getString("terminal-toolbar-mode")?.let { name ->
            ToolbarSheetMode.entries.firstOrNull { it.name == name }
        } ?: ToolbarSheetMode.Default
        sessionBarVisible = savedInstanceState?.getBoolean("session-bar-visible", true) ?: true
        tabSwitcherVisible = savedInstanceState?.getBoolean("tab-switcher-visible") ?: false
        notificationSessionId = savedInstanceState?.getString("notification-target")
        workspaceMoveSession = savedInstanceState?.getString("workspace-move-session")?.let { id ->
            SessionUi(id, "", savedInstanceState.getString("workspace-move-title").orEmpty(), "UNKNOWN")
        }
        val uiPreferences = getSharedPreferences("terminal-ui-state", MODE_PRIVATE)
        paneState = TerminalPaneState(first = savedInstanceState?.getString("active-session")
            ?: uiPreferences.getString("active-session", null))
        workspaceLayouts = parseTerminalLayouts(savedInstanceState?.getString(KEY_TERMINAL_LAYOUTS)
            ?: uiPreferences.getString(KEY_TERMINAL_LAYOUTS, null))
        selectedLaunchWorkspace = savedInstanceState?.getString("launch-workspace")
        workspaceStartupQueue = decodeWorkspaceStartupLaunches(savedInstanceState?.getString("workspace-startup-queue"))
        rootlessLaunchSpec = savedInstanceState?.getString("pending-rootless-profile-launch")?.let {
            SessionLaunchSpec.fromJson(it)
        }
        rootlessInstallInFlight = savedInstanceState?.getBoolean("rootless-launch-in-flight", false) ?: false
        rootlessSessionsBeforeInstall = savedInstanceState?.getStringArrayList("rootless-sessions-before-install")?.toSet().orEmpty()
        profileLaunchToCheck = savedInstanceState?.getString("profile-installation-check")?.let {
            SessionLaunchSpec.fromJson(it)
        }
        profileInstallToConfirm = savedInstanceState?.getString("profile-installation-confirm")?.let {
            SessionLaunchSpec.fromJson(it)
        }
        profileInstallationToLaunch = savedInstanceState?.getString("profile-installation-approved")?.let {
            SessionLaunchSpec.fromJson(it)
        }
        avfLaunches.restore(savedInstanceState)
        avfLaunchFailure = savedInstanceState?.getString("avf-launch-failure")
        sessions = orderSessionTabs(avfLaunches.unconfirmed, sessionTabOrder)
        runtimeConnection = RuntimeConnection.Connecting
        rootlessStatus = getString(R.string.rootless_setup_required)
        rootlessDetail = getString(R.string.rootless_setup_initial)
        terminalChromeColors = TerminalChromeColors(Color(android.graphics.Color.parseColor(
            TerminalAppearance.sessionPalette(terminalPreferences(), null, AppTheme.isLight(this)).background)))
        terminalPaddingDp = TerminalAppearance.paddingDp(terminalPreferences())
        terminalInputCallbacks = TerminalInputCallbacks(
            onModifierStateChanged = ::syncModifierState,
            onShowKeyboard = ::requestTerminalKeyboard,
            onPinchScale = ::scaleTerminalFont,
            onWebLink = ::openTerminalWebLink,
            modifiers = terminalModifiers,
        )
        savedInstanceState?.let(::restoreTransientState)
        restorePersistedAvfCancellations()
        // The tab screen follows the app theme, so its system bar icons do too (null).
        compose(systemBarBackground = { if (activeSessionId != null && !tabSwitcherVisible) terminalChromeColors.background else null }) { TerminalScreen() }
        val notificationPreferences = getSharedPreferences("notification-permission", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !notificationPreferences.getBoolean("requested", false)
        ) {
            notificationPreferences.edit().putBoolean("requested", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        observeTerminalSessions()
        runtimeRetry.reset()
        mainHandler.removeCallbacks(reconnectRuntime)
        bindRuntime()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        updateSessionNotificationFocus()
        toolbarInputActive = true
        val preferences = terminalPreferences()
        followTuiBackground = preferences.getBoolean(TerminalAppearance.KEY_FOLLOW_TUI_BACKGROUND, false)
        hotkeyLayout = readHotkeyLayout(preferences)
        toolbarConfig = readToolbarConfig(preferences)
        sessionAreaPinned = preferences.getBoolean(KEY_SESSION_AREA_PINNED, false)
        sessionTabsCollapsed = preferences.getBoolean(KEY_SESSION_TABS_COLLAPSED, false)
        // Profiles (palettes) and workspaces load off the main thread and are applied on arrival.
        refreshProfiles { applyProfilePalettes() }
        refreshWorkspacesAsync { selectVisibleWorkspaceSession() }
        terminalPaddingDp = TerminalAppearance.paddingDp(preferences)
        selectVisibleWorkspaceSession()
        panelRenderers.forEach { (view, renderer) ->
            val id = terminalSessions.entries.firstOrNull { it.value === view.currentSession }?.key ?: return@forEach
            renderer.transition.capture(view)
            TerminalAppearance.apply(preferences, view, sessionFontSize(id), applyPalette = false)
            updateTerminalPalette(view, id)
            renderer.updateChrome.run()
            applyScrollSettings(view, preferences)
            view.refresh()
        }
        applyProfilePalettes()
    }

    /** Applies each mirror's profile palette; visible panes animate only when it changed. */
    private fun applyProfilePalettes() {
        panelRenderers.forEach { (view, renderer) ->
            val id = terminalSessions.entries.firstOrNull { it.value === view.currentSession }?.key ?: return@forEach
            renderer.transition.capture(view)
            updateTerminalPalette(view, id)
        }
        terminalSessions.filterKeys { id -> id !in paneState.sessionIds }.forEach { (id, session) ->
            val palette = sessionPalette(id).asProperties()
            session.emulator?.mColors?.setDefaultColors(palette)
            terminalStore.setPalette(id, palette)
        }
    }

    override fun onPause() {
        activityResumed = false
        updateSessionNotificationFocus()
        toolbarInputActive = false
        super.onPause()
    }

    override fun onStop() {
        activityStarted = false
        keyboardRequested = false
        panelRenderers.keys.forEach { it.removeCallbacks(showTerminalKeyboard) }
        mainHandler.removeCallbacks(reconnectRuntime)
        panelRenderers.keys.forEach { it.saveSessionScrollPosition() }
        panelRenderers.values.forEach { it.transition.cancel(); mainHandler.removeCallbacks(it.updateChrome) }
        rememberWorkspaceLayout()
        // Foreground return must validate even a retained single pane against live descriptors.
        layoutWorkspaceId = null
        terminalStore.unobserve(this)
        taskCompletions = emptyList() // The runtime replays unread items on the next binding.
        // The store keeps the mirror for a short grace period; runtime ownership is unchanged.
        if (bindingRequested) {
            releaseRuntimeListeners(runtime)
            runCatching { unbindService(connection) }
        }
        bindingGeneration++
        bindingRequested = false
        bound = false
        workspaceStartupConnected = false
        runtime = null
        listener = null
        super.onStop()
    }

    override fun onDestroy() {
        // Release only this screen's UI resources.
        panelRenderers.keys.forEach { it.saveSessionScrollPosition() }
        terminalStore.unobserve(this)
        terminalPaneLayout?.release()
        terminalPaneLayout = null
        bindingGeneration++
        mainHandler.removeCallbacks(reconnectRuntime)
        if (bindingRequested) {
            if (bound) releaseRuntimeListeners(runtime)
            runCatching { unbindService(connection) }
        }
        applicationTerminalTitles = emptyMap()
        bindingRequested = false
        bound = false
        workspaceStartupConnected = false
        runtime = null
        listener = null
        super.onDestroy()
    }

    @Composable
    private fun TerminalScreen() {
        // An open session brings its own chrome: the TUI-derived or light-palette scheme, otherwise the
        // dark terminal scheme even while the app theme is light. Without a session, the app theme applies.
        val sessionScheme = if (activeSessionId == null) null else terminalChromeColors.colorScheme ?: TerminalDarkColors
        MaterialTheme(colorScheme = sessionScheme ?: MaterialTheme.colorScheme) {
            TerminalScreenContent()
        }
    }

    @Composable
    private fun TerminalScreenContent() {
        val edgeToEdgeTerminal = activeSessionId != null
        val topInsets = WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)
        // Landscape cutouts and side navigation bars must not cover terminal text.
        val sideInsets = WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)
        // The session area floats over an open session unless pinned. Pinned, or without an open
        // session, it is always shown and the terminal (or empty state) starts below it.
        val sessionAreaFloating = edgeToEdgeTerminal && !sessionAreaPinned
        val sessionAreaReserved = if (sessionAreaFloating) 0.dp
            else sessionBarHeight() + with(LocalDensity.current) { topInsets.getTop(this).toDp() }
        // An open terminal always runs edge to edge: its rows start below this inset (the status bar,
        // plus the pinned session controls), while scrolled history continues behind it and fades.
        val pinnedTerminal = edgeToEdgeTerminal && sessionAreaPinned
        val terminalTopInset = if (!edgeToEdgeTerminal) 0
            else if (pinnedTerminal) with(LocalDensity.current) { sessionAreaReserved.roundToPx() }
            else topInsets.getTop(LocalDensity.current)
        // Only a screen without an open terminal (empty state) is laid out below the controls.
        val sessionAreaContentTop = if (edgeToEdgeTerminal) 0.dp else sessionAreaReserved
        val terminalPaddingPixels = with(LocalDensity.current) { terminalPaddingDp.dp.roundToPx() }
        val screenBackgroundColor = if (activeSessionId == null) {
            MaterialTheme.colorScheme.background
        } else {
            terminalChromeColors.background
        }
        val visibleSessions = sessions.filter(::workspaceIncludes).map { session ->
            sessionWithDisplayTitles(session, applicationTerminalTitles[session.id])
        }
        val snackbarHost = remember { SnackbarHostState() }
        val pageSnackbar = rememberPageSnackbar(snackbarHost)
        // Floating controls give the new tab the screen: once the overview has closed and the new
        // terminal shows, they stay briefly, then slide away (two fingers down brings them back).
        LaunchedEffect(hideSessionBarAfterNewTab) {
            if (!hideSessionBarAfterNewTab) return@LaunchedEffect
            try {
                val shown = withTimeoutOrNull(NEW_TAB_BAR_WAIT_MS) {
                    snapshotFlow { !tabSwitcherVisible && activeSessionId != null }.first { it }
                }
                if (shown != null && !sessionAreaPinned) {
                    delay(NEW_TAB_BAR_HIDE_DELAY_MS)
                    if (!tabSwitcherVisible && !sessionAreaPinned && activeSessionId != null) sessionBarVisible = false
                }
            } finally {
                hideSessionBarAfterNewTab = false
            }
        }
        LaunchedEffect(feedbackMessage) {
            feedbackMessage?.let {
                pageSnackbar.showError(it)
                feedbackMessage = null
            }
        }
        // Overlays (snackbars, empty state, status) stay above the toolbar sheet and the keyboard.
        val toolbarHeight = remember { mutableIntStateOf(0) }
        val sessionAreaHeight = remember { mutableIntStateOf(0) }
        val chromeColors = if (activeSessionId == null) TerminalChromeColors(screenBackgroundColor) else terminalChromeColors
        // The tab screen follows the app theme (Settings → Theme), whatever the session palette, its
        // light mode palette or TUI colors: surfaces derive from the theme background as on a canvas
        // of that color, and Material components use the theme's scheme.
        val appScheme = if (isSystemInDarkTheme()) TerminalDarkColors else TerminalLightColors
        val tabScreenColors = remember(appScheme) {
            TerminalChromeColors(appScheme.background).copy(colorScheme = appScheme)
        }
        val bottomToolbar = toolbarConfig.visibleConfig(sessionOpen = activeSessionId != null)
        val sessionBarActionLabel = stringResource(if (sessionBarVisible) R.string.session_area_hide else R.string.session_area_show)
        val openTaskCompletion: (ToolbarTaskCompletion) -> Unit = { completion ->
            safeRuntimeCall { it.acknowledgeSessionTaskCompletion(completion.id) }
            completion.sessionId?.let { id ->
                if (sessions.any { it.id == id }) {
                    // Workspace mutations finish asynchronously; attach once the group is selected.
                    if (!workspaceState.includes(id)) workspaceMutation(onSuccess = { attach(id) }) {
                        it.selectWorkspace(workspaceState.memberships[id] ?: WorkspaceRegistry.UNASSIGNED)
                    } else attach(id)
                } else feedbackMessage = getString(R.string.session_task_session_missing)
            }
        }
        val launchPreparing = profileLaunchToCheck != null || profileInstallationToLaunch != null
        val connectionStatus = when {
            runtimeConnection == RuntimeConnection.Reconnecting -> stringResource(R.string.term_runtime_reconnecting)
            runtimeConnection == RuntimeConnection.Connecting -> stringResource(R.string.term_runtime_connecting)
            launchPreparing -> stringResource(R.string.term_session_preparing)
            else -> null
        }
        // Brief rebinds (e.g. returning to the app) do not flash the indicator.
        var statusChipVisible by remember { mutableStateOf(false) }
        LaunchedEffect(connectionStatus != null) {
            statusChipVisible = false
            if (connectionStatus != null) {
                delay(STATUS_CHIP_DELAY_MS)
                statusChipVisible = true
            }
        }
        // AVF image work runs in WorkManager in this process; the runtime cannot report its transitions.
        val avfImageWorkKey = avfImageInstallations.map { it.workId to it.state }
        // Read on open and after each runtime software notification or image-work transition.
        LaunchedEffect(sessionProfilePickerVisible, profiles, avfImageWorkKey) {
            if (sessionProfilePickerVisible) profileStatusRefreshes.trySend(Unit)
        }
        LaunchedEffect(Unit) {
            for (request in profileStatusRefreshes) {
                if (!sessionProfilePickerVisible) continue
                val service = runtime?.takeIf { activityStarted } ?: continue
                val environmentIds = profiles.filter { it.runtime != SessionRuntime.NATIVE }
                    .mapNotNull { it.environmentId }.distinct()
                profileInstallationStatuses = withContext(Dispatchers.IO) {
                    environmentIds.associateWith { id ->
                        runCatching { ProfileInstallationStatus.fromJson(service.getEnvironmentSoftwareJson(id.value)) }
                            .getOrElse { ProfileInstallationStatus(ProfileInstallationState.UNKNOWN) }
                    }
                }
            }
        }
        LaunchedEffect(profileLaunchToCheck, profileLaunchCheckRevision) {
            val spec = profileLaunchToCheck ?: return@LaunchedEffect
            val revision = profileLaunchCheckRevision
            fun current() = profileLaunchToCheck == spec && profileLaunchCheckRevision == revision
            val environmentId = spec.environmentId
            if (environmentId == null) {
                profileLaunchToCheck = null
                feedbackMessage = getString(R.string.term_profile_environment_missing)
                return@LaunchedEffect
            }
            val service = awaitRuntime()
            if (!current()) return@LaunchedEffect
            if (service == null) {
                profileLaunchToCheck = null
                feedbackMessage = getString(R.string.term_launch_timeout)
                return@LaunchedEffect
            }
            val result = withContext(Dispatchers.IO) { runCatching { service.getEnvironmentSoftwareJson(environmentId.value) } }
            if (!current()) return@LaunchedEffect
            profileLaunchToCheck = null
            result.onSuccess { json ->
                val status = ProfileInstallationStatus.fromJson(json)
                profileInstallationStatuses = profileInstallationStatuses + (environmentId to status)
                launchCheckedProfile(spec, status)
            }.onFailure { failure ->
                feedbackMessage = when (val kind = classifyProfileStatusFailure(failure)) {
                    ProfileStatusFailure.Unknown -> userFacingMessage(failure, profileStatusFailureMessage(kind))
                    else -> getString(profileStatusFailureMessage(kind))
                }
            }
        }
        LaunchedEffect(profileInstallationToLaunch) {
            val spec = profileInstallationToLaunch ?: return@LaunchedEffect
            val service = awaitRuntime()
            if (profileInstallationToLaunch != spec) return@LaunchedEffect
            profileInstallationToLaunch = null
            if (service == null) {
                feedbackMessage = getString(R.string.term_launch_timeout)
                return@LaunchedEffect
            }
            if (spec.runtime.wireName in rootlessRuntimeIds) showRootlessProfilePreparation(spec, installationApproved = true)
            else createSession(spec, installationApproved = true)
        }
        LaunchedEffect(workspaceStartupQueue, workspaceStartupConnected, profileLaunchToCheck,
            profileInstallToConfirm, profileInstallationToLaunch, rootlessInstallInFlight, avfLaunchFailure) {
            if (!workspaceStartupConnected || workspaceStartupQueue.isEmpty() || profileLaunchToCheck != null ||
                profileInstallToConfirm != null || profileInstallationToLaunch != null || rootlessInstallInFlight ||
                avfLaunchFailure != null) return@LaunchedEffect
            val launch = workspaceStartupQueue.first()
            val service = runtime ?: return@LaunchedEffect
            val generation = bindingGeneration
            // The registry read takes a cross-process lock; a changed queue cancels this effect first.
            val state = withContext(workspaceCalls) { runCatching { WorkspaceRegistry.State.parse(service.workspacesJson) } }
            if (generation != bindingGeneration) return@LaunchedEffect
            state.onSuccess { latest ->
                workspaceStartupQueue = workspaceStartupQueue.drop(1)
                if (latest.workspaces.any { it.id == launch.workspaceId }) selectLaunchSpec(launch.spec, launch.workspaceId, workspaceStartup = true)
            }.onFailure { handleRuntimeDisconnect() }
        }
        CompositionLocalProvider(LocalPageSnackbar provides pageSnackbar) {
        Scaffold(
            containerColor = screenBackgroundColor,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { scaffoldPadding -> Box(Modifier.fillMaxSize().padding(scaffoldPadding).imePadding()) {
            if (activeSessionId == null) {
                // The no-session screen is an impression moment: its light forms once each time it appears,
                // underneath the session area and the empty-state content.
                Box(Modifier.fillMaxSize().termFormingGlow())
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val toolbarMaxHeight = (maxHeight * 0.6f).coerceAtMost(480.dp)
                // The toolbar compacts its Default anchor when this leaves the terminal too little room.
                val toolbarAvailableHeight = maxHeight
                // The sheet's navigation-bar padding (under imePadding) and the terminal's top inset
                // also come out of the terminal's share.
                val toolbarTerminalInsets = with(LocalDensity.current) {
                    (WindowInsets.navigationBars.exclude(WindowInsets.ime).getBottom(this) + terminalTopInset).toDp()
                } + sessionAreaContentTop
                TerminalToolbarLayout(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().padding(top = sessionAreaContentTop)
                        .twoFingerVerticalSwipe(sessionAreaFloating) { swipe ->
                            when (swipe) {
                                TwoFingerSwipe.Down -> sessionBarVisible = true
                                TwoFingerSwipe.Up -> sessionBarVisible = false
                            }
                        }) {
                        AvfImageInstallationUi(avfImageInstallations)
                        if (activeSessionId == null) {
                            // The empty state is drawn above the toolbar sheet; see below.
                            Spacer(Modifier.weight(1f).fillMaxWidth())
                        } else if (sessions.firstOrNull { it.id == activeSessionId }?.pendingLaunch == true) {
                            val loadingSession = sessions.first { it.id == activeSessionId }
                            AvfSessionLaunchPane(loadingSession,
                                startedAtElapsedMs = loadingSession.launchRequestId?.let(avfLaunchStartedAt::get),
                                onCancel = { terminate(loadingSession.id) },
                                onRetry = { retryAvfLaunch(loadingSession) },
                                onClose = { terminate(loadingSession.id) },
                                modifier = Modifier.weight(1f).fillMaxWidth()
                                    .then(if (pinnedTerminal) Modifier.padding(top = sessionAreaReserved)
                                        else Modifier.windowInsetsPadding(topInsets))
                                    .windowInsetsPadding(sideInsets))
                        } else {
                            val paneComposition = rememberCompositionContext()
                            val paneHaptics = rememberUpdatedState(LocalTerminalHaptics.current)
                            AndroidView(
                                factory = { context ->
                                    TerminalPaneLayout(context, ::createTerminalPane, ::attachRenderer,
                                        ::releaseTerminalPane, ::focusTerminalPane,
                                        { fraction -> paneState = paneState.copy(fraction = fraction) },
                                        parentCompositionContext = paneComposition,
                                        onDirection = { applyPaneState(paneState.copy(direction = it)) },
                                        onUnsplit = { applyPaneState(paneState.unsplit()) },
                                        onCollapseThreshold = { paneHaptics.value.performHapticFeedback(
                                            HapticFeedbackType.Confirm) },
                                        onCollapse = { survivor ->
                                            if (paneState.split) applyPaneState(paneState.copy(focus = survivor).unsplit())
                                        },
                                        commitFraction = { applyPaneState(paneState) })
                                        .also { terminalPaneLayout = it }
                                },
                                update = { layout ->
                                    layout.update(paneState,
                                        terminalPaddingPixels,
                                        terminalTopInset, terminalChromeColors.divider.toArgb(),
                                        terminalChromeColors.sheetBackground.toArgb())
                                },
                                onRelease = { layout ->
                                    layout.release()
                                    if (terminalPaneLayout === layout) terminalPaneLayout = null
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(sideInsets).clipToBounds(),
                            )
                        }
                    }
                    val toolbarSessionId = activeSessionId
                    ToolbarHeightReporter(onHeight = { toolbarHeight.intValue = it }) {
                    TerminalToolbar(
                        config = bottomToolbar,
                        mode = toolbarSheetMode,
                        onModeChange = { toolbarSheetMode = it },
                        maxHeight = toolbarMaxHeight,
                        availableHeight = toolbarAvailableHeight,
                        terminalInsetsHeight = toolbarTerminalInsets,
                        colors = chromeColors,
                        cornerColors = terminalSheetBackdrop.colors(screenBackgroundColor),
                        // Two-finger swipes are hard with a screen reader; the handle offers the same toggle.
                        handleActions = if (!sessionAreaFloating) emptyList() else listOf(
                            androidx.compose.ui.semantics.CustomAccessibilityAction(sessionBarActionLabel) {
                                sessionBarVisible = !sessionBarVisible; true
                            }),
                        taskCompletion = taskCompletions.firstOrNull().takeIf { taskCompletionVisible },
                        onTaskCompletionShown = { id -> safeRuntimeCall { it.acknowledgeSessionTaskCompletion(id) } },
                        onTaskCompletionClick = openTaskCompletion,
                    ) { tool, interactive ->
                        androidx.compose.runtime.key(toolbarSessionId, tool) {
                            val active = toolbarInputActive && interactive
                            val selected = visibleSessions.firstOrNull { it.id == toolbarSessionId }
                            when (tool) {
                                HISTORY_TOOL -> ToolbarHistoryTool(active, onReturnToTerminal = ::requestTerminalKeyboard, terminal = {
                                    terminalView?.takeIf {
                                        activeSessionId == toolbarSessionId &&
                                            it.currentSession === toolbarSessionId?.let(terminalSessions::get)
                                    }
                                })
                                HOTKEY_TOOL -> ToolbarHotkeys(
                                    layout = hotkeyLayout, control = controlPressed, alt = altPressed, shift = shiftPressed,
                                    colors = chromeColors,
                                    enabled = toolbarInputActive && interactive && selected?.pendingLaunch != true,
                                    onKey = { key ->
                                        if (activeSessionId == toolbarSessionId) sendToolbarKey(key)
                                    },
                                )
                            }
                        }
                    }
                    }
                }
            }
            if (activeSessionId == null) {
                TerminalEmptyState(connectionStatus, runtimeError,
                    modifier = Modifier.fillMaxSize().aboveBottomInset { toolbarHeight.intValue }
                        .padding(top = sessionAreaReserved).windowInsetsPadding(sideInsets))
            }
            Box(Modifier.fillMaxSize().aboveBottomInset { toolbarHeight.intValue }.windowInsetsPadding(sideInsets)) {
                if (activeSessionId != null && statusChipVisible && connectionStatus != null) {
                    // Below the session area (or the status bar while it is hidden).
                    TerminalStatusChip(connectionStatus, Modifier.align(Alignment.TopCenter)
                        .offset { IntOffset(0, sessionAreaHeight.intValue) }.padding(top = 8.dp))
                }
                SnackbarHost(snackbarHost, Modifier.align(Alignment.BottomCenter))
            }
            if (pinnedTerminal) {
                // History scrolled behind the pinned controls fades out like a settings page header.
                Spacer(
                    Modifier.fillMaxWidth().height(sessionAreaReserved)
                        .background(Brush.verticalGradient(
                            0f to terminalChromeColors.background,
                            0.2f to terminalChromeColors.background.copy(alpha = 0.9f),
                            0.6f to terminalChromeColors.background.copy(alpha = 0.38f),
                            1f to terminalChromeColors.background.copy(alpha = 0f),
                        )),
                )
            } else if (sessionAreaFloating) {
                Spacer(
                    Modifier.fillMaxWidth().windowInsetsTopHeight(topInsets)
                        .background(Brush.verticalGradient(listOf(
                            terminalChromeColors.background,
                            terminalChromeColors.background.copy(alpha = 0.6f),
                            terminalChromeColors.background.copy(alpha = 0f),
                        ))),
                )
            }
            // Drawn last: the floating controls and the tab overview cover the terminal and overlays.
            TerminalSessionBar(
                visible = sessionBarVisible || !sessionAreaFloating,
                colors = chromeColors,
                modifier = Modifier.onSizeChanged { sessionAreaHeight.intValue = it.height },
                // Without the bottom toolbar, session notices float under the session controls.
                taskCompletion = taskCompletions.firstOrNull().takeIf { taskCompletionVisible && !bottomToolbar.enabled },
                onTaskCompletionClick = openTaskCompletion,
            ) {
                FloatingSessionBar(
                    // Reaching for the controls after adding a session keeps them on screen.
                    onInteraction = { hideSessionBarAfterNewTab = false },
                    tabsCollapsed = sessionTabsCollapsed,
                    onToggleTabsCollapsed = {
                        sessionTabsCollapsed = !sessionTabsCollapsed
                        terminalPreferences().edit().putBoolean(KEY_SESSION_TABS_COLLAPSED, sessionTabsCollapsed).apply()
                    },
                    sessions = visibleSessions, activeSessionId = activeSessionId,
                    active = toolbarInputActive && !tabSwitcherVisible,
                    terminatingSessionIds = terminatingSessionIds,
                    onSelect = { id ->
                        attach(id)
                        if (sessions.none { it.id == id && it.pendingLaunch }) requestTerminalKeyboard()
                    },
                    onRename = { pendingRename = it },
                    onMove = { workspaceMoveSession = it },
                    onTerminate = ::requestSessionTermination,
                    onTabs = ::showTabSwitcher,
                    onSettings = { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) },
                    colors = chromeColors,
                    workspaceState = workspaceState,
                    onSelectWorkspace = ::selectWorkspaceFilter,
                    onCreateWorkspace = ::createTemporaryWorkspace,
                    workspaceSessionStateKnown = runtime != null && workspaceSessionStateKnown,
                    onRunWorkspaceStartups = ::runWorkspaceStartups,
                    onInfo = { startActivity(SessionInfoActivity.intent(this@MainActivity, it.id, it.title)) },
                    paneState = paneState,
                    canSplit = { paneState.canSplitWith(it.id, visibleSessions, workspaceState.memberships) },
                    onSplit = { openSplit(it.id) },
                    onUnsplit = { applyPaneState(paneState.unsplit()) },
                    onSplitDirection = { applyPaneState(paneState.copy(direction = it)) },
                    profiles = profiles,
                    profileInstallationStatuses = profileInstallationStatuses,
                    // The session area's + menu adds a session in place, without the new-session page.
                    onPrepareNewSessionMenu = ::refreshRuntimeChoicesForNewSession,
                    // The first session of an empty filter gets the screen, as a tab from the overview does.
                    onSelectProfile = { profile ->
                        if (visibleSessions.isEmpty()) hideSessionBarAfterNewTab = true
                        selectProfile(profile)
                    },
                    onLaunchWorkspace = { launch ->
                        if (visibleSessions.isEmpty()) hideSessionBarAfterNewTab = true
                        selectWorkspaceLaunch(launch)
                    },
                )
            }
            TabSwitcherScreen(
                visible = tabSwitcherVisible,
                colors = tabScreenColors,
                onClose = { tabSwitcherVisible = false },
                onBackDismiss = if (sessionProfilePickerVisible) ({ sessionProfilePickerVisible = false }) else null,
            ) {
                TabOverview(
                    sessions = visibleSessions, activeSessionId = activeSessionId,
                    active = toolbarInputActive && tabSwitcherVisible,
                    terminatingSessionIds = terminatingSessionIds,
                    colors = tabScreenColors,
                    paneState = paneState,
                    workspaceState = workspaceState,
                    workspaceSessionStateKnown = runtime != null && workspaceSessionStateKnown,
                    profilePickerVisible = sessionProfilePickerVisible,
                    profiles = profiles,
                    profileEnvironments = profileEnvironments,
                    profileInstallationStatuses = profileInstallationStatuses,
                    onSelect = { id ->
                        tabSwitcherVisible = false
                        attach(id)
                        if (sessions.none { it.id == id && it.pendingLaunch }) requestTerminalKeyboard()
                    },
                    onTerminate = ::requestSessionTermination,
                    onRename = { pendingRename = it },
                    onMove = { workspaceMoveSession = it },
                    onInfo = { startActivity(SessionInfoActivity.intent(this@MainActivity, it.id, it.title)) },
                    onReorder = ::reorderSessionTabs,
                    canSplit = { paneState.canSplitWith(it.id, visibleSessions, workspaceState.memberships) },
                    // Show the new split right away, as opening a tab does.
                    onSplit = { tabSwitcherVisible = false; openSplit(it.id) },
                    canPair = { source, target -> workspaceSessionStateKnown &&
                        source !in terminatingSessionIds && target !in terminatingSessionIds &&
                        TerminalPaneState(target).canSplitWith(source, visibleSessions, workspaceState.memberships) },
                    // Like opening a split from the menu, show the new pair right away.
                    onPair = { source, target, sourceFirst ->
                        tabSwitcherVisible = false
                        pairSessions(source, target, sourceFirst)
                    },
                    onUnsplit = { applyPaneState(paneState.unsplit()) },
                    onSplitDirection = { applyPaneState(paneState.copy(direction = it)) },
                    onSelectWorkspace = ::selectWorkspaceFilter,
                    onCreateWorkspace = ::createTemporaryWorkspace,
                    onCloseWorkspaceSessions = ::requestWorkspaceSessionTermination,
                    onDeleteEmptyTemporaryWorkspace = ::deleteEmptyTemporaryWorkspace,
                    onRunWorkspaceStartups = ::runWorkspaceStartups,
                    onNew = ::showSessionProfilePicker,
                    onSettings = { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) },
                    onClose = { tabSwitcherVisible = false },
                    onSelectProfile = { profile ->
                        // A new tab opens in front, as when a browser tab is added.
                        tabSwitcherVisible = false
                        hideSessionBarAfterNewTab = true
                        selectProfile(profile)
                    },
                    onLaunchWorkspace = {
                        tabSwitcherVisible = false
                        hideSessionBarAfterNewTab = true
                        selectWorkspaceLaunch(it)
                    },
                    onDismissProfilePicker = { sessionProfilePickerVisible = false },
                )
            }
        } }
        }

        profileInstallToConfirm?.let { spec ->
            ProfileInstallationDialog(spec, ::approveProfileInstallation, onDismiss = { profileInstallToConfirm = null })
        }
        if (rootlessVisible) {
            RootlessSetupDialog(rootlessInstallRuntime, rootlessStatus, rootlessDetail, rootlessRunning, rootlessError,
                { beginRootlessInstall(installationApproved = true) }, rootlessProgress,
                onCancelInstall = if (rootlessCanCancel || rootlessCancelling) ::cancelRootlessInstall else null,
                cancelling = rootlessCancelling, cancelled = rootlessStatus == getString(R.string.install_cancelled)) {
                rootlessVisible = false
            }
        }
        avfLaunchFailure?.let { message ->
            AlertDialog(
                onDismissRequest = { avfLaunchFailure = null },
                title = { Text(stringResource(R.string.avf_session_start_failed)) },
                text = {
                    // The runtime's detail is secondary; the localized summary leads.
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.term_avf_launch_failed_message))
                        if (message.isNotBlank()) SelectionContainer {
                            Text(message, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { avfLaunchFailure = null }, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.close))
                    }
                },
            )
        }
        pendingTermination?.let { session ->
            val title = session.title.ifBlank { stringResource(R.string.shell_default_title) }
            DestructiveConfirmDialog(
                title = stringResource(R.string.terminate_session_title),
                message = stringResource(R.string.terminate_session_message, title),
                confirmLabel = stringResource(R.string.terminate),
                onConfirm = { pendingTermination = null; terminate(session.id) },
                onDismiss = { pendingTermination = null },
            )
        }
        pendingWorkspaceTermination?.let { request ->
            // Same filter naming as the workspace selector, resolved when the dialog is shown.
            val name = workspaceFilterName(workspaceState.copy(selected = request.filter))
            val count = request.sessionIds.size
            DestructiveConfirmDialog(
                title = stringResource(R.string.workspace_close_sessions_title),
                message = pluralStringResource(R.plurals.term_close_all_message, count, name, count),
                confirmLabel = stringResource(R.string.workspace_close_sessions),
                onConfirm = {
                    pendingWorkspaceTermination = null
                    terminateWorkspaceSessions(request)
                },
                onDismiss = { pendingWorkspaceTermination = null },
            )
        }
        pendingRename?.let { session ->
            RenameSessionDialog(
                session = session,
                onRename = { title ->
                    pendingRename = null
                    renameSession(session.id, title)
                },
                onDismiss = { pendingRename = null },
            )
        }
        workspaceMoveSession?.let { session ->
            WorkspaceMoveDialog(workspaceState, session.id, session.title,
                onMove = { id -> workspaceMutation { it.moveSessionToWorkspace(session.id, id) }; workspaceMoveSession = null },
                onCreate = { name ->
                    val workspace = Workspace(UUID.randomUUID().toString(), name, true)
                    workspaceMutation { service -> service.saveWorkspace(workspace.json().toString()).ifEmpty { service.moveSessionToWorkspace(session.id, workspace.id) } }
                    workspaceMoveSession = null
                }, onDismiss = { workspaceMoveSession = null })
        }
    }

    private fun sendToolbarKey(key: TerminalToolbarKey) {
        if (sessions.any { it.id == activeSessionId && it.pendingLaunch }) return
        if (!toolbarInputActive || !toolbarConfig.enabled || HOTKEY_TOOL !in toolbarConfig.tools ||
            toolbarSheetMode == ToolbarSheetMode.Hidden) return
        when (key) {
            is TerminalToolbarKey.Shortcut -> sendHotkeyShortcut(key.value)
            TerminalToolbarKey.Control -> {
                terminalInputCallbacks.controlPressed = !terminalInputCallbacks.controlPressed
                syncModifierState()
            }
            TerminalToolbarKey.Alt -> {
                terminalInputCallbacks.altPressed = !terminalInputCallbacks.altPressed
                syncModifierState()
            }
            TerminalToolbarKey.Shift -> {
                terminalInputCallbacks.shiftPressed = !terminalInputCallbacks.shiftPressed
                syncModifierState()
            }
            is TerminalToolbarKey.CodePoint -> terminalView?.inputCodePoint(key.value, false, false)
            is TerminalToolbarKey.KeyCode -> terminalView?.let { view ->
                val now = SystemClock.uptimeMillis()
                view.onKeyDown(key.value, KeyEvent(now, now, KeyEvent.ACTION_DOWN, key.value, 0))
                terminalInputCallbacks.consumeLatchedModifiers()
            }
        }
    }

    private fun sendHotkeyShortcut(value: String) {
        terminalView?.let { dispatchHotkeyShortcut(it, terminalInputCallbacks, value) }
        syncModifierState()
    }

    /** Workspace registry read on the binder thread together with the next session snapshot. */
    private var prefetchedWorkspaces: Result<WorkspaceRegistry.State>? = null

    private fun renderSessions(revision: Long, json: String) {
        val workspaces = prefetchedWorkspaces
        prefetchedWorkspaces = null
        if (revision < lastSessionRevision) return
        lastSessionRevision = revision
        runtimeSessionRows = parseSessions(json)
        workspaceSessionStateKnown = true
        // Never read the registry synchronously here; a direct caller refreshes it asynchronously.
        if (workspaces != null) applyWorkspaces(workspaces)
        else refreshWorkspacesAsync { selectVisibleWorkspaceSession() }
        avfLaunches.acknowledge(runtimeSessionRows)
        renderSessionProjection()
    }

    /** Both operation callbacks and owner snapshots report a failure through the same dialog. */
    private fun showAvfLaunchFailure(message: String, requestId: String?) {
        if (requestId == null) {
            avfLaunchFailure = message
            return
        }
        if (!avfLaunches.presentedFailures.add(requestId)) return
        // The active tab's launch pane already shows the failure with Retry and Close.
        val active = sessions.firstOrNull { it.id == activeSessionId }
        if (active != null && (active.launchRequestId == requestId || active.id == requestId)) return
        avfLaunchFailure = message
    }

    private fun renderSessionProjection() {
        dismissCancelledAvfLaunches()
        val runtimeRows = if (cancelledAvfLaunches.isEmpty()) runtimeSessionRows
            else runtimeSessionRows.filter { it.launchRequestId !in cancelledAvfLaunches }
        val combined = runtimeRows + avfLaunches.unconfirmed
        val replacements = avfLaunchTabReplacements(combined)
        avfLaunches.focusHandoffs += sessions.filter { it.pendingLaunch }.mapNotNull { replacements[it.id] }
        sessionTabOrder = sessionTabOrder.map { replacements[it] ?: it }
        paneState = paneState.remap(replacements)
        workspaceLayouts = workspaceLayouts.mapValues { it.value.remap(replacements) }
        val updated = orderSessionTabs(combined, sessionTabOrder)
        sessionTabOrder = updated.map { it.id }
        val tabUpdate = reconcileSessionTabs(sessions, activeSessionId, terminatingSessionIds, updated)
        val removedSessionIds = tabUpdate.removedSessionIds
        sessions = updated
        selectVisibleWorkspaceSession(tabUpdate.activeSessionId)
        // After the active tab is settled, so its own failure stays in its launch pane.
        updated.filter { it.runtime == "AVF" && it.pendingLaunch }.forEach { launch ->
            launch.launchError?.let { showAvfLaunchFailure(it, launch.launchRequestId ?: launch.id) }
        }
        notificationSessionId?.let { requested ->
            if (updated.any { it.id == requested }) {
                notificationSessionId = null
                if (!workspaceState.includes(requested) && runtime != null) {
                    // The session becomes visible once the runtime switched to its group.
                    val target = workspaceState.memberships[requested] ?: WorkspaceRegistry.UNASSIGNED
                    workspaceMutation(onSuccess = { attach(requested) }) { it.selectWorkspace(target) }
                } else attach(requested)
            } else if (lastSessionRevision > 0) {
                notificationSessionId = null
                feedbackMessage = getString(R.string.session_task_session_missing)
            }
        }
        terminatingSessionIds = tabUpdate.pendingTerminationIds
        pendingRename = pendingRename?.let { pending -> updated.firstOrNull { it.id == pending.id } }
        pendingTermination = pendingTermination?.let { pending -> updated.firstOrNull { it.id == pending.id } }
        workspaceMoveSession = workspaceMoveSession?.let { pending -> updated.firstOrNull { it.id == pending.id } }

        if (rootlessInstallInFlight) {
            updated.firstOrNull { it.runtime == rootlessInstallRuntime &&
                (it.launchSpec?.storageId ?: "legacy") == (rootlessLaunchSpec?.storageId ?: "legacy") &&
                it.id !in rootlessSessionsBeforeInstall }?.let {
                rootlessInstallInFlight = false
                rootlessRunning = false
                rootlessVisible = false
                if (workspaceIncludes(it)) attach(it.id)
            }
        }
        ensureVisibleSessionMirrors()
        terminalPaneLayout?.requestLayout()
        updateSessionNotificationFocus()
        getSharedPreferences("terminal-ui-state", MODE_PRIVATE).edit()
            .putString("active-session", activeSessionId)
            .putString(KEY_SESSION_TAB_ORDER, JSONArray(sessionTabOrder).toString()).apply()
        removedSessionIds.forEach { id ->
            terminalStore.remove(id)
            applicationTerminalTitles = applicationTerminalTitles - id
        }
        // An earlier failure is stale once a session is shown again.
        if (activeSessionId != null) runtimeError = null
        refreshRuntimeChoices()
    }

    /**
     * Closes what the runtime reports for cancelled AVF launches: a created session is ended and a
     * failed request is dismissed. A request is forgotten once its cleanup ran and it is gone.
     */
    private fun dismissCancelledAvfLaunches() {
        if (cancelledAvfLaunches.isEmpty()) return
        val before = cancelledAvfLaunches.size
        val reported = runtimeSessionRows.filter { it.launchRequestId in cancelledAvfLaunches }
        val snapshotKnown = runtime != null && lastSessionRevision >= 0
        cancelledAvfLaunches.removeAll { id ->
            (id in cancelCleanupRequested || (snapshotKnown && id in unverifiedCancelledAvfLaunches)) &&
                reported.none { it.launchRequestId == id }
        }
        if (snapshotKnown) unverifiedCancelledAvfLaunches.clear()
        cancelCleanupRequested.retainAll(cancelledAvfLaunches)
        if (cancelledAvfLaunches.size != before) persistAvfCancellations()
        val service = runtime ?: return
        val generation = bindingGeneration
        reported.filter { !it.pendingLaunch || it.launchError != null }.forEach { row ->
            val requestId = row.launchRequestId ?: return@forEach
            if (!cancelCleanupRequested.add(requestId)) return@forEach
            RuntimeCalls.execute {
                runCatching { service.terminateSession(row.id) }.onFailure { failure ->
                    // Retry with the next snapshot instead of leaving the hidden VM running.
                    runOnUiThread { if (generation == bindingGeneration) cancelCleanupRequested -= requestId }
                    throw failure
                }
            }
        }
    }

    /** Cancels a preparing AVF launch; a request the runtime already received is dismissed when it reports. */
    private fun cancelAvfLaunch(session: SessionUi) {
        val requestId = session.launchRequestId ?: return
        val sent = requestId in avfLaunches.submitted || avfLaunches.unconfirmed.none { it.launchRequestId == requestId }
        avfLaunches.unconfirmed = avfLaunches.unconfirmed.filterNot { it.launchRequestId == requestId }
        avfLaunches.submitted -= requestId
        avfLaunches.installationApproved -= requestId
        if (sent) {
            cancelledAvfLaunches += requestId
            persistAvfCancellations()
        } else avfLaunches.workspaces.remove(requestId)
        avfLaunchStartedAt.remove(requestId)
        renderSessionProjection()
        feedbackMessage = getString(R.string.term_avf_launch_cancelled)
    }

    /** Closes a failed AVF launch tab and starts the same launch again through the normal checks. */
    private fun retryAvfLaunch(session: SessionUi) {
        val spec = session.launchSpec ?: return
        val requestId = session.launchRequestId
        val workspace = if (requestId != null && avfLaunches.workspaces.containsKey(requestId)) avfLaunches.workspaces[requestId]
            else workspaceState.selected.takeUnless { it in setOf(WorkspaceRegistry.ALL, WorkspaceRegistry.UNASSIGNED) }
        terminate(session.id)
        selectLaunchSpec(spec, workspace)
    }

    private fun attach(id: String) {
        val selected = sessions.firstOrNull { it.id == id } ?: return
        if (!workspaceIncludes(selected)) return
        applyPaneState(paneState.select(id))
        ensureVisibleSessionMirrors()
        terminalPaneLayout?.requestLayout()
    }

    private fun rememberWorkspaceLayout() {
        layoutWorkspaceId?.let { workspaceLayouts = workspaceLayouts + (it to paneState) }
        getSharedPreferences("terminal-ui-state", MODE_PRIVATE).edit()
            .putString("active-session", activeSessionId)
            .putString(KEY_TERMINAL_LAYOUTS, encodeTerminalLayouts(workspaceLayouts)).apply()
    }

    private fun applyPaneState(next: TerminalPaneState) {
        val previous = paneState
        val oldView = terminalView
        if (previous != next) {
            if (previous.sessionIds != next.sessionIds || previous.focusedPaneIndex != next.focusedPaneIndex)
                panelRenderers.keys.forEach { it.saveSessionScrollPosition() }
            paneState = next
        }
        rememberWorkspaceLayout()
        updateSessionNotificationFocus()
        if (activeSessionId == null || sessions.any { it.id == activeSessionId && it.pendingLaunch }) {
            releaseTerminalFocus()
        } else if (previous.focusedSessionId != next.focusedSessionId || oldView !== terminalView) {
            terminalView?.let { view ->
                view.requestFocus()
                getSystemService(InputMethodManager::class.java).restartInput(view)
                panelRenderers[view]?.updateChrome?.run()
            }
        }
    }

    private fun focusTerminalPane(index: Int) {
        if (index !in paneState.sessionIds.indices || paneState.focusedPaneIndex == index) return
        applyPaneState(paneState.copy(focus = index))
    }

    private fun openSplit(id: String) {
        if (!workspaceSessionStateKnown || id in terminatingSessionIds) return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val next = paneState.openSplit(id, sessions.filter(::workspaceIncludes), workspaceState.memberships,
            SplitDirection.default(landscape))
        applyPaneState(next)
        ensureVisibleSessionMirrors()
    }

    private fun pairSessions(source: String, target: String, sourceFirst: Boolean) {
        if (!workspaceSessionStateKnown || source in terminatingSessionIds || target in terminatingSessionIds) return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        applyPaneState(paneState.pair(source, target, sessions.filter(::workspaceIncludes), workspaceState.memberships,
            SplitDirection.default(landscape), sourceFirst))
        ensureVisibleSessionMirrors()
    }

    private fun ensureVisibleSessionMirrors() {
        if (!workspaceSessionStateKnown) return
        paneState.sessionIds.forEach { id ->
            val descriptor = sessions.firstOrNull { it.id == id && !it.pendingLaunch } ?: return@forEach
            if (!workspaceIncludes(descriptor)) return@forEach
            val session = terminalStore.getOrCreate(id,
                terminalPreferences().getInt(SettingsDetailActivity.KEY_SCROLLBACK, 10_000), sessionPalette(id).asProperties())
            updateApplicationTerminalTitle(id, session.title)
            terminalStore.attachWhenReady(id)
        }
    }

    private fun createTerminalPane(index: Int): TerminalView {
        val view = TerminalView(this, null)
        view.setTerminalGridBottomAligned(true)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.setTerminalViewClient(TerminalInputCallbacks(
            onModifierStateChanged = ::syncModifierState,
            onShowKeyboard = ::requestTerminalKeyboard,
            onPinchScale = ::scaleTerminalFont,
            onWebLink = ::openTerminalWebLink,
            isSelected = { terminalView === view }, modifiers = terminalModifiers,
        ))
        view.setOnFocusChangeListener { _, focused ->
            val session = terminalSessions[paneState.sessionIds.getOrNull(index)]
            if (focused && session != null && view.currentSession === session)
                focusTerminalPane(index)
        }
        view.setSessionScrollPositions(terminalStore.scrollPositions)
        view.setScrollPositionListener { session, position -> terminalStore.saveViewport(session, position) }
        applyScrollSettings(view, terminalPreferences())
        TerminalAppearance.apply(terminalPreferences(), view, applyPalette = false)
        panelRenderers[view] = PanelRenderer(view)
        return view
    }

    private fun releaseTerminalPane(view: TerminalView) {
        view.saveSessionScrollPosition()
        view.removeCallbacks(showTerminalKeyboard)
        panelRenderers.remove(view)?.let {
            it.transition.cancel()
            mainHandler.removeCallbacks(it.updateChrome)
        }
        view.attachSession(null)
    }

    private fun updateApplicationTerminalTitle(sessionId: String, title: String?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { updateApplicationTerminalTitle(sessionId, title) }
            return
        }
        val normalized = title.orEmpty()
        if (applicationTerminalTitles[sessionId] == normalized) return
        applicationTerminalTitles = applicationTerminalTitles + (sessionId to normalized)
    }

    private fun attachRenderer(index: Int, view: TerminalView, id: String) {
        val session = terminalSessions[id] ?: return
        if (view.currentSession === session) {
            updateTerminalPalette(view, id)
            return
        }
        panelRenderers[view]?.transition?.capture(view)
        // Apply the new session's font while detached so the old PTY is never resized for it.
        view.attachSession(null)
        TerminalAppearance.apply(terminalPreferences(), view, sessionFontSize(id), applyPalette = false)
        view.attachSession(session)
        updateTerminalPalette(view, id)
        terminalStore.attachWhenReady(id)
        if (index == paneState.focusedPaneIndex) {
            view.requestFocus()
            getSystemService(InputMethodManager::class.java).restartInput(view)
            requestTerminalKeyboard()
        }
    }

    private fun sessionProfile(id: String): SessionProfile? {
        val session = sessions.firstOrNull { it.id == id }
        return profiles.firstOrNull { it.id == session?.profileId } ?: session?.launchSpec?.toProfile()
    }

    /** The palette for the current app theme: light-mode palettes apply only when enabled. */
    private fun sessionPalette(id: String): TerminalAppearance.PaletteColors =
        TerminalAppearance.sessionPalette(terminalPreferences(), sessionProfile(id), AppTheme.isLight(this))

    private fun sessionUsesLightPalette(id: String): Boolean =
        TerminalAppearance.usesLightPalette(terminalPreferences(), sessionProfile(id), AppTheme.isLight(this))

    private fun updateTerminalPalette(view: TerminalView, id: String) {
        val session = terminalSessions[id] ?: return
        if (view.currentSession !== session) return
        val colors = session.emulator?.mColors ?: return
        val palette = sessionPalette(id).asProperties()
        val changed = colors.setDefaultColors(palette)
        terminalStore.setPalette(id, palette)
        val renderer = panelRenderers[view] ?: return
        val lightChrome = sessionUsesLightPalette(id)
        if (renderer.paletteSessionId != id || changed || renderer.lightChrome != lightChrome) {
            val animate = renderer.paletteSessionId != null
            renderer.paletteSessionId = id
            renderer.lightChrome = lightChrome
            renderer.transition.show(view, animate)
            if (session.emulator.synchronizedOutputDelayMillis > 0) renderer.updateChrome.run()
        }
    }

    private fun requestTerminalKeyboard() {
        if (!activityStarted || activeSessionId == null) return
        keyboardRequested = true
        terminalView?.let { view ->
            view.removeCallbacks(showTerminalKeyboard)
            view.post(showTerminalKeyboard)
        }
    }

    private fun sessionFontSize(id: String? = activeSessionId): Int {
        val defaults = terminalPreferences().getInt(
            SettingsDetailActivity.KEY_FONT_SIZE,
            TerminalAppearance.DEFAULT_FONT_SIZE_SP,
        )
        return sessionFontSizes.get(
            id ?: return defaults.coerceIn(
                SessionFontSizes.MIN_FONT_SIZE_SP,
                SessionFontSizes.MAX_FONT_SIZE_SP,
            ),
            defaults,
        )
    }

    private val sessionFontSizes by lazy {
        SessionFontSizes(getSharedPreferences("session-font-sizes", MODE_PRIVATE))
    }

    private fun applySessionFontSize(view: TerminalView) {
        view.setTextSize(fontSizeSpToPx(sessionFontSize()) { value ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                value, view.resources.displayMetrics)
        })
    }

    private fun applyScrollSettings(view: TerminalView, preferences: SharedPreferences) {
        view.setSmoothScrollingEnabled(preferences.getBoolean(SettingsDetailActivity.KEY_SMOOTH_SCROLLING, false))
        view.setScrollHapticFeedbackRows(TerminalHapticPreferences.read(preferences).scrollRowsPerTick())
    }

    private fun scaleTerminalFont(scale: Float): Float {
        val id = activeSessionId ?: return 1f
        val view = terminalView ?: return 1f
        return sessionFontSizes.scale(id, sessionFontSize(), scale) { applySessionFontSize(view) }
    }

    private fun reorderSessionTabs(order: List<String>) {
        // A runtime update may remove/add a tab while a drag is finishing.
        sessions = orderSessionTabs(sessions, order)
        sessionTabOrder = sessions.map { it.id }
        getSharedPreferences("terminal-ui-state", MODE_PRIVATE).edit()
            .putString(KEY_SESSION_TAB_ORDER, JSONArray(sessionTabOrder).toString()).apply()
    }

    private fun openTerminalWebLink(url: String): Boolean {
        if (!terminalPreferences().getBoolean(SettingsDetailActivity.KEY_OPEN_LINKS, false)) return false
        val intent = terminalLinkIntent(url) ?: return false
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            feedbackMessage = getString(R.string.terminal_link_no_browser)
        } catch (_: SecurityException) {
            feedbackMessage = getString(R.string.terminal_link_no_browser)
        }
        return true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        updateSessionNotificationFocus(hasFocus)
        if (hasFocus && keyboardRequested) requestTerminalKeyboard()
    }

    private fun updateSessionNotificationFocus(hasWindowFocus: Boolean = window.decorView.hasWindowFocus()) {
        taskCompletionVisible = activityResumed && hasWindowFocus
        val currentListener = listener ?: return
        val focused = activeSessionId?.takeIf { id ->
            activityResumed && hasWindowFocus && sessions.any { it.id == id && !it.pendingLaunch }
        }
        val service = runtime ?: return
        // Serialized after this binding's listener registration; the runtime ignores unregistered listeners.
        RuntimeCalls.execute { service.setSessionNotificationFocus(focused, currentListener) }
    }

    private val showTerminalKeyboard = Runnable {
        val view = terminalView
        if (keyboardRequested && activityStarted && view != null &&
            view.isAttachedToWindow && view.hasWindowFocus() && view.requestFocus()) {
            keyboardRequested = false
            WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun releaseTerminalFocus() {
        keyboardRequested = false
        panelRenderers.keys.toList().forEach { view ->
            view.removeCallbacks(showTerminalKeyboard)
            view.clearFocus()
            WindowCompat.getInsetsController(window, view).hide(WindowInsetsCompat.Type.ime())
        }
    }

    private fun deleteEmptyTemporaryWorkspace(id: String) {
        if (runtime == null || !workspaceSessionStateKnown) return
        val target = workspaceState.copy(selected = id)
        if (sessions.any { workspaceIncludes(it, target) }) return
        workspaceMutation { it.deleteEmptyTemporaryWorkspace(id) }
    }

    private fun requestWorkspaceSessionTermination() {
        val targets = sessions.filter(::workspaceIncludes).filter { it.id !in terminatingSessionIds }
        if (targets.isEmpty()) return
        val request = WorkspaceTerminationRequest(workspaceState.selected, targets.map { it.id })
        // Ending several sessions always asks first; only closing launch tabs skips the question.
        if (targets.all { it.pendingLaunch }) terminateWorkspaceSessions(request)
        else pendingWorkspaceTermination = request
    }

    private fun terminateWorkspaceSessions(request: WorkspaceTerminationRequest) {
        // Keep the clicked IDs, and exclude sessions moved out of the group while confirming.
        fun terminateMembers(latest: WorkspaceRegistry.State) {
            val state = latest.copy(selected = request.filter)
            request.sessionIds.forEach { id ->
                sessions.firstOrNull { it.id == id }?.let { session ->
                    if (workspaceIncludes(session, state)) terminate(id)
                }
            }
        }
        runtimeRetry.reset()
        val service = runtime
        if (service == null) {
            // Launch tabs close locally; runtime sessions report that the runtime is reconnecting.
            terminateMembers(workspaceState)
            return
        }
        val generation = bindingGeneration
        lifecycleScope.launch {
            val result = withContext(workspaceCalls) { runCatching { WorkspaceRegistry.State.parse(service.workspacesJson) } }
            if (generation != bindingGeneration) return@launch
            result.onSuccess(::terminateMembers).onFailure {
                feedbackMessage = userFacingMessage(it, R.string.term_terminate_failed)
                handleRuntimeDisconnect()
            }
        }
    }

    private fun terminate(id: String) {
        if (id in terminatingSessionIds) return
        val session = sessions.firstOrNull { it.id == id } ?: return
        if (session.pendingLaunch && session.launchError == null) {
            cancelAvfLaunch(session)
            return
        }
        if (avfLaunches.unconfirmed.any { it.id == id }) {
            avfLaunches.unconfirmed.first { it.id == id }.launchRequestId?.let {
                avfLaunches.submitted.remove(it)
                avfLaunchStartedAt.remove(it)
            }
            avfLaunches.unconfirmed = avfLaunches.unconfirmed.filterNot { it.id == id }
            renderSessionProjection()
            return
        }
        val service = runtime ?: return reportRuntimeUnavailable()
        terminatingSessionIds = requestSessionTermination(sessions, terminatingSessionIds, id)
        runCatching { service.terminateSession(id) }
            .onFailure {
                terminatingSessionIds = failSessionTermination(terminatingSessionIds, id)
                feedbackMessage = userFacingMessage(it, R.string.term_terminate_failed)
                handleRuntimeDisconnect()
            }
    }

    /** An empty [title] clears the explicit name and restores the automatic title. */
    private fun renameSession(id: String, title: String) {
        val validated = if (title.isBlank()) "" else validatedSessionTitle(title) ?: return
        val service = runtime ?: return reportRuntimeUnavailable()
        runCatching { service.renameSession(id, validated) }
            .onFailure {
                feedbackMessage = userFacingMessage(it, R.string.term_rename_failed)
                handleRuntimeDisconnect()
            }
    }

    /** Feedback for a user action that needs the runtime while it is (re)connecting. */
    private fun reportRuntimeUnavailable() {
        feedbackMessage = getString(R.string.term_runtime_connecting)
        if (activityStarted) bindRuntime()
    }

    /** Waits for the runtime binding; null once it stayed unavailable for [RUNTIME_WAIT_MS] while started. */
    private suspend fun awaitRuntime(): IRuntimeService? {
        var waited = 0L
        while (true) {
            runtime?.let { return it }
            if (activityStarted) {
                bindRuntime()
                waited += RUNTIME_POLL_MS
            }
            if (waited >= RUNTIME_WAIT_MS) return null
            delay(RUNTIME_POLL_MS)
        }
    }

    /**
     * Reads profiles and environments off the main thread (two registry transactions under a
     * cross-process file lock). A result never overwrites a value assigned after the request.
     */
    private fun refreshProfiles(then: (List<SessionProfile>) -> Unit = {}) {
        val requestedProfiles = profiles
        val requestedEnvironments = profileEnvironments
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { sessionProfiles.all() to sessionProfiles.environments().associateBy { it.id } }
            }.getOrElse { error ->
                feedbackMessage = userFacingMessage(error, R.string.term_profiles_load_failed)
                then(profiles)
                return@launch
            }
            if (profiles === requestedProfiles) profiles = loaded.first
            if (profileEnvironments === requestedEnvironments) profileEnvironments = loaded.second
            then(loaded.first)
        }
    }

    private fun refreshRuntimeChoicesForNewSession(): Boolean {
        refreshProfiles()
        if (runtime == null) {
            reportRuntimeUnavailable()
            return false
        }
        refreshRuntimeChoices()
        return true
    }

    private fun showSessionProfilePicker() {
        if (!refreshRuntimeChoicesForNewSession()) return
        sessionProfilePickerVisible = true
        showTabSwitcher()
    }

    /** Opens the full-screen tab overview over the terminal and closes the keyboard. */
    private fun showTabSwitcher() {
        // Opening the overview again cancels a pending hide from an earlier new tab.
        hideSessionBarAfterNewTab = false
        terminalView?.let { view ->
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
        }
        tabSwitcherVisible = true
    }

    private fun requestSessionTermination(session: SessionUi) {
        if (session.pendingLaunch || terminalPreferences().getBoolean(KEY_SKIP_SESSION_CLOSE_CONFIRMATION, false)) {
            terminate(session.id)
        } else {
            pendingTermination = session
        }
    }

    private fun createTemporaryWorkspace(name: String) {
        val workspace = Workspace(UUID.randomUUID().toString(), name, true)
        workspaceMutation { service -> service.saveWorkspace(workspace.json().toString()).ifEmpty { service.selectWorkspace(workspace.id) } }
    }

    private fun beginRootlessInstall(installationApproved: Boolean = false) {
        if (rootlessInstallInFlight) return
        rootlessInstallInFlight = true
        rootlessRunning = true
        rootlessCanCancel = false
        rootlessCancelling = false
        rootlessProgress = null
        rootlessSessionsBeforeInstall = sessions.mapTo(mutableSetOf()) { it.id }
        rootlessStatus = getString(R.string.rootless_installing, getString(runtimeTitleResource(rootlessInstallRuntime)))
        rootlessDetail = getString(R.string.rootless_install_detail)
        rootlessError = null
        createSession(rootlessLaunchSpec ?: builtInLaunchSpec(rootlessInstallRuntime), installationApproved)
    }

    private fun cancelRootlessInstall() {
        if (rootlessCancelling) return
        safeRuntimeCall(R.string.term_install_cancel_failed) { service ->
            rootlessCancelling = service.cancelRootlessInstallation(rootlessInstallRuntime,
                rootlessLaunchSpec?.storageId ?: "legacy")
        }
    }

    private fun builtInLaunchSpec(runtimeType: String) =
        sessionProfiles.let { store -> store.resolve(store.all().firstOrNull { it.id == SessionProfile.builtInId(requireNotNull(SessionRuntime.fromWireName(runtimeType))) }
            ?: store.builtIns().first { it.runtime.wireName == runtimeType }) }

    private fun createSession(spec: SessionLaunchSpec, installationApproved: Boolean = false) {
        if (spec.runtime == SessionRuntime.AVF) {
            avfLaunchFailure = null
            val requestId = UUID.randomUUID().toString()
            avfLaunchStartedAt[requestId] = SystemClock.elapsedRealtime()
            avfLaunches.workspaces[requestId] = selectedLaunchWorkspace
            if (installationApproved) avfLaunches.installationApproved += requestId
            val launch = avfLaunchTab(requestId, spec)
            avfLaunches.unconfirmed = avfLaunches.unconfirmed + launch
            paneState = paneState.select(launch.id)
            renderSessionProjection()
            submitPendingAvfLaunches()
        } else {
            safeRuntimeCall(R.string.term_session_create_failed) { service ->
                service.createSessionInWorkspace(spec.toJson().toString(), UUID.randomUUID().toString(), selectedLaunchWorkspace, installationApproved, 24, 80)
            }
        }
    }

    private fun submitPendingAvfLaunches() = safeRuntimeCall { service ->
        avfLaunches.unconfirmed.filter { it.launchError == null && it.launchRequestId !in avfLaunches.submitted }
            .forEach { launch ->
                val requestId = checkNotNull(launch.launchRequestId)
                val encoded = checkNotNull(launch.launchSpec).toJson().toString()
                service.createSessionInWorkspace(encoded, requestId, avfLaunches.workspaces[requestId], requestId in avfLaunches.installationApproved, 24, 80)
                avfLaunches.submitted += requestId
                avfLaunches.installationApproved -= requestId
            }
    }

    private fun syncModifierState() {
        controlPressed = terminalInputCallbacks.controlPressed
        altPressed = terminalInputCallbacks.altPressed
        shiftPressed = terminalInputCallbacks.shiftPressed
    }

    private fun updateRuntimeChoices(json: String) {
        if (rootlessLaunchSpec?.storageId?.let { it != "legacy" } == true) return
        parseRuntimeChoices(json).firstOrNull { it.id == rootlessInstallRuntime }
            ?.let { choice -> if (choice.detail.isNotBlank()) choice else choice.copy(detail = runtimeChoiceDescription(choice.id)) }
            ?.let(::showRootlessProgress)
    }

    private fun showRootlessProgress(choice: RuntimeChoiceUi) {
        rootlessProgress = choice.progress
        rootlessDetail = choice.detail
        rootlessRunning = choice.state == "CHECKING"
        rootlessCanCancel = choice.canCancelInstallation
        if (!rootlessRunning) rootlessCancelling = false
        if (choice.state == "CANCELLED") rootlessInstallInFlight = false
        choice.progress?.let {
            rootlessStatus = it.label
            rootlessError = choice.detail.takeIf { choice.state == "ERROR" }
        }
    }

    private fun runtimeChoiceDescription(runtimeType: String) = when (runtimeType) {
        "ROOTLESS_ARCH" -> getString(R.string.runtime_arch_description)
        "ROOTLESS", "ROOTLESS_UBUNTU" -> getString(R.string.runtime_rootless_description)
        "AVF" -> getString(R.string.avf_unavailable_default)
        else -> getString(R.string.runtime_native_description)
    }

    private fun terminalPreferences() = getSharedPreferences(SettingsDetailActivity.TERMINAL_PREFERENCES, MODE_PRIVATE)

    private fun handleLaunchIntent(intent: Intent) {
        intent.getStringExtra("workspace-launch")?.let { encoded ->
            val filter = intent.getStringExtra("workspace-id") ?: WorkspaceRegistry.UNASSIGNED
            if (runtime == null) {
                // Keep the extra; the launch runs once the runtime is connected.
                safeRuntimeCall { }
                return@let
            }
            intent.removeExtra("workspace-launch")
            rememberWorkspaceLayout()
            // The registry call runs in order with other workspace mutations, off the main thread.
            workspaceMutation(onSuccess = {
                runCatching { selectLaunchSpec(SessionLaunchSpec.fromJson(encoded)) }
                    .onFailure { feedbackMessage = userFacingMessage(it, R.string.term_workspace_launch_failed) }
            }) { it.selectWorkspace(filter) }
        }
        intent.getStringExtra(SessionNotificationSettings.EXTRA_SESSION_ID)?.let { id ->
            notificationSessionId = id
            if (sessions.any { it.id == id }) {
                notificationSessionId = null
                if (!workspaceState.includes(id)) {
                    // The session becomes visible once the runtime switched to its group.
                    workspaceMutation(onSuccess = { attach(id) }) {
                        it.selectWorkspace(workspaceState.memberships[id] ?: WorkspaceRegistry.UNASSIGNED)
                    }
                } else attach(id)
            }
            // Never create a replacement if the PTY owner has already lost this session.
            intent.removeExtra(SessionNotificationSettings.EXTRA_SESSION_ID)
        }
    }

    /**
     * Runs [action] on the bound runtime. A user action passes [failure] (its operation's failure
     * text) so an unavailable runtime and a failed call are reported; background calls stay quiet.
     */
    private fun safeRuntimeCall(@StringRes failure: Int? = null, action: (IRuntimeService) -> Unit) {
        runtimeRetry.reset()
        val service = runtime
        if (service == null) {
            if (failure != null) feedbackMessage = getString(R.string.term_runtime_connecting)
            if (activityStarted) bindRuntime()
            return
        }
        runCatching { action(service) }.onFailure {
            if (failure != null) feedbackMessage = userFacingMessage(it, failure)
            handleRuntimeDisconnect()
        }
    }

    private fun handleRuntimeDisconnect() {
        taskCompletions = emptyList()
        val disconnected = runtime
        // Project the failed launches without a runtime: no binder call may reach the dead service.
        runtime = null
        // Cleanup of cancelled AVF launches is retried, and confirmed, against the next connection.
        cancelCleanupRequested.clear()
        unverifiedCancelledAvfLaunches += cancelledAvfLaunches
        if (avfLaunches.unconfirmed.isNotEmpty()) {
            avfLaunches.unconfirmed = avfLaunches.unconfirmed.map {
                if (it.launchRequestId in avfLaunches.submitted)
                    it.copy(state = "LAUNCH_FAILED", launchError = getString(R.string.runtime_disconnected)) else it
            }
            renderSessionProjection()
        }
        if (rootlessRunning || rootlessInstallInFlight) {
            rootlessRunning = false
            rootlessInstallInFlight = false
            rootlessError = getString(R.string.rootless_progress_disconnected)
        }
        if (bindingRequested) {
            releaseRuntimeListeners(disconnected)
            runCatching { unbindService(connection) }
        }
        bindingGeneration++
        bindingRequested = false
        bound = false
        workspaceStartupConnected = false
        workspaceSessionStateKnown = false
        listener = null
        runtimeConnection = RuntimeConnection.Reconnecting
        if (activityStarted) mainHandler.postDelayed(reconnectRuntime, runtimeRetry.nextDelayMs())
    }

    private val runtimeRetry = ReconnectBackoff()

    private val reconnectRuntime = Runnable {
        if (activityStarted && !bindingRequested) bindRuntime()
    }

    private fun bindRuntime() {
        if (bindingRequested) return
        val generation = ++bindingGeneration
        if (runtimeConnection == RuntimeConnection.Connected) runtimeConnection = RuntimeConnection.Connecting
        listener = createRuntimeListener(generation)
        lastSessionRevision = -1L
        workspaceSessionStateKnown = false
        bindingRequested = runCatching {
            bindService(Intent(this, VmRuntimeService::class.java), connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bindingRequested) {
            // Android requires releasing the connection even when bindService returns false.
            runCatching { unbindService(connection) }
            listener = null
            if (activityStarted) mainHandler.postDelayed(reconnectRuntime, runtimeRetry.nextDelayMs())
        }
    }

}

private const val STATUS_CHIP_DELAY_MS = 500L
/** How long a new tab's launch may take before its pending session-bar hide is dropped. */
private const val NEW_TAB_BAR_WAIT_MS = 25_000L
/** Keeps the floating controls on screen past the overview's exit so their departure is seen. */
private const val NEW_TAB_BAR_HIDE_DELAY_MS = 900L
private const val RUNTIME_POLL_MS = 200L
private const val RUNTIME_WAIT_MS = 20_000L

internal fun sessionShell(runtimeType: String): String = when (runtimeType) {
    "ROOTLESS", "ROOTLESS_UBUNTU", "ROOTLESS_ARCH", "AVF" -> "/bin/bash"
    else -> "/system/bin/sh"
}

internal fun sessionInitialDirectory(runtimeType: String): String = when (runtimeType) {
    // An unspecified Native cwd is resolved to its app-private home by the runtime.
    "NATIVE" -> ""
    "ROOTLESS", "ROOTLESS_UBUNTU", "ROOTLESS_ARCH" -> "/root"
    "AVF" -> SessionProfile.AVF_HOME_DIRECTORY
    else -> "/"
}

private const val KEY_CANCELLED_AVF_LAUNCHES = "avf-launch-cancelled"
