package dev.rtlume.run.waveform

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeHeavyLspTestCase
import dev.rtlume.lsp.RtlumeLspClientDescriptor
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.SlangWcpSentinel
import dev.rtlume.run.waveform.embedded.EmbeddedTestSupport
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * M33 S3: the sentinel gate in [RtlumeWaveformOpener] against a real slang-server and a fake WCP viewer.
 *
 * The viewer is a python script named `surfer` (so the surfer layer of the fallback applies), put into
 * `.slang/local/server.json` as `wcpCommand` before the file is opened. It closes its socket after the first `load`
 * (`close-after-load`) or stays connected (`keep-open`). Whether slang crashed is judged while the test runs, never
 * from an exit code: a real slang aborts at the end of every run that has connected WCP (see
 * [dev.rtlume.run.waveform.embedded.RtlumeRealSlangWcpBridgeTest]; upstream `WcpClient` never joins its thread).
 * So: the client is still Running, no "stopped unexpectedly" notification, and documentSymbol still answers.
 *
 * T4 covers a viewer that connects but never answers slang's greeting (`no-greeting`).
 *
 * Fails (does not skip) when slang-server is missing, like the other real-server tests.
 */
class RtlumeRealSlangWcpSentinelTest : RtlumeHeavyLspTestCase() {

    private class RecordingFallback : RtlumeWaveformOpener.Fallback {
        val externalViewerCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val systemDefaultCalls = CopyOnWriteArrayList<String>()
        val surferCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val total: Int get() = externalViewerCalls.size + systemDefaultCalls.size + surferCalls.size

        override fun openWithExternalViewer(path: String, viewerPath: String) {
            externalViewerCalls.add(path to viewerPath)
        }

        override fun openWithSystemDefault(path: String) {
            systemDefaultCalls.add(path)
        }

        override fun openWithSurfer(path: String, surferPath: String) {
            surferCalls.add(path to surferPath)
        }

        override fun toString() = "fallback(external=$externalViewerCalls, systemDefault=$systemDefaultCalls, surfer=$surferCalls)"
    }

    private val rwx = PosixFilePermissions.fromString("rwxr-xr-x")
    private val recordingFallback = RecordingFallback()
    private val notifications = CopyOnWriteArrayList<Notification>()
    private var notificationDisposable: Disposable? = null

    private var tmp: Path? = null
    private var savedMode: RtlumeWaveformViewerMode? = null
    private var savedExternalPath: String? = null
    private var savedHomeDir: String? = null
    private var savedFallback: RtlumeWaveformOpener.Fallback? = null
    private var superSetUpStarted = false
    private var snapshotTaken = false
    // Set per test in setUp: JUnit3 builds every test instance before the first one runs.
    private var startMillis = 0L

    private val vcdText = "\$date today \$end\n\$timescale 1ns \$end\n\$scope module top \$end\n" +
        "\$var wire 1 ! clk \$end\n\$upscope \$end\n\$enddefinitions \$end\n#0\n0!\n#5\n1!\n"

    override fun setUp() {
        startMillis = System.currentTimeMillis()
        // The flags keep tearDown from restoring values that were never saved.
        superSetUpStarted = true
        super.setUp()
        val settings = RtlumeSettings.getInstance()
        savedMode = settings.waveformViewerMode
        savedExternalPath = settings.externalWaveformViewerPath
        savedHomeDir = RtlumeWaveformOpener.homeDir
        savedFallback = RtlumeWaveformOpener.fallback
        snapshotTaken = true

        settings.waveformViewerMode = RtlumeWaveformViewerMode.EXTERNAL
        settings.externalWaveformViewerPath = ""
        RtlumeWaveformOpener.homeDir = null
        RtlumeWaveformOpener.fallback = recordingFallback

        val dir = Files.createTempDirectory("rtlume-s3")
        tmp = dir
        // slang splits wcpCommand on spaces without quoting.
        assertFalse("temp dir path contains whitespace: $dir", dir.toString().any { it.isWhitespace() })
        Files.writeString(dir.resolve("wave.vcd"), vcdText)
        Files.writeString(dir.resolve("mode"), "close-after-load")
        Files.writeString(dir.resolve("events.log"), "")
        val surfer = dir.resolve("surfer")
        Files.writeString(surfer, FAKE_SURFER)
        Files.setPosixFilePermissions(surfer, rwx)
        warmUp(surfer)
        // Truncate: the warm-up logged an ARGV line.
        Files.writeString(dir.resolve("events.log"), "")

        val disposable = Disposer.newDisposable()
        notificationDisposable = disposable
        project.messageBus.connect(disposable).subscribe(
            Notifications.TOPIC,
            object : Notifications {
                override fun notify(notification: Notification) {
                    notifications.add(notification)
                }
            },
        )
    }

