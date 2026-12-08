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
import com.intellij.testFramework.JUnit38AssumeSupportRunner
import org.junit.Assume
import org.junit.runner.RunWith

/**
 * M33 S5b: the WCP sentinel under the real `darkfield-lsp` (which wraps slang-server), with a fake WCP viewer.
 *
 * The plugin starts `darkfield-lsp --slang-server <slang> [--uvm-src ...]`. slang's stderr is inherited by darkfield, so
 * slang's `WCP ...` lines and `INFO: Server started with pid:` reach [SlangWcpSentinel] unchanged. When slang's stdout
 * closes (killed, crashed) darkfield backs off about 1 s, restarts slang and re-sends `initialize`; the new slang prints
 * the STARTED line, which resets the sentinel from DEAD/LINKED to FRESH (S5a). The LSP client does not restart (the
 * darkfield process lives on), so client and sentinel objects stay the same.
 *
 * Because of that, a slang crash does not stop the client under darkfield and the `Running` check of
 * `RtlumeRealSlangWcpSentinelTest.assertNoCrash` cannot see it. Here a crash is judged by the slang child pid being
 * unchanged ([assertSlangAlive]).
 *
 * Skipped (Assume, same rule and env vars as [dev.rtlume.lsp.RtlumeRealDarkfieldTest]) when darkfield is not available;
 * CI always skips it, so the class is deliberately not in `dev/check-real-server-tests.sh` `CLASSES`; it is listed in
 * `OPTIONAL_CLASSES` there instead (a missing report or an all-skipped run is only a note). The skip needs
 * [JUnit38AssumeSupportRunner]; the `Assume` comes after `super.setUp()`.
 */
@RunWith(JUnit38AssumeSupportRunner::class)
class RtlumeRealDarkfieldWcpSentinelTest : RtlumeHeavyLspTestCase() {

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
    private var darkfieldSettingsTouched = false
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

        // Skip before any temp dir or python warm-up (tearDown copes with tmp == null; the snapshot above is restored).
        val userHome = System.getProperty("user.home")
        val lsp = File(System.getenv("RTLUME_DARKFIELD_LSP") ?: "$userHome/My_Projects/Darkfield/build/src/darkfield-lsp")
        val uvm = File(System.getenv("RTLUME_DARKFIELD_UVM_SRC") ?: "$userHome/My_Projects/Darkfield/third_party/uvm/src")
        Assume.assumeTrue("darkfield-lsp not found or not executable: $lsp", lsp.isFile && lsp.canExecute())
        Assume.assumeTrue("Darkfield UVM source dir not found: $uvm", uvm.isDirectory)

        val dir = Files.createTempDirectory("rtlume-s5b")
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

        assertEquals("previous test did not clear the darkfield settings", "", settings.darkfieldLspPath)
        assertEquals("previous test did not clear the darkfield settings", "", settings.darkfieldUvmSrcPath)
        darkfieldSettingsTouched = true
        settings.darkfieldLspPath = lsp.absolutePath
        settings.darkfieldUvmSrcPath = uvm.absolutePath
        measure("S5B-RAN ${getName()}")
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
        val dfTouched = darkfieldSettingsTouched
        try {
            try {
                try {
                    // A failed test can leave the opener task running; restoring the fallback first would let it open for real.
                    if (superUp) waitForOpenerLockReleased(15_000)
                    if (superUp) measure("S5B-DONE ${getName()}")
                } finally {
                    // Process-wide state: restore it even if the wait above throws, or later test classes inherit it.
                    if (dfTouched) {
                        // Application service: no field involved. Reset to "" like RtlumeRealDarkfieldTest (setUp asserts it).
                        val settings = RtlumeSettings.getInstance()
                        settings.darkfieldLspPath = ""
                        settings.darkfieldUvmSrcPath = ""
                    }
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
                println("S5B tearDown: opener lock still held after ${timeoutMillis}ms")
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
        if (!pollUntil(timeoutMillis, cond)) fail("timed out after ${timeoutMillis}ms waiting for $what; ${diag()}")
    }

    /** Like [waitFor] but answers false on timeout instead of failing, so the caller can measure first. */
    private fun pollUntil(timeoutMillis: Long, cond: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!cond()) {
            if (System.nanoTime() >= deadline) return false
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(5)
        }
        return true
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

    /**
     * Open, first openWaveform, wait for the viewer's load and for DEAD. Returns the source file and the slang child
     * recorded before the first open. Asserts that this slang pid is unchanged once DEAD was seen (slang did not restart
     * during the first open).
     */
    private fun firstOpenUntilDead(): Pair<VirtualFile, ProcessHandle> {
        setMode("close-after-load")
        val file = startClientWithFakeSurfer()
        // Recorded before the first open: the pid slang had at start-up.
        val a = slangChild()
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
            "S5B-MEASURE ${getName()} firstOpen: msToLINKED=$linkedMs (-2 = never seen LINKED), msToDEAD=$deadMs, " +
                "stateAtOpenerDone=$stateAtSettled, connect=${count("CONNECT")}, load=${count("LOAD")}",
        )
        assertEquals("one CONNECT after the first open; ${diag()}", 1, count("CONNECT"))
        assertEquals(
            "slang restarted during the first open (before ${a.pid()}, after ${slangChildOrNull()?.pid()}); ${diag()}",
            a.pid(),
            slangChildOrNull()?.pid(),
        )
        return file to a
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
            println("S5B measure: cannot write $target: $e")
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

    // ---- darkfield-specific helpers ----

    /** The one `slang-server` process under this test's LSP process tree; fails and lists every command line otherwise. */
    private fun slangChild(): ProcessHandle {
        val all = lspChildProcesses()
        val slang = all.filter { it.info().command().orElse("").endsWith("/slang-server") }
        if (slang.size != 1) {
            fail("expected exactly one slang-server child, have ${slang.size}; all=${all.map { "${it.pid()}: ${it.info().commandLine().orElse(it.info().command().orElse("?"))}" }}")
        }
        return slang.single()
    }

    private fun slangChildOrNull(): ProcessHandle? =
        lspChildProcesses().filter { it.info().command().orElse("").endsWith("/slang-server") }.let { if (it.size == 1) it[0] else null }

    /**
     * Crash judgement under darkfield: a crashed slang is restarted by darkfield, so the client stays Running. A crash shows as a
     * different slang pid. Also checks the client is Running, no unexpected-stop notification, and that documentSymbol answers.
     */
    private fun assertSlangAlive(expected: ProcessHandle, what: String, file: VirtualFile) {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500)
        while (System.nanoTime() < until) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(10)
        }
        val now = slangChildOrNull()
        val lspChildren = lspChildProcesses().map { "${it.pid()}: ${it.info().commandLine().orElse(it.info().command().orElse("?"))}" }
        assertTrue(
            "$what: slang pid changed or died (expected ${expected.pid()}, alive=${expected.isAlive}, now=${now?.pid()}, " +
                "lspChildren=$lspChildren); ${diag()}",
            expected.isAlive && now != null && now.pid() == expected.pid(),
        )
        assertNoCrash(file, what)
    }

