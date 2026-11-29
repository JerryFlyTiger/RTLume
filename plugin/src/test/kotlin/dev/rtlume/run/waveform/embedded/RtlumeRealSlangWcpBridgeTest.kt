package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeHeavyLspTestCase
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.run.waveform.RtlumeWaveformOpener
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.io.File
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * M32 E: the one automated test with a real slang-server, the real shim and a real [WcpBridge].
 *
 * It catches the premises behind the embedded viewer going stale after a slang upgrade: slang starts
 * `surfer --wcp-initiate <port>` through PATH; the environment [EmbeddedLaunch] injects survives
 * `LspTranscodingProcess`; slang accepts the bridge's synthetic greeting and then sends `load`; the `load`
 * source is rewritten to a bridge URL that serves the file.
 *
 * Fails (does not skip) when slang-server, curl, or a clean `~/.slang/server.json` is missing. The bridge is
 * the test's own (not the app-level service) so that its threads can be joined before the platform's leak check.
 * Every embedded condition is in place before the file is opened, because the opener starts slang-server then.
 * Each method sends `slang.openWaveform` once: a second one makes slang abort.
 *
 * Known upstream issue, not a regression: slang-server ends with SIGABRT at the end of every test. Upstream's
 * `WcpClient` holds a `std::thread` that is never joined, so `~SlangServer` hits `std::terminate`. macOS leaves a
 * `slang-server-*.ips` report in `~/Library/Logs/DiagnosticReports/` for each run.
 */
class RtlumeRealSlangWcpBridgeTest : RtlumeHeavyLspTestCase() {

    private class RecHost : WcpBridge.Host {
        val shows = AtomicInteger()
        val notReady = AtomicInteger()
        val lost = CopyOnWriteArrayList<WcpTcpSession.CloseReason>()
        override fun requestShow() {
            shows.incrementAndGet()
        }

        override fun linkLost(reason: WcpTcpSession.CloseReason) {
            lost.add(reason)
        }

        override fun viewerNotReady() {
            notReady.incrementAndGet()
        }

        override fun toString() = "RecHost(shows=${shows.get()}, notReady=${notReady.get()}, lost=$lost)"
    }

    private class FakeHost : EmbeddedWaveformHost {
        override fun isSupported(): Boolean = true
        override fun show(project: com.intellij.openapi.project.Project) {}
    }

    private val rwx = PosixFilePermissions.fromString("rwxr-xr-x")

    private var tmp: Path? = null
    private var http: RtlumeSurferHttpServer? = null
    private var bridge: WcpBridge? = null
    private var origin: String? = null
    private var host: RecHost? = null
    private var page: FakeViewerPage? = null
    private var savedMode: RtlumeWaveformViewerMode? = null
    private var savedOverride: Path? = null
    private var savedHomeDir: String? = null
    private var superSetUpStarted = false
    private var snapshotTaken = false
    private var startMillis = 0L
    private val pending = CopyOnWriteArrayList<Pair<String, Future<*>>>()

    private var vcdName = "wave form.vcd"
    private val vcdText = "\$date today \$end\n\$timescale 1ns \$end\n\$scope module top \$end\n" +
        "\$var wire 1 ! clk \$end\n\$upscope \$end\n\$enddefinitions \$end\n#0\n0!\n#5\n1!\n"

    override fun setUp() {
        startMillis = System.currentTimeMillis()
        // The two precondition checks run before super.setUp(). UsefulTestCase.defaultRunBare registers
        // invokeTearDown before invokeSetUp, so tearDown always runs after a failed setUp; the flags below keep it
        // from restoring values that were never saved, and from tearing down a fixture whose setUp never started.
        assertCurlOnPath()
        assertNoUserWcpCommand()
        // Set before the call: a super.setUp() that fails half-way still needs super.tearDown() (project, error processor).
        superSetUpStarted = true
        super.setUp()
        val settings = RtlumeSettings.getInstance()
        savedMode = settings.waveformViewerMode
        savedOverride = SurferDistLocator.testOverride
        savedHomeDir = RtlumeWaveformOpener.homeDir
        snapshotTaken = true

        val dir = Files.createTempDirectory("rtlume-e")
        tmp = dir
        settings.waveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
        val dist = dir.resolve("dist")
        EmbeddedTestSupport.writeDist(dist)
        SurferDistLocator.testOverride = dist
        ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, listOf<EmbeddedWaveformHost>(FakeHost()), testRootDisposable)
        RtlumeWaveformOpener.homeDir = null

