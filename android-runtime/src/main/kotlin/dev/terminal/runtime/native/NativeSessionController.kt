package dev.terminal.runtime.native

import dev.terminal.protocol.SessionConnectionState
import dev.terminal.protocol.SessionController
import dev.terminal.protocol.SessionDescriptor
import dev.terminal.protocol.SessionEvent
import dev.terminal.protocol.SessionStatus
import dev.terminal.emulator.PtyProcess
import dev.terminal.emulator.KittyGraphicsTransport
import dev.terminal.runtime.session.GraphicsMediaResolver
import dev.terminal.runtime.session.PtySessionHost
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID

/** Persistent PTY sessions, owned by the runtime process rather than the Activity. */
class NativeSessionController(
    private val root: File,
    private val hostEnvironment: (String) -> Map<String, String> = { emptyMap() },
    private val releaseHostCapabilities: (String) -> Unit = {},
    private val tools: Map<String, String> = emptyMap(),
) : SessionController, dev.terminal.runtime.session.SessionMemorySource {
    private val host = PtySessionHost(TAG)
    override val events: SharedFlow<SessionEvent> get() = host.events
    override val connectionState: StateFlow<SessionConnectionState> get() = host.connectionState
    override val supportsOrderedResize = true

    override fun memoryRoots() = host.memoryRoots()

    override suspend fun create(shell: String, cwd: String, env: Map<String, String>, rows: UShort, cols: UShort): Result<SessionDescriptor> = runCatching {
        val id = "native-${UUID.randomUUID()}"
        val home = File(root, "home").apply { mkdirs() }
        val shellRc = prepareNativeShellRc(home)
        val temporary = File(root, "tmp").apply { mkdirs() }
        val media = GraphicsMediaResolver(
            listOf(
                GraphicsMediaResolver.Mapping(root.absolutePath, root.canonicalFile),
                GraphicsMediaResolver.Mapping(root.canonicalPath, root.canonicalFile),
            ),
            setOf(temporary.absolutePath, temporary.canonicalPath),
        )
        val transport = KittyGraphicsTransport(media)
        val argv = dev.terminal.runtime.session.SessionCommand.decode(env)
        val effectiveShell = shell.takeIf { it.startsWith('/') && File(it).canExecute() } ?: DEFAULT_NATIVE_SHELL
        val command = argv?.first() ?: effectiveShell
        val loginShell = env["DROID_LOGIN_SHELL"]?.toBooleanStrictOrNull() ?: true
        require(cwd.isEmpty() || (cwd.startsWith('/') && File(cwd).isDirectory)) { "Working directory does not exist: $cwd" }
        val capabilities = hostEnvironment(id)
        val environment = nativeEnvironment(home, temporary, effectiveShell,
            shellRc, env, tools, capabilities).map { (key, value) -> "$key=$value" }.toTypedArray()
        val workingDirectory = cwd.ifEmpty { home.absolutePath }
        val process = try { PtyProcess.start(
            command, workingDirectory, argv?.toTypedArray() ?: if (loginShell) arrayOf(command, "-l") else arrayOf(command), environment,
            rows.toInt(), cols.toInt(), 0, 0,
        ) } catch (failure: Exception) { releaseHostCapabilities(id); throw failure }
        val descriptor = SessionDescriptor(id, "Native shell", command, workingDirectory, System.currentTimeMillis(), rows, cols, SessionStatus.RUNNING)
        host.start(descriptor, process, transport) { releaseHostCapabilities(id) }
        descriptor
    }

    override suspend fun list(): Result<List<SessionDescriptor>> = Result.success(host.list())
    override suspend fun attach(sessionId: String): Result<SessionDescriptor> = runCatching { host.attach(sessionId) }
    override suspend fun detach(sessionId: String): Result<Unit> = host.detach(sessionId)
    override suspend fun resize(sessionId: String, rows: UShort, cols: UShort): Result<SessionDescriptor> =
        runCatching { host.resize(sessionId, rows, cols) }
    override suspend fun resizeOrdered(sessionId: String, rows: UShort, cols: UShort, barrier: Any): Result<SessionDescriptor> =
        runCatching { host.resizeOrdered(sessionId, rows, cols, barrier) }
    override suspend fun write(sessionId: String, bytes: ByteArray): Result<Int> = runCatching { host.write(sessionId, bytes) }
    override suspend fun terminate(sessionId: String, signal: Int): Result<Unit> = runCatching {
        val entry = host.entry(sessionId)
        entry.process.terminate(signal)
        // Host capabilities end with the explicit close, not when the process is finally reaped.
        entry.release()
        host.remove(sessionId, entry)
        entry.process.close()
    }
    override fun close() {
        host.detachAll().forEach { entry ->
            entry.process.terminate(SIGKILL)
            entry.release()
            entry.process.close()
        }
        host.shutdown()
    }

    private companion object {
        const val TAG = "NativeSessionController"
        const val SIGKILL = 9
    }
}