    // ---- tests ----

    fun testSecondOpenAfterViewerDisconnectUnderDarkfieldFallsBackWithoutCrash() {
        val (file, a) = firstOpenUntilDead()
        assertEquals("first open must not fall back; ${diag()}", 0, recordingFallback.total)

        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("a fallback call for the second open") { recordingFallback.total >= 1 }
        waitForOpenerDone()

        assertEquals("exactly one fallback call; ${diag()}", 1, recordingFallback.total)
        assertEquals("link-lost notification; ${diag()}", 1, linkLostNotifications().size)
        assertEquals("one CONNECT after the second open; ${diag()}", 1, count("CONNECT"))
        assertSlangAlive(a, "after the second open", file)
        // slang saw exactly the first open; the viewer events alone cannot show that, since a slang abort leaves them unchanged.
        // After assertSlangAlive so that a re-sent open is judged by the pid first.
        val opening = awaitOpeningNotifications(1)
        assertTrue("first open is the creating one: ${opening.map { it.content }}", opening[0].content.contains("(creating WCP)"))
    }

    fun testSlangRestartResetsSentinelAndNextOpenIsSentWithoutCrash() {
        val (file, a) = firstOpenUntilDead()
        val c0 = client()
        val s0 = sentinelOf(c0)!!
        assertEquals(SlangWcpSentinel.State.DEAD, s0.state)
        val fallbackBefore = recordingFallback.total

        val tKill = System.nanoTime()
        assertTrue("destroyForcibly(${a.pid()}) returned false", a.destroyForcibly())
        var bPid = -1L
        var b: ProcessHandle? = null
        waitFor("a new slang-server child with a different pid", 30_000) {
            val cur = slangChildOrNull()
            if (cur != null && cur.pid() != a.pid()) {
                b = cur
                bPid = cur.pid()
                true
            } else {
                false
            }
        }
        val msToNewPid = (System.nanoTime() - tKill) / 1_000_000
        var msToFresh = -1L
        val freshTimeoutMillis = 30_000L
        if (pollUntil(freshTimeoutMillis) { s0.state == SlangWcpSentinel.State.FRESH }) {
            msToFresh = (System.nanoTime() - tKill) / 1_000_000
        } else {
            measure("S5B-MEASURE ${getName()} restart: msToNewPid=$msToNewPid, msToFRESH=-1 (timeout), aPid=${a.pid()}, bPid=$bPid, state=${s0.state}")
            fail("sentinel never became FRESH within ${freshTimeoutMillis}ms after slang restart (state=${s0.state}); ${diag()}")
        }

        assertSame("client was replaced; ${diag()}", c0, client())
        assertEquals("client not Running; ${diag()}", LspServerState.Running, c0.state)
        assertSame("sentinel object was replaced; ${diag()}", s0, sentinelOf(c0))
        assertTrue(
            "unexpected-stop notification: ${notifications.map { it.content }}",
            notifications.none { it.content.contains("stopped unexpectedly") },
        )

        RtlumeWaveformOpener.openWaveform(project, vcdPath())
        waitFor("a second CONNECT after the slang restart") { count("CONNECT") >= 2 }
        waitFor("the second LOAD") { count("LOAD") >= 2 }
        waitForOpenerDone()
        val opening = openingNotifications().map { it.content }
        measure(
            "S5B-MEASURE ${getName()} restart: msToNewPid=$msToNewPid, msToFRESH=$msToFresh, aPid=${a.pid()}, bPid=$bPid, " +
                "connect=${count("CONNECT")}, load=${count("LOAD")}, fallback=${recordingFallback.total}, " +
                "linkLost=${linkLostNotifications().size}, opening=$opening",
        )
        assertEquals("connections; ${diag()}", 2, count("CONNECT"))
        assertEquals("loads; ${diag()}", 2, count("LOAD"))
        assertEquals("fallback total unchanged; ${diag()}", fallbackBefore, recordingFallback.total)
        assertTrue("no link-lost notification; ${diag()}", linkLostNotifications().isEmpty())
        val seen = awaitOpeningNotifications(2)
        assertTrue("second open creates a new WCP: ${seen.map { it.content }}", seen[1].content.contains("(creating WCP)"))
        assertSlangAlive(b!!, "after the open on the restarted slang", file)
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