        val shimDir = RtlumeWcpShimInstaller.install(dir.resolve("shim"))
        assertNotNull("shim install failed", shimDir)
        warmUp(dir, shimDir!!)
        EmbeddedLaunch.testShimDirSource = { shimDirForLaunch(shimDir) }

        val server = RtlumeSurferHttpServer()
        http = server
        val o = server.ensureStarted()
        assertNotNull("HTTP server did not start", o)
        origin = o
        val b = WcpBridge(server)
        bridge = b
        val h = RecHost()
        host = h
        b.host = h
        page = FakeViewerPage(o!!)
        EmbeddedLaunch.testLaunchSource = null
        EmbeddedLaunch.testBridgeSource = { b }

        Files.writeString(dir.resolve(vcdName), vcdText)
    }

    /** The directory put on slang's PATH. A hook for the one-off discrimination run; normally the real shim. */
    private fun shimDirForLaunch(shimDir: Path): Path = shimDir

    override fun tearDown() {
        // Read before super.tearDown(): UsefulTestCase nulls the fields there.
        val superUp = superSetUpStarted
        val taken = snapshotTaken
        val dir = tmp
        val b = bridge
        val s = http
        val mode = savedMode
        val override = savedOverride
        val home = savedHomeDir
        val futures = pending.map { it.second }
        try {
            try {
                b?.dispose()
            } finally {
                try {
                    s?.dispose()
                } finally {
                    try {
                        if (b != null || s != null) assertNoBridgeThreads()
                    } finally {
                        try {
                            futures.forEach { it.cancel(true) }
                            // The distribution override goes first, then the two seams, then the rest.
                            if (taken) SurferDistLocator.testOverride = override
                            EmbeddedLaunch.testBridgeSource = null
                            EmbeddedLaunch.testShimDirSource = null
                            EmbeddedLaunch.testLaunchSource = null
                            if (taken) RtlumeWaveformOpener.homeDir = home
                            if (taken && mode != null) RtlumeSettings.getInstance().waveformViewerMode = mode
                        } finally {
                            if (dir != null) EmbeddedTestSupport.deleteAndAssertGone(dir)
                        }
                    }
                }
            }
        } finally {
            // Skipped only when super.setUp() never started; this cuts noise (a secondary failure would only be suppressed).
            if (superUp) super.tearDown()
        }
    }

    // ---- preconditions ----

    private fun assertCurlOnPath() {
        val path = System.getenv("PATH").orEmpty()
        val found = path.split(File.pathSeparator).filter { it.isNotEmpty() }.any { File(it, "curl").canExecute() }
        assertTrue("curl is not on PATH ($path): the WCP shim needs it to attach", found)
    }

    private fun assertNoUserWcpCommand() {
        val conf = Path.of(System.getProperty("user.home"), ".slang", "server.json")
        if (!Files.isRegularFile(conf)) return
        val text = try {
            Files.readString(conf)
        } catch (e: java.io.IOException) {
            fail("cannot read $conf, so this test cannot tell whether it overrides wcpCommand: $e")
            return
        }
        assertFalse("本機 slang 設定覆蓋了 wcpCommand ($conf)，這條測試無法在此機器上成立", text.contains("wcpCommand"))
    }

    /**
     * macOS stalls the first exec of a freshly written executable. Runs the shim and a fake `surfer` once, with a PATH
     * that holds only that fake (which exits 0) and the system directories, and no RTLUME_WCP_* variables, so the shim
     * falls through to the fake and can never reach a real surfer.
     */
    private fun warmUp(root: Path, shimDir: Path) {
        val fakeDir = root.resolve("fake")
        Files.createDirectories(fakeDir)
        val fake = fakeDir.resolve("surfer")
        Files.writeString(fake, "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(fake, rwx)
        val env = mapOf("PATH" to "$fakeDir:/usr/bin:/bin")
        for (cmd in listOf(listOf(fake.toString()), listOf(shimDir.resolve("surfer").toString(), "--wcp-initiate", "1"))) {
            val pb = ProcessBuilder(cmd)
            pb.environment().clear()
            pb.environment().putAll(env)
            pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.redirectError(ProcessBuilder.Redirect.DISCARD)
            val p = pb.start()
            if (!p.waitFor(90, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                p.waitFor(5, TimeUnit.SECONDS)
                fail("warm-up did not finish in 90s: $cmd")
            }
            assertEquals("warm-up exit of $cmd", 0, p.exitValue())
        }
    }

    private fun assertNoBridgeThreads() {
        val prefixes = listOf("RTLume WCP ", "RTLume Surfer HTTP")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var alive: List<String>
        while (true) {
            alive = Thread.getAllStackTraces().keys.filter { t -> t.isAlive && prefixes.any { t.name.startsWith(it) } }.map { it.name }
            if (alive.isEmpty() || System.nanoTime() >= deadline) break
            Thread.sleep(20)
        }
        assertTrue("leftover threads: $alive", alive.isEmpty())
    }

    // ---- helpers ----

    private fun vcdPath(): String = tmp!!.resolve(vcdName).toString()

    private fun openSource() = myFixture.addFileToProject("top.sv", "module top;\n  logic clk;\nendmodule\n").virtualFile.also {
        myFixture.configureFromExistingVirtualFile(it)
        openFileAndWaitForLspClient(it, 60)
    }

    private fun client() = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()

    /** `workspace/executeCommand` on a pooled thread, so a request that slang never answers cannot hold up the waits below. */
    private fun sendCommand(command: String, argument: Any): Future<Any?> {
        val f = ApplicationManager.getApplication().executeOnPooledThread<Any?> {
            client().sendRequestSync(15_000) { server ->
                server.workspaceService.executeCommand(ExecuteCommandParams(command, listOf(argument)))
            }
        }
        pending.add(command to f)
        return f
    }

    /** Fails before any `slang.openWaveform` when the embedded launch was not prepared: slang would then run a real surfer. */
    private fun assertEmbeddedPrepared() {
        assertEquals("embedded launch was not prepared; ${diag()}", BridgeState.ELIGIBLE, bridge!!.state)
    }

    private fun futureState(f: Future<*>): String {
        if (!f.isDone) return "isDone=false"
        return try {
            "isDone=true, result=${f.get(0, TimeUnit.MILLISECONDS)}, exception=none"
        } catch (e: java.util.concurrent.ExecutionException) {
            "isDone=true, exception=${e.cause}"
        } catch (e: Exception) {
            "isDone=true, exception=$e"
        }
    }

    private fun futuresDiag(): String =
        if (pending.isEmpty()) "none sent" else pending.joinToString("; ") { "${it.first}: ${futureState(it.second)}" }

    private fun stderrTail(): String {
        val dirs = listOfNotNull(System.getProperty("java.io.tmpdir"), System.getenv("TMPDIR"), "/tmp").distinct()
        val sb = StringBuilder()
        for (d in dirs) {
            val f = File(d, "slang-server.wcp.stderr")
            if (!f.isFile) continue
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            // An mtime before the test start means slang never rewrote it: the content is from an earlier run.
            sb.append("[").append(f).append(" mtime=").append(f.lastModified())
                .append(" testStart=").append(startMillis).append("] ").append(text.take(2048)).append("\n")
        }
        return sb.toString().ifEmpty { "(no slang-server.wcp.stderr under $dirs)" }
    }

    private fun diag(): String =
        "bridge=${bridge?.state}, host=$host, sent=[${futuresDiag()}], java.io.tmpdir=${System.getProperty("java.io.tmpdir")}, " +
            "slang stderr: ${stderrTail()}"

    private fun awaitLinked(timeoutSeconds: Long = 20) {
        val b = bridge!!
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (b.state != BridgeState.LINKED && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(50)
        }
        assertEquals("bridge did not reach LINKED within ${timeoutSeconds}s; ${diag()}", BridgeState.LINKED, b.state)
    }

    private fun parse(json: String): JsonObject = JsonParser.parseString(json).asJsonObject

    private fun typeOf(json: String): String? = parse(json).get("type")?.takeIf { it.isJsonPrimitive }?.asString

    private fun expectedUrlRegex(name: String): Regex {
        val enc = URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")
        return Regex(Regex.escape("${origin!!}/w/") + "[0-9a-f]{32}/" + Regex.escape(enc))
    }

    /** Messages the page got, until [count] arrived or 10 s passed. */
    private fun collect(vt: String, after: Long, count: Int): Pair<List<String>, Long> {
        val r = page!!.collect(vt, after, count, 10_000)
        assertEquals("expected $count message(s) for the viewer, got ${r.first}; ${diag()}", count, r.first.size)
        return r
    }

    private fun assertGreetingThenLoad(messages: List<String>): String {
        val greeting = messages.indexOfFirst { typeOf(it) == "greeting" }
        val load = messages.indexOfFirst { typeOf(it) == "command" && parse(it).get("command")?.asString == "load" }
        assertTrue("no slang greeting in $messages; ${diag()}", greeting >= 0)
        assertTrue("no load in $messages; ${diag()}", load >= 0)
        assertTrue("greeting must come before load: $messages", greeting < load)
        val commands = parse(messages[greeting]).getAsJsonArray("commands").map { it.asString }
        assertTrue("greeting commands lack waveforms_loaded: $commands", "waveforms_loaded" in commands)
        val source = parse(messages[load]).get("source").asString
        assertTrue("load source is not a bridge URL for '$vcdName': $source", expectedUrlRegex(vcdName).matches(source))
        assertTrue("load source must differ from the original path: $source", source != vcdPath())
        return source
    }

    private fun assertLspStillAnswers(file: com.intellij.openapi.vfs.VirtualFile) {
        val uri = client().descriptor.getFileUri(file)
        val symbols = ApplicationManager.getApplication().executeOnPooledThread<Any?> {
            client().sendRequestSync(15_000) { server ->
                server.textDocumentService.documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(uri)))
            }
        }
        pending.add("documentSymbol" to symbols)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!symbols.isDone && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(50)
        }
        assertTrue("documentSymbol did not return after openWaveform (worker blocked?); ${diag()}", symbols.isDone)
        assertNotNull("documentSymbol answered null after openWaveform; ${diag()}", symbols.get())
    }

    // ---- tests ----

    // E1
    fun testLoadReachesViewerOpenedAfterLink() {
        val file = openSource()
        assertEmbeddedPrepared()
        sendCommand("slang.openWaveform", vcdPath())
        awaitLinked()
        val viewer = bridge!!.openViewer()
        assertNotNull(viewer)
        val after = page!!.ready(viewer!!.vt)
        val (messages, _) = collect(viewer.vt, after, 2)
        val source = assertGreetingThenLoad(messages)
        assertTrue("slang sent load but the host was never asked to show the viewer; ${diag()}", host!!.shows.get() >= 1)
        val (status, body) = page!!.get(source)
        assertEquals(200, status)
        assertEquals(vcdText, String(body, Charsets.UTF_8))
        assertLspStillAnswers(file)
        assertTrue("link was lost: ${host!!.lost}", host!!.lost.isEmpty())
    }

    // E2
    fun testLoadReachesViewerReadyBeforeOpen() {
        val file = openSource()
        assertEmbeddedPrepared()
        val viewer = bridge!!.openViewer()
        assertNotNull(viewer)
        val after = page!!.ready(viewer!!.vt)
        sendCommand("slang.openWaveform", vcdPath())
        awaitLinked()
        val (messages, _) = collect(viewer.vt, after, 2)
        assertGreetingThenLoad(messages)
        assertLspStillAnswers(file)
    }

    // E3
    fun testSlangCommandsHeldUntilViewerReportsLoaded() {
        openSource()
        assertEmbeddedPrepared()
        sendCommand("slang.openWaveform", vcdPath())
        awaitLinked()
        val viewer = bridge!!.openViewer()
        assertNotNull(viewer)
        val after = page!!.ready(viewer!!.vt)
        val (messages, next) = collect(viewer.vt, after, 2)
        val source = assertGreetingThenLoad(messages)

        val arg = JsonObject().apply {
            addProperty("path", "top.clk")
            addProperty("recursive", false)
        }
        sendCommand("slang.addToWaveform", arg)
        val event = JsonObject().apply {
            addProperty("type", "event")
            addProperty("event", "waveforms_loaded")
            addProperty("source", source)
        }
        assertEquals(204, page!!.up(viewer.vt, event.toString()))
        val (more, _) = collect(viewer.vt, next, 1)
        val cmd = parse(more.single())
        assertEquals("unexpected message after waveforms_loaded: $more", "command", cmd.get("type")?.asString)
        assertEquals("unexpected message after waveforms_loaded: $more", "add_items", cmd.get("command")?.asString)
        assertTrue("add_items lacks top.clk: $more", more.single().contains("top.clk"))
        val items: JsonArray? = cmd.getAsJsonArray("items")
        assertNotNull("add_items has no items: $more", items)
    }
}
