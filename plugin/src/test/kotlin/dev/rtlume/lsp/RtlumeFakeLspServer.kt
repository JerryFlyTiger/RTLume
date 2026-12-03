package dev.rtlume.lsp

import org.eclipse.lsp4j.ConfigurationParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.launch.LSPLauncher
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-process fake slang-server, used by the fake-server tests in
 * PLAN.md §4 M2 spec 7. Runs over a real loopback socket (not stdio)
 * because [com.intellij.platform.lsp.api.LspCommunicationChannel.Socket]
 * with `startProcess = false` is the documented way to point the built-in
 * LSP client at an already-running server without spawning a process
 * (PLAN.md §4 M2 開工前偵察); the platform client connects to it exactly
 * once with no retry, so [start] must accept() before the file that
 * triggers client startup is opened.
 *
 * Deliberately minimal: only the LSP methods M2 actually needs are
 * overridden; everything else falls back to lsp4j's default no-op/null
 * implementations.
 */
class RtlumeFakeLspServer : LanguageServer, TextDocumentService, WorkspaceService {

    // Bind loopback only: a wildcard bind on macOS can get a port that another
    // program already listens on at 127.0.0.1, and the platform client connects
    // to loopback, so its connection would land in that other listener (M24-B).
    private val serverSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int = serverSocket.localPort

    private lateinit var socket: Socket
    private lateinit var launcher: Launcher<LanguageClient>