    override fun tearDown() {
        // Read before super.tearDown(): UsefulTestCase nulls the fields there.
        val superUp = superSetUpStarted
        val taken = snapshotTaken
        val dir = tmp
        val mode = savedMode
        val external = savedExternalPath
        val home = savedHomeDir
        val originalFallback = savedFallback
        val disposable = notificationDisposable
        val surferMarker = dir?.resolve("surfer")?.toString()
        try {
            try {
                try {
                    // A failed test can leave the opener task running; restoring the fallback first would let it open for real.
                    if (superUp) waitForOpenerLockReleased(15_000)
                    if (superUp) measure("S3-DONE ${getName()}")
                } finally {
                    // Process-wide state: restore it even if the wait above throws, or later test classes inherit it.
                    if (taken) {
                        if (originalFallback != null) RtlumeWaveformOpener.fallback = originalFallback
                        RtlumeWaveformOpener.homeDir = home
                        val settings = RtlumeSettings.getInstance()
                        if (mode != null) settings.waveformViewerMode = mode
                        if (external != null) settings.externalWaveformViewerPath = external
                    }
                }
            } finally {
                try {
                    if (disposable != null) Disposer.dispose(disposable)
                } finally {
                    if (dir != null) EmbeddedTestSupport.deleteAndAssertGone(dir)
                }
            }
        } finally {
            try {
                if (superUp) super.tearDown()
            } finally {
                if (surferMarker != null) assertNoFakeSurferLeft(surferMarker)
            }
        }
    }

    // ---- preconditions / process hygiene ----

    /** Bounded wait for the opener's lock; on timeout only prints, so the remaining clean-up still runs. */
    private fun waitForOpenerLockReleased(timeoutMillis: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (RtlumeWaveformOpener.lockForTest(project).isLocked) {
            if (System.nanoTime() >= deadline) {
                println("S3 tearDown: opener lock still held after ${timeoutMillis}ms")
                return
            }
            Thread.sleep(50)
        }
    }

    /** macOS stalls the first exec of a freshly written executable. Runs the fake with non-WCP arguments, so it exits at once. */
    private fun warmUp(surfer: Path) {
        val pb = ProcessBuilder(surfer.toString(), "warm-up")
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        val p = pb.start()
        if (!p.waitFor(90, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            p.waitFor(5, TimeUnit.SECONDS)
            fail("warm-up did not finish in 90s")
        }
        assertEquals("warm-up exit", 0, p.exitValue())
    }

    private fun fakeSurferProcesses(marker: String) =
        ProcessHandle.allProcesses().filter { h -> h.info().commandLine().map { it.contains(marker) }.orElse(false) }.toList()

    /** The fake ends when slang closes the socket (the client is stopped by then) and by its own 120 s alarm. */
    private fun assertNoFakeSurferLeft(marker: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var alive = fakeSurferProcesses(marker)
        while (alive.isNotEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50)
            alive = fakeSurferProcesses(marker)
        }
        if (alive.isNotEmpty()) {
            val desc = alive.map { "${it.pid()}: ${it.info().commandLine().orElse("?")}" }
            alive.forEach { it.destroyForcibly() }
            fail("fake surfer still alive after tearDown: $desc")
        }
    }

    // ---- helpers ----

    private fun dir(): Path = tmp!!

    private fun surferPath(): String = dir().resolve("surfer").toString()

    private fun vcdPath(): String = dir().resolve("wave.vcd").toString()

    private fun setMode(mode: String) {
        Files.writeString(dir().resolve("mode"), mode)
    }

    private fun events(): List<String> = Files.readAllLines(dir().resolve("events.log"))

    private fun count(prefix: String): Int = events().count { it.startsWith(prefix) }

    private fun client(): LspClient = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()

    private fun sentinelOf(c: LspClient): SlangWcpSentinel? = (c.descriptor as RtlumeLspClientDescriptor).wcpSentinel