/** Writes the app-owned interactive-shell defaults without modifying a user's profile. */
internal fun prepareNativeShellRc(home: File): File = File(home.parentFile, "shell/managed-shrc").apply {
    parentFile!!.mkdirs()
    val content =
        """
        # TERM managed defaults. User configuration belongs in ~/.termrc.
        umask 077
        # Emit prompt boundaries directly to the PTY, outside PS1 width accounting.
        case ${'$'}- in *i*) DROID_PROMPT_MARKERS=1 ;; esac
        PS1='${'$'}(droid_status=${'$'}?
        if [ "${'$'}{DROID_PROMPT_MARKERS-}" = 1 ]; then
          printf "\033]133;D;%s\007\033]133;A\007" "${'$'}droid_status" > /dev/tty
        fi
        p=${'$'}PWD; h=${'$'}HOME
        case "${'$'}p" in
          "${'$'}h"|"${'$'}h"/*) ;;
          *) p=${'$'}(pwd -P); h=${'$'}(cd -- "${'$'}HOME" && pwd -P) || h=${'$'}HOME ;;
        esac
        case "${'$'}p" in
          "${'$'}h") printf "%s" "~" ;;
          "${'$'}h"/*) printf "%s" "~/${'$'}{p#"${'$'}h"/}" ;;
          *) printf "%s" "${'$'}PWD" ;;
        esac)'
        # mksh needs non-printing delimiters so ANSI codes do not shift the input cursor.
        # Only the Android mksh prompt uses this encoding; other shells keep plain text.
        if [ -z "${'$'}{NO_COLOR-}" ] && [ "${'$'}{TERM-dumb}" != dumb ]; then
          if [ -n "${'$'}{KSH_VERSION-}" ]; then
            droid_mark=${'$'}(printf '\001')
            droid_cr=${'$'}(printf '\r')
            droid_esc=${'$'}(printf '\033')
            PS1="${'$'}droid_mark${'$'}droid_cr${'$'}droid_mark${'$'}droid_esc[0;32m${'$'}droid_mark${'$'}PS1${'$'}droid_mark${'$'}droid_esc[0m${'$'}droid_mark \${'$'} "
            PS2="${'$'}droid_mark${'$'}droid_cr${'$'}droid_mark${'$'}droid_esc[1;33m${'$'}droid_mark> ${'$'}droid_mark${'$'}droid_esc[0m${'$'}droid_mark"
            unset droid_mark droid_cr droid_esc
          else
            PS1="${'$'}PS1 \${'$'} "
          fi
          # Probe the installed tools: Android versions and user-provided binaries differ.
          # auto keeps redirected output and pipelines free of colour escapes.
          if command ls --color=auto -d / >/dev/null 2>&1; then
            alias ls='ls --color=auto'
          fi
          command grep --color=auto x /dev/null >/dev/null 2>&1
          if [ "${'$'}?" -le 1 ]; then
            alias grep='grep --color=auto'
          fi
        else
          PS1="${'$'}PS1 \${'$'} "
        fi
        # mksh has no PS0. Opt into echoed-input boundaries after the visible prompt.
        # Keep the OSC outside prompt width accounting, including with NO_COLOR/TERM=dumb.
        if [ "${'$'}{DROID_PROMPT_MARKERS-}" = 1 ] && [ -n "${'$'}{KSH_VERSION-}" ]; then
          droid_mark=${'$'}(printf '\001'); droid_cr=${'$'}(printf '\r')
          droid_esc=${'$'}(printf '\033'); droid_bel=${'$'}(printf '\007')
          case "${'$'}PS1" in "${'$'}droid_mark"*) ;; *) PS1="${'$'}droid_mark${'$'}droid_cr${'$'}droid_mark${'$'}PS1" ;; esac
          PS1="${'$'}PS1${'$'}droid_mark${'$'}droid_esc]133;B;droid=mksh${'$'}droid_bel${'$'}droid_mark"
          case "${'$'}{PS2-> }" in "${'$'}droid_mark"*) ;; *) PS2="${'$'}droid_mark${'$'}droid_cr${'$'}droid_mark${'$'}{PS2-> }" ;; esac
          PS2="${'$'}PS2${'$'}droid_mark${'$'}droid_esc]133;B;droid=mksh-continuation${'$'}droid_bel${'$'}droid_mark"
          unset droid_mark droid_cr droid_esc droid_bel
        fi
        # Legacy files may contain user additions after the former generated
        # defaults. Preserve and source the whole file; never guess away edits.
        if [ -f "${'$'}HOME/.droid-shrc" ]; then . "${'$'}HOME/.droid-shrc"; fi
        if [ -f "${'$'}HOME/.termrc" ]; then . "${'$'}HOME/.termrc"; fi
        """.trimIndent() + System.lineSeparator()
    if (!isFile || readText() != content) {
        val stage = File.createTempFile(".managed-shrc-", ".tmp", parentFile)
        try {
            stage.writeText(content)
            check(stage.renameTo(this)) { "Cannot activate managed Native shell configuration" }
        } finally { stage.delete() }
    }
}