    @Volatile
    private var listening: Future<Void>? = null
    private val acceptExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "rtlume-fake-lsp-accept").apply { isDaemon = true } }

    val referencesRequests = CopyOnWriteArrayList<ReferenceParams>()
    val renameRequests = CopyOnWriteArrayList<RenameParams>()
    val definitionRequests = CopyOnWriteArrayList<DefinitionParams>()
    val executeCommandRequests = CopyOnWriteArrayList<ExecuteCommandParams>()
    val didChangeWatchedFilesRequests = CopyOnWriteArrayList<DidChangeWatchedFilesParams>()

    /**
     * Ordered log of "didChangeWatchedFiles" / "executeCommand:<command>"
     * entries, used by [dev.rtlume.project.RtlumeProjectSettingsFakeServerTest]
     * to prove the top-file re-send (PLAN.md §4 M3a spec 4) is actually
     * received *after* the platform's own `didChangeWatchedFiles` forwarding
     * for the same file change, not just "eventually".
     */
    val eventLog = CopyOnWriteArrayList<String>()

    /**
     * `true` once [initialized] has registered the capability for this
     * connection - tests that need the platform to actually forward
     * `didChangeWatchedFiles` (PLAN.md §4 M3a spec 4/6) must wait on this
     * before touching a watched file, since a client only forwards events for
     * capabilities it has dynamically registered (see
     * `LspFileListener.afterVfsChange`, `~/Developer/intellij-community`
     * `platform/lsp-impl/src/impl/platformListeners/LspFileListener.kt:66,98`).
     */
    @Volatile
    var didChangeWatchedFilesCapabilityRegistered: Boolean = false
        private set

    /**
     * Whether [initialized] registers the `workspace/didChangeWatchedFiles`
     * dynamic capability, matching what real slang-server does
     * (`~/Developer/slang-server` `src/SlangServer.cpp:298-320`). Off by
     * default so the many fake-server tests that don't care about file
     * watching don't pay for an extra round trip.
     */
    var registersDidChangeWatchedFilesCapability: Boolean = false

    /** Counts `initialize` calls - a settings Apply that restarts the client shows up as a second one. */
    val initializeRequests = AtomicInteger(0)

    /**
     * Counts `exit` notifications - the platform sends one at the end of a
     * *graceful* `shutdownExitDisconnect` (after `shutdown` succeeds), so
     * this is the observable signal that a stop/restart's background
     * shutdown sequence for a still-alive connection has actually finished,
     * not just that the client was removed from
     * [com.intellij.platform.lsp.api.LspClientManager]'s tracked list (which
     * happens synchronously, before the background work runs).
     */
    val exitRequests = AtomicInteger(0)

    var referencesResponse: List<Location> = emptyList()
    var renameResponse: WorkspaceEdit? = null
    var definitionResponse: List<Location> = emptyList()

    /**
     * Per-command `executeCommand` responses (PLAN.md §4 M6 spec 6), keyed
     * by command name - the same response is returned for every call to a
     * given command regardless of its arguments (e.g. every
     * `slang.getScope` call, whatever `hierPath` it was for). A command
     * with no entry keeps the old always-`null` behavior. Values are
     * whatever object lsp4j's own Gson should serialize as the response -
     * typically a [com.google.gson.JsonElement] tree built with
     * [com.google.gson.JsonParser.parseString].
     */
    var executeCommandResponses: Map<String, Any?> = emptyMap()

    /**
     * Per-command artificial delay (milliseconds), applied on lsp4j's own
     * dispatch thread just before [executeCommand] completes its response
     * future - a deterministic lever for races between "the response has
     * been observed" and other work triggered off the back of it (e.g.
     * [dev.rtlume.hierarchy.RtlumeHierarchyRefreshListener.TOPIC], published
     * only after [dev.rtlume.project.RtlumeCompilationSourceSync.sendCommand]'s
     * `sendRequestSync` returns). Not applied on the EDT - this runs on the
     * fake server's own single-threaded launcher - so a plain [Thread.sleep]
     * here is safe, unlike in test/EDT code. Calling [executeCommand]
     * directly (e.g. `measureCommandMillis` in
     * `testExecuteCommandDelayKnobActuallyDelays`) does not go through the
     * launcher thread, so the sleep then happens on the caller's thread
     * (possibly the EDT). A command with no entry (default) completes
     * immediately, as before.
     */
    @Volatile
    var executeCommandDelaysMillis: Map<String, Long> = emptyMap()
        set(value) {
            val max = value.values.maxOrNull() ?: 0L
            if (max > maxDelayEverMillis) maxDelayEverMillis = max
            field = value
        }

    /** Largest single delay this server has ever been configured with (survives the map being replaced or cleared). */
    @Volatile
    var maxDelayEverMillis: Long = 0L
        private set

    /** Called on the dispatch thread right after a request is recorded, before the delay. Default null; tests clear it in tearDown. */
    @Volatile
    var executeCommandHook: ((ExecuteCommandParams) -> Unit)? = null

    /** Bumped once each [executeCommand] has finished its (optional) delay: a test waits for it to reach `executeCommandRequests.size` to know no slowed request is still in flight. */
    val executeCommandCompleted = AtomicInteger(0)

    /** uri -> diagnostics to push right after didOpen for that uri. */
    var diagnosticsByUri: Map<String, List<org.eclipse.lsp4j.Diagnostic>> = emptyMap()

    /**
     * Blocks in a background thread waiting for the platform's socket
     * client to connect, then starts the lsp4j server-side listener. Must
     * be called before the file that triggers LSP client startup is opened
     * (see class KDoc: no connection retry on the client side).
     */
    fun start() {
        acceptExecutor.submit {
            socket = serverSocket.accept()
            launcher = LSPLauncher.createServerLauncher(this, socket.getInputStream(), socket.getOutputStream())
            listening = launcher.startListening()
        }
    }

    /**
     * `true` once the platform client has connected and the lsp4j listener has not finished yet. The listener
     * ends when the client shuts down gracefully (`shutdown` -> `exit` -> disconnect), when the client drops the
     * connection without sending `shutdown`, or when [stop] closes the socket. So `false` only says the
     * connection is closed, not that the whole shutdown sequence reached this server.
     * Never connected (no file opened, no fake server installed): `false`.
     * Only reflects the most recently accepted connection; a test that restarts the client in its body must
     * wait for the old connection's `exit` itself.
     */
    val hasOpenConnection: Boolean
        get() = listening?.let { !it.isDone } ?: false

    fun stop() {
        acceptExecutor.shutdownNow()
        if (::socket.isInitialized) socket.close()
        serverSocket.close()
    }

    // --- LanguageServer ---

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        initializeRequests.incrementAndGet()
        val capabilities = ServerCapabilities().apply {
            textDocumentSync = Either.forLeft(TextDocumentSyncKind.Full)
            referencesProvider = Either.forLeft(true)
            renameProvider = Either.forLeft(true) // no prepareRename support, matching real slang-server v0.3.0
            definitionProvider = Either.forLeft(true)
        }
        return CompletableFuture.completedFuture(InitializeResult(capabilities))
    }

    override fun initialized(params: InitializedParams) {
        if (!registersDidChangeWatchedFilesCapability) return
        val options = DidChangeWatchedFilesRegistrationOptions(
            listOf(FileSystemWatcher(Either.forLeft("**/.slang/**/*.json"))),
        )
        launcher.remoteProxy.registerCapability(
            RegistrationParams(
                listOf(Registration("rtlume-fake-server-file-watcher", "workspace/didChangeWatchedFiles", options)),
            ),
        ).thenRun { didChangeWatchedFilesCapabilityRegistered = true }
    }

    override fun shutdown(): CompletableFuture<Any> = CompletableFuture.completedFuture(null)

    override fun exit() {
        exitRequests.incrementAndGet()
    }

    override fun getTextDocumentService(): TextDocumentService = this

    override fun getWorkspaceService(): WorkspaceService = this

    /**
     * Pushes a server-to-client notification, e.g. `slang/activeInstanceChanged`. A [com.google.gson.JsonElement] or a
     * Map goes out as is (except a bare JsonNull, which omits `params`) and null as `"params":null`; lsp4j wraps a plain
     * String or boxed primitive (Int, Long, Boolean, ...) in a one-element array, so pass a [com.google.gson.JsonPrimitive]
     * instead. A raw endpoint call because lsp4j's LanguageClient has no such method.
     */
    fun notifyClient(method: String, params: Any?) {
        launcher.remoteEndpoint.notify(method, params)
    }

    /**
     * Server-to-client round trip: sends a `workspace/configuration` request with no items (nothing to look up, no side
     * effect, unlike `workspace/codeLens/refresh` which drops the PSI caches) and waits for the answer. lsp4j handles a
     * client's incoming messages in order, so once the answer is back every notification pushed before this call has
     * been handled by the client (and its `invokeLater` is queued on the EDT).
     */
    fun awaitClientProcessed() {
        launcher.remoteProxy.configuration(ConfigurationParams(emptyList())).get(5, TimeUnit.SECONDS)
    }

    // --- TextDocumentService ---

    override fun didOpen(params: DidOpenTextDocumentParams) {
        val uri = params.textDocument.uri
        val diagnostics = diagnosticsByUri[uri] ?: return
        launcher.remoteProxy.publishDiagnostics(PublishDiagnosticsParams(uri, diagnostics))
    }

    override fun didChange(params: DidChangeTextDocumentParams) = Unit

    override fun didClose(params: DidCloseTextDocumentParams) = Unit

    override fun didSave(params: DidSaveTextDocumentParams) = Unit

    override fun references(params: ReferenceParams): CompletableFuture<MutableList<out Location>> {
        referencesRequests.add(params)
        return CompletableFuture.completedFuture(referencesResponse.toMutableList())
    }

    override fun rename(params: RenameParams): CompletableFuture<WorkspaceEdit> {
        renameRequests.add(params)
        return CompletableFuture.completedFuture(renameResponse)
    }

    override fun definition(
        params: DefinitionParams,
    ): CompletableFuture<Either<MutableList<out Location>, MutableList<out org.eclipse.lsp4j.LocationLink>>> {
        definitionRequests.add(params)
        return CompletableFuture.completedFuture(Either.forLeft(definitionResponse.toMutableList()))
    }

    // --- WorkspaceService ---

    override fun didChangeConfiguration(params: DidChangeConfigurationParams) = Unit

    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        didChangeWatchedFilesRequests.add(params)
        eventLog.add("didChangeWatchedFiles")
    }

    override fun executeCommand(params: ExecuteCommandParams): CompletableFuture<Any> {
        executeCommandRequests.add(params)
        eventLog.add("executeCommand:${params.command}")
        try {
            executeCommandHook?.invoke(params)
            executeCommandDelaysMillis[params.command]?.takeIf { it > 0 }?.let { Thread.sleep(it) }
        } finally {
            executeCommandCompleted.incrementAndGet()
        }
        return CompletableFuture.completedFuture(executeCommandResponses[params.command])
    }
}