    private fun diag(): String {
        val c = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).firstOrNull()
        return "sentinel=${c?.let { sentinelOf(it)?.state }}, clientState=${c?.state}, events=${events()}, " +
            "$recordingFallback, notifications=${notifications.map { it.content }}, wcpStderr=${wcpLogTail("stderr")}, " +
            "wcpStdout=${wcpLogTail("stdout")}"
    }

    /** Tail of the viewer's output that slang redirects to `$TMPDIR/slang-server.wcp.<stream>`; the mtime shows a stale file. */
    private fun wcpLogTail(stream: String): String {
        val dirs = listOfNotNull(System.getProperty("java.io.tmpdir"), System.getenv("TMPDIR"), "/tmp").distinct()
        val sb = StringBuilder()
        for (d in dirs) {
            val f = File(d, "slang-server.wcp.$stream")
            if (!f.isFile) continue
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            // An mtime before the test start means slang never rewrote it: the content is from an earlier run.
            sb.append("[").append(f).append(" mtime=").append(f.lastModified())
                .append(" testStart=").append(startMillis).append("] ").append(text.takeLast(2048)).append("\n")
        }
        return sb.toString().ifEmpty { "(no slang-server.wcp.$stream under $dirs)" }
    }

    /** Bounded poll with the IDE event queue pumped; fails with [what] and the current state. */
    private fun waitFor(what: String, timeoutMillis: Long = 15_000, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!cond()) {
            if (System.nanoTime() >= deadline) fail("timed out after ${timeoutMillis}ms waiting for $what; ${diag()}")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(5)
        }
    }

    /** Only valid once the opener was seen inside its lock (a fallback call or a LOAD); before that the lock is still free. */
    private fun waitForOpenerDone() {
        waitFor("the opener to release its lock") { !RtlumeWaveformOpener.lockForTest(project).isLocked }
    }

    /** Writes `.slang/local/server.json` before the file is opened, because slang reads wcpCommand at start-up. */
    private fun startClientWithFakeSurfer(): VirtualFile {
        val psiFile = myFixture.addFileToProject("top.sv", "module top;\n  logic clk;\nendmodule\n")
        val root = psiFile.virtualFile.parent
        WriteAction.runAndWait<RuntimeException> {
            val localConfDir = VfsUtil.createDirectoryIfMissing(root, ".slang/local")
            val file = localConfDir.findChild("server.json") ?: localConfDir.createChildData(this, "server.json")
            // local layer beats the user layer for scalar fields, so a wcpCommand in ~/.slang/server.json cannot interfere.
            file.setBinaryContent("{\n  \"wcpCommand\": \"${surferPath()} --wcp-initiate {}\"\n}\n".toByteArray())
        }
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile, 60)
        waitFor("the client to be Running") { client().state == LspServerState.Running }
        val s = sentinelOf(client())
        assertNotNull("descriptor has no wcpSentinel; ${diag()}", s)
        assertEquals("a fresh descriptor's sentinel must be FRESH", SlangWcpSentinel.State.FRESH, s!!.state)
        return psiFile.virtualFile
    }

    private fun assertNoCrash(file: VirtualFile, what: String) {
        val c = client()
        assertEquals("$what: client is not Running; ${diag()}", LspServerState.Running, c.state)
        assertTrue(
            "$what: unexpected-stop notification: ${notifications.map { it.content }}",
            notifications.none { it.content.contains("stopped unexpectedly") },
        )
        val uri = c.descriptor.getFileUri(file)
        val symbols = ApplicationManager.getApplication().executeOnPooledThread<Any?> {
            c.sendRequestSync(15_000) { server ->
                server.textDocumentService.documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(uri)))
            }
        }
        waitFor("documentSymbol to return ($what)", 20_000) { symbols.isDone }
        assertNotNull("$what: documentSymbol answered null; ${diag()}", symbols.get())
    }

    private fun linkLostNotifications() = notifications.filter { it.content.contains("lost its WCP connection") }

    private fun notConnectedNotifications() = notifications.filter { it.content.contains("hasn't connected") }

    /** T1 steps 1-3 (shared with T3): open, first openWaveform, wait for the viewer's load and for DEAD. Returns the source file. */
    private fun firstOpenUntilDead(): VirtualFile {
        setMode("close-after-load")
        val file = startClientWithFakeSurfer()
        val sentinel = sentinelOf(client())!!
        val t0 = System.nanoTime()
        var linkedMs = -1L
        var deadMs = -1L
        fun sample() {
            val ms = (System.nanoTime() - t0) / 1_000_000
            when (sentinel.state) {
                SlangWcpSentinel.State.LINKED -> if (linkedMs < 0) linkedMs = ms
                SlangWcpSentinel.State.DEAD -> {
                    if (linkedMs < 0) linkedMs = -2L
                    if (deadMs < 0) deadMs = ms
                }
                else -> {}
            }
        }
        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("one CONNECT and one LOAD from the fake viewer") {
            sample()
            count("CONNECT") >= 1 && count("LOAD") >= 1
        }
        waitFor("the first open to finish") {
            sample()
            !RtlumeWaveformOpener.lockForTest(project).isLocked
        }
        val stateAtSettled = sentinel.state
        waitFor("sentinel to reach DEAD") {
            sample()
            sentinel.state == SlangWcpSentinel.State.DEAD
        }
        measure(
            "S3-MEASURE ${getName()} firstOpen: msToLINKED=$linkedMs (-2 = never seen LINKED), msToDEAD=$deadMs, " +
                "stateAtOpenerDone=$stateAtSettled, connect=${count("CONNECT")}, load=${count("LOAD")}",
        )
        assertEquals("one CONNECT after the first open; ${diag()}", 1, count("CONNECT"))
        return file
    }

    /**
     * Printed, and appended to the file named by RTLUME_S3_MEASURE_FILE when set (Gradle only logs failures).
     * Local measuring only; CI does not set it.
     */
    private fun measure(line: String) {
        println(line)
        val target = System.getenv("RTLUME_S3_MEASURE_FILE") ?: return
        try {
            File(target).appendText(line + "\n")
        } catch (e: java.io.IOException) {
            println("S3 measure: cannot write $target: $e")
        }
    }

    /** slang's own showInfo for every openWaveform command that reaches it (SlangServer.cpp); the only direct sign of "slang received it". */
    private fun openingNotifications() = notifications.filter { it.content.contains("Opening waveform from") }

    /** Waits (bounded) until [expected] such notifications arrived, then lets a further 500 ms pass to see none extra show up. */
    private fun awaitOpeningNotifications(expected: Int): List<Notification> {
        waitFor("$expected 'Opening waveform from' notification(s)") { openingNotifications().size >= expected }
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
        while (System.nanoTime() < until) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(10)
        }
        val seen = openingNotifications()
        assertEquals("'Opening waveform from' notifications; ${diag()}", expected, seen.size)
        return seen
    }

    // ---- tests ----

    fun testSecondOpenAfterViewerDisconnectFallsBackWithoutCrash() {
        val file = firstOpenUntilDead()
        assertEquals("first open must not fall back; ${diag()}", 0, recordingFallback.total)

        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("a fallback call for the second open") { recordingFallback.total >= 1 }
        waitForOpenerDone()

        assertEquals("exactly one fallback call; ${diag()}", 1, recordingFallback.total)
        assertEquals("surfer layer expected; ${diag()}", 1, recordingFallback.surferCalls.size)
        val (path, surfer) = recordingFallback.surferCalls.single()
        assertEquals(vcdPath(), path)
        assertEquals(File(surferPath()).canonicalPath, File(surfer).canonicalPath)
        assertEquals("link-lost notification; ${diag()}", 1, linkLostNotifications().size)
        // slang saw exactly the first open; the viewer events alone cannot show that, since a slang abort leaves them unchanged.
        val opening = awaitOpeningNotifications(1)
        assertTrue("first open is the creating one: ${opening.map { it.content }}", opening[0].content.contains("(creating WCP)"))
        assertNoCrash(file, "after the second open")
    }

    fun testSecondOpenWhileViewerConnectedIsSent() {
        setMode("keep-open")
        val file = startClientWithFakeSurfer()
        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("the first LOAD") { count("LOAD") >= 1 }
        waitForOpenerDone()
        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("the second LOAD") { count("LOAD") >= 2 }
        waitForOpenerDone()

        assertEquals("one connection; ${diag()}", 1, count("CONNECT"))
        assertEquals("two loads; ${diag()}", 2, count("LOAD"))
        val opening = awaitOpeningNotifications(2)
        assertTrue("first open creates WCP: ${opening.map { it.content }}", opening[0].content.contains("(creating WCP)"))
        assertTrue("second open reuses WCP: ${opening.map { it.content }}", opening[1].content.contains("(reusing WCP)"))
        assertEquals("no fallback; ${diag()}", 0, recordingFallback.total)
        assertTrue("no link-lost notification; ${diag()}", linkLostNotifications().isEmpty())
        assertTrue("no not-connected notification; ${diag()}", notConnectedNotifications().isEmpty())
        assertEquals("sentinel; ${diag()}", SlangWcpSentinel.State.LINKED, sentinelOf(client())!!.state)
        assertNoCrash(file, "with the viewer connected")
    }

    fun testRestartGivesFreshSentinelAndReconnects() {
        val file = firstOpenUntilDead()
        val oldClient = client()
        val oldSentinel = sentinelOf(oldClient)!!
        assertEquals(SlangWcpSentinel.State.DEAD, oldSentinel.state)
        // Only before the restart: the old slang may abort while it is stopped (known upstream behaviour).
        assertNoCrash(file, "before the restart")

        LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(RtlumeLspIntegrationProvider::class.java)
        waitFor("a new client (not the old instance) to reach Running", 30_000) {
            LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
                .any { it !== oldClient && it.state == LspServerState.Running }
        }
        // Keeps client() (getClients().first()) from returning the old instance; whether the restart path
        // removes it synchronously is unverified.
        waitFor("the old client to be gone", 30_000) {
            LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).none { it === oldClient }
        }
        val newClient = client()
        val newSentinel = sentinelOf(newClient)
        assertNotNull("the restarted descriptor has no wcpSentinel; ${diag()}", newSentinel)
        assertNotSame("the restarted descriptor reuses the old sentinel", oldSentinel, newSentinel)
        assertEquals("new sentinel must be FRESH; ${diag()}", SlangWcpSentinel.State.FRESH, newSentinel!!.state)

        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("a second CONNECT after the restart") { count("CONNECT") >= 2 }
        waitFor("the second LOAD") { count("LOAD") >= 2 }
        waitForOpenerDone()
        assertEquals("connections; ${diag()}", 2, count("CONNECT"))
        assertEquals("no fallback after the restart; ${diag()}", 0, recordingFallback.total)
    }

    /**
     * M33 S4: the viewer connects but never answers slang's greeting (`no-greeting`).
     *
     * - Upstream `include/ast/WcpClient.h:151-156`: the constructor runs `initClient(); runViewer(); greet();` synchronously,
     *   and `src/ast/WcpClient.cpp:131-203` `greet()` waits 2.0 s for the viewer's greeting, then prints `WCP timed out waiting
     *   for server greeting` and `stop()`s. So the `(creating WCP)` `executeCommand` returns only after that timeout.
     * - `SlangServer.cpp:626` still calls `loadWaveform` on the stopped client; `sendBuffer` (`WcpClient.h:83-95`) prints
     *   `WCP send failed: ...`. Either line turns the sentinel DEAD, so this test does not pin the classification of the
     *   timeout line alone; `SlangWcpSentinelTest` does.
     * - The opener's send limit (`SEND_TIMEOUT_MILLIS` = 10 s) is longer than 2 s, so when the first open returns the sentinel is
     *   already DEAD. A "second open inside the 2 s window" cannot happen through the opener.
     *
     * This guards both: the send limit plus the post-send wait (500 ms) stays above slang's greeting timeout (otherwise the
     * sentinel is still LINKED when the lock is released and the next open would reach slang's `(creating WCP)` over a stopped
     * client: SIGABRT), and the next open is blocked. The send itself must not time out either (no "may be stuck" warning).
     */
    fun testViewerWithoutGreetingIsDeadWhenOpenReturnsThenFallsBackWithoutCrash() {
        setMode("no-greeting")
        val file = startClientWithFakeSurfer()
        val sentinel = sentinelOf(client())!!
        val t0 = System.nanoTime()
        var linkedMs = -1L
        var deadMs = -1L
        fun sample() {
            val ms = (System.nanoTime() - t0) / 1_000_000
            when (sentinel.state) {
                SlangWcpSentinel.State.LINKED -> if (linkedMs < 0) linkedMs = ms
                SlangWcpSentinel.State.DEAD -> {
                    if (linkedMs < 0) linkedMs = -2L
                    if (deadMs < 0) deadMs = ms
                }
                else -> {}
            }
        }

        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("one CONNECT from the fake viewer") {
            sample()
            count("CONNECT") >= 1
        }
        waitFor("the first open to finish") {
            sample()
            !RtlumeWaveformOpener.lockForTest(project).isLocked
        }
        sample()
        val stateAtOpenerDone = sentinel.state
        val msAtOpenerDone = (System.nanoTime() - t0) / 1_000_000
        // Before the assertions, so the numbers survive a failed premise.
        measure(
            "S4-MEASURE ${getName()}: msToLINKED=$linkedMs, msToDEAD=$deadMs, firstOpenDoneAt=${msAtOpenerDone}ms, " +
                "stateAtOpenerDone=$stateAtOpenerDone, gotGreeting=${count("GOT_GREETING")}, load=${count("LOAD")}",
        )
        assertEquals(
            "the sentinel must be DEAD when the first open returns (at ${msAtOpenerDone}ms, msToLINKED=$linkedMs, " +
                "msToDEAD=$deadMs); ${diag()}",
            SlangWcpSentinel.State.DEAD,
            stateAtOpenerDone,
        )
        // Pins the no-greeting path: in close-after-load the fake never writes GOT_GREETING and slang turns DEAD within
        // ~70 ms, which would satisfy the premise above just as well.
        assertEquals("the fake viewer must have taken the no-greeting path; ${diag()}", 1, count("GOT_GREETING"))
        assertEquals("slang's load goes to a closed fd, the viewer never sees it; ${diag()}", 0, count("LOAD"))
        assertTrue("the first open must wait out slang's 2 s greeting timeout (${msAtOpenerDone}ms)", msAtOpenerDone >= 2_000)
        assertTrue("no 'may be stuck' warning; ${diag()}", notifications.none { it.content.contains("may be stuck") })
        assertEquals("no fallback for the first open; ${diag()}", 0, recordingFallback.total)

        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("a fallback call for the second open") { recordingFallback.total >= 1 }
        waitForOpenerDone()

        assertEquals("exactly one fallback call; ${diag()}", 1, recordingFallback.total)
        assertEquals("surfer layer expected; ${diag()}", 1, recordingFallback.surferCalls.size)
        val (path, surfer) = recordingFallback.surferCalls.single()
        assertEquals(vcdPath(), path)
        assertEquals(File(surferPath()).canonicalPath, File(surfer).canonicalPath)
        assertEquals("link-lost notification; ${diag()}", 1, linkLostNotifications().size)
        val opening = awaitOpeningNotifications(1)
        assertTrue("first open is the creating one: ${opening.map { it.content }}", opening[0].content.contains("(creating WCP)"))
        assertEquals("one CONNECT after the second open; ${diag()}", 1, count("CONNECT"))
        assertNoCrash(file, "after the second open")
    }

    private companion object {
        val FAKE_SURFER = """
            #!/usr/bin/env python3
            import os, sys, json, socket, signal, time
            signal.alarm(120)  # self-limit: never outlive a killed server
            D = os.path.dirname(os.path.abspath(__file__))

            def ev(s):
                with open(os.path.join(D, "events.log"), "a") as f:
                    f.write(s + "\n")
                    f.flush()

            if len(sys.argv) != 3 or sys.argv[1] != "--wcp-initiate":
                ev("ARGV " + " ".join(sys.argv[1:]))
                sys.exit(0)
            port = int(sys.argv[2])
            try:
                mode = open(os.path.join(D, "mode")).read().strip()
            except OSError:
                mode = "close-after-load"
            s = None
            for i in range(40):
                try:
                    s = socket.create_connection(("127.0.0.1", port), timeout=2)
                    break
                except OSError:
                    time.sleep(0.05)
            if s is None:
                ev("GAVE_UP")
                sys.exit(1)
            ev("CONNECT")
            s.settimeout(None)
            buf = b""

            def recv_msg():
                global buf
                while b"\0" not in buf:
                    d = s.recv(4096)
                    if not d:
                        return None
                    buf += d
                m, buf = buf.split(b"\0", 1)
                return m

            def is_load(m):
                try:
                    return json.loads(m).get("command") == "load"
                except Exception:
                    return False

            if mode == "no-greeting":
                first = True
                while True:
                    m = recv_msg()
                    if m is None:
                        break
                    if first:
                        first = False
                        ev("GOT_GREETING")
                    elif is_load(m):
                        ev("LOAD")
                s.close()
                sys.exit(0)

            recv_msg()
            s.sendall(json.dumps({"type": "greeting", "version": "0", "commands": ["add_items", "get_item_list", "get_item_info", "focus_item", "load", "add_variables"]}).encode() + b"\0")
            if mode == "keep-open":
                while True:
                    m = recv_msg()
                    if m is None:
                        break
                    if is_load(m):
                        ev("LOAD")
                    s.sendall(json.dumps({"type": "response", "command": "ack"}).encode() + b"\0")
            else:
                while True:
                    m = recv_msg()
                    if m is None:
                        break
                    if is_load(m):
                        ev("LOAD")
                        break
            s.close()
        """.trimIndent() + "\n"
    }
}
