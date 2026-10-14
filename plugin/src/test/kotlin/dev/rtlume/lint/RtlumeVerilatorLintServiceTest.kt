package dev.rtlume.lint

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.lint.RtlumeVerilatorLintService.Outcome
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.iverilog.parseFilelistOrNull
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * PLAN.md M11-C1: [RtlumeVerilatorLintService] against a fake `verilator`
 * shell script that records argv / cwd / call count and replays a recorded
 * stderr fixture with a chosen exit code.
 */
class RtlumeVerilatorLintServiceTest : RtlumePlatformTestCase() {

    private lateinit var dir: File
    private val fake = RtlumeSharedFakeExecutable.named("fake-verilator")
    private lateinit var service: RtlumeVerilatorLintService

    private var savedEnabledValue = false
    private lateinit var savedSource: RtlumeCompilationSource
    private lateinit var savedBuildFile: String
    private lateinit var savedDefines: List<String>
    private lateinit var savedPath: String
    private lateinit var savedRootProvider: () -> Path?
    private var savedTimeoutMs = 0

    override fun setUp() {
        super.setUp()
        dir = Files.createTempDirectory("rtlume-verilator-lint").toFile().canonicalFile
        VfsRootAccess.allowRootAccess(testRootDisposable, dir.path)
        service = RtlumeVerilatorLintService.getInstance(project)
        savedRootProvider = service.projectRootProvider
        savedTimeoutMs = service.timeoutMs
        // Generous: the fake is warmed up once per JVM, this only covers a loaded machine.
        service.timeoutMs = 60_000
        service.clearCacheForTest()
        service.projectRootProvider = { dir.toPath() }
        val settings = RtlumeProjectSettings.getInstance(project)
        savedEnabledValue = settings.verilatorLintEnabled
        savedSource = settings.compilationSource
        savedBuildFile = settings.buildFile
        savedDefines = settings.defines
        savedPath = RtlumeSettings.getInstance().verilatorPath

        settings.verilatorLintEnabled = true
        settings.compilationSource = RtlumeCompilationSource.BUILD_FILE
        settings.defines = emptyList()
        File(dir, "a.sv").writeText("module a; endmodule\n")
        File(dir, "build.f").writeText("a.sv\n")
        settings.buildFile = File(dir, "build.f").absolutePath
        installFake(fixture = null, exitCode = 0)
    }

    override fun tearDown() {
        try {
            service.clearCacheForTest() // cancels and waits for an in-flight run before dir (its count/pid/argv files) goes away
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.verilatorLintEnabled = savedEnabledValue
            settings.compilationSource = savedSource
            settings.buildFile = savedBuildFile
            settings.defines = savedDefines
            RtlumeSettings.getInstance().verilatorPath = savedPath
            service.timeoutMs = savedTimeoutMs
            service.projectRootProvider = savedRootProvider
            dir.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    /** Writes the fake verilator and points `verilatorPath` at it. [body] runs after the bookkeeping. */
    private fun installFake(fixture: String?, exitCode: Int, body: String = "") {
        val fixtureFile = fixture?.let {
            File(dir, "fixture.txt").also { f ->
                f.writeBytes(javaClass.getResourceAsStream("/verilator/$it")!!.use { s -> s.readBytes() })
            }
        }
        // Only the shared fake's body changes; the preamble paths are this test's temp dir.
        fake.install(
            buildString {
                appendLine("echo \$\$ > '${File(dir, "pid").path}'")
                appendLine("echo x >> '${File(dir, "count").path}'")
                appendLine("pwd > '${File(dir, "cwd").path}'")
                appendLine("for a in \"\$@\"; do printf '%s\\n' \"\$a\" >> '${File(dir, "argv").path}'; done")
                appendLine(body)
                if (fixtureFile != null) appendLine("cat '${fixtureFile.path}' >&2")
                appendLine("echo '%Error: ignored on stdout'")
                appendLine("exit $exitCode")
            },
        )
        RtlumeSettings.getInstance().verilatorPath = fake.path
    }

    private fun lintOnce(): Outcome? =
        ApplicationManager.getApplication().executeOnPooledThread<Outcome?> { service.lint() }.get(120, TimeUnit.SECONDS)

    private fun lint(): Outcome? =
        lintOnce() ?: fail("lint() returned null = cancelled or timed out").let { null }

    private fun callCount(): Int = File(dir, "count").let { if (it.exists()) it.readLines().size else 0 }

    fun testDisabledDoesNotRun() {
        RtlumeProjectSettings.getInstance(project).verilatorLintEnabled = false
        assertEquals(Outcome.Disabled, lint())
        assertEquals(0, callCount())
    }

    fun testTopFileNeedsBuildFile() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        assertEquals(Outcome.NeedsBuildFile, lint())
        assertEquals(0, callCount())
    }

    fun testNoneNeedsBuildFile() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE
        assertEquals(Outcome.NeedsBuildFile, lint())
        assertEquals(0, callCount())
    }

    fun testMissingFilelistIsSkipped() {
        RtlumeProjectSettings.getInstance(project).buildFile = File(dir, "nope.f").absolutePath
        assertTrue(lint() is Outcome.Skipped)
        assertEquals(0, callCount())
    }

    fun testEmptyFilelistIsSkipped() {
        File(dir, "build.f").writeText("// nothing\n")
        assertTrue(lint() is Outcome.Skipped)
        assertEquals(0, callCount())
    }

    fun testMissingExecutableIsNotFound() {
        val missing = File(dir, "no-such-verilator").absolutePath
        RtlumeSettings.getInstance().verilatorPath = missing
        assertEquals(Outcome.NotFound(missing), lint())
        assertEquals(0, callCount())
    }

    fun testInvalidOptionIsConfigProblem() {
        installFake("invalid-option.txt", exitCode = 1)
        val outcome = lint()
        assertTrue("was $outcome", outcome is Outcome.ConfigProblem)
        assertEquals("Invalid option: --bogus-opt", (outcome as Outcome.ConfigProblem).text)
    }

    fun testDollarInDefineIsPassedThrough() {
        RtlumeProjectSettings.getInstance(project).defines = listOf("W=\$clog2(8)")
        val outcome = lint()
        assertTrue("was $outcome", outcome is Outcome.Messages)
        assertEquals(1, callCount())
        assertTrue(File(dir, "argv").readLines().contains("-DW=\$clog2(8)"))
    }

    /** A private script (never the shared fake) whose interpreter is missing, so exec fails; verilatorPath points at it. */
    private fun brokenScript(): File {
        val f = File(dir, "broken-verilator").apply {
            writeText("#!/nonexistent/interp\n")
            setExecutable(true)
        }
        RtlumeSettings.getInstance().verilatorPath = f.absolutePath
        return f
    }

    fun testStartFailureIsConfigProblem() {
        // Executable (resolver says Found) but the interpreter is missing, so exec fails.
        brokenScript()
        val outcome = lint()
        assertTrue("was $outcome", outcome is Outcome.ConfigProblem)
        assertTrue((outcome as Outcome.ConfigProblem).text, outcome.text.startsWith("failed to start verilator"))
        assertEquals(0, callCount())
    }

    fun testNonZeroExitWithOnlyWarningIsExitCodeProblem() {
        installFake("multidriven.txt", exitCode = 7)
        assertEquals(Outcome.ConfigProblem("verilator exited with code 7"), lint())
    }

    fun testNonZeroExitUsesUnlocatedErrorNotLocatedWarning() {
        installFake(
            null,
            exitCode = 1,
            body = "echo '%Warning-WIDTH: a.sv:1:1: Operator wide' >&2\necho '%Error: Cannot open thing' >&2",
        )
        assertEquals(Outcome.ConfigProblem("Cannot open thing"), lint())
    }

    fun testBlankBuildFileNeedsBuildFile() {
        RtlumeProjectSettings.getInstance(project).buildFile = "  "
        assertEquals(Outcome.NeedsBuildFile, lint())
        assertEquals(0, callCount())
    }

    fun testRelativeBuildFileWithoutProjectRootIsSkipped() {
        RtlumeProjectSettings.getInstance(project).buildFile = "build.f"
        service.projectRootProvider = { null }
        val outcome = lint()
        assertTrue("was $outcome", outcome is Outcome.Skipped && "project root" in outcome.reason)
        assertEquals(0, callCount())
    }

    fun testRelativeBuildFileResolvesAgainstProjectRoot() {
        RtlumeProjectSettings.getInstance(project).buildFile = "build.f"
        assertEquals(Outcome.Messages(emptyList()), lint())
        assertEquals(1, callCount())
        assertTrue(File(dir, "argv").readLines().any { it.endsWith("a.sv") && it.startsWith(dir.path) })
    }

    fun testAbsoluteBuildFileWithoutProjectRootRuns() {
        service.projectRootProvider = { null }
        assertEquals(Outcome.Messages(emptyList()), lint())
        assertEquals(1, callCount())
    }

    fun testBuildFileWithDotDotIsNormalized() {
        File(dir, "sub").mkdirs()
        RtlumeProjectSettings.getInstance(project).buildFile = "sub/../build.f"
        assertEquals(Outcome.Messages(emptyList()), lint())
        assertEquals(1, callCount())
        val argv = File(dir, "argv").readLines()
        assertTrue("argv: $argv", argv.any { it.endsWith("a.sv") })
        assertTrue("argv: $argv", argv.none { ".." in it })
    }

    /**
     * The filelist parser normalizes the paths it emits, so argv cannot show whether the
     * service normalized the build file path. The Skipped reason echoes the path the service built.
     */
    fun testBuildFilePathIsNormalizedBeforeUse() {
        File(dir, "sub").mkdirs()
        val settings = RtlumeProjectSettings.getInstance(project)
        for (configured in listOf("sub/../nope.f", File(dir, "sub/../nope.f").path)) {
            settings.buildFile = configured
            val outcome = lint()
            assertTrue("was $outcome", outcome is Outcome.Skipped)
            val reason = (outcome as Outcome.Skipped).reason
            assertTrue(reason, reason.contains("nope.f") && !reason.contains(".."))
        }
        assertEquals(0, callCount())
    }

    fun testWarningsOnlyAreMessages() {
        installFake("multidriven.txt", exitCode = 0)
        val outcome = lint()
        assertTrue("was $outcome", outcome is Outcome.Messages)
        val messages = (outcome as Outcome.Messages).messages
        assertEquals(listOf("MULTIDRIVEN"), messages.map { it.code })
    }

    fun testLocatedErrorIsMessagesNotConfigProblem() {
        installFake("syntax-error.txt", exitCode = 1)
        val outcome = lint()
        assertTrue("was $outcome", outcome is Outcome.Messages)
        assertTrue((outcome as Outcome.Messages).messages.any { it.isError && it.path != null })
    }

    fun testStdoutIsIgnored() {
        // The fake prints '%Error: ignored on stdout'; exit 0 with empty stderr must yield no messages.
        assertEquals(Outcome.Messages(emptyList()), lint())
    }

    fun testArgvAndWorkingDirectory() {
        RtlumeProjectSettings.getInstance(project).defines = listOf("MINE=1")
        installFake(null, exitCode = 0)
        assertEquals(Outcome.Messages(emptyList()), lint())

        val expected = verilatorLintArgs(parseFilelistOrNull(File(dir, "build.f").toPath())!!, listOf("MINE=1"))
        assertEquals(expected, File(dir, "argv").readLines())
        assertTrue(expected.contains("-DMINE=1"))
        assertEquals(1, callCount())
        // `pwd` may print a symlink-resolved path; compare canonical forms.
        assertEquals(dir.canonicalPath, File(File(dir, "cwd").readText().trim()).canonicalPath)
    }

    fun testTimeoutReturnsNullAndKillsProcess() {
        installFake(null, exitCode = 0, body = "exec sleep 30")
        service.timeoutMs = 2000
        val start = System.nanoTime()
        assertNull(lintOnce())
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("took ${ms}ms: process was not killed", ms < 20_000)
        val pidFile = File(dir, "pid")
        if (!pidFile.exists()) return // script never got to run under load; the timing assertion is the point
        val pid = pidFile.readText().trim()
        // destroyProcess is asynchronous; give the OS a moment, then the pid must be gone.
        var alive = true
        for (i in 0 until 40) {
            alive = ProcessBuilder("kill", "-0", pid).start().waitFor() == 0
            if (!alive) break
            Thread.sleep(100)
        }
        assertFalse("fake verilator (pid $pid) still alive", alive)
    }

    // ---- C1b: cache, change count, single flight ----

    private fun vfile(f: File) = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(f)!!

    private fun waitForCount(n: Int, ms: Long = 30_000) {
        val end = System.currentTimeMillis() + ms
        while (callCount() < n && System.currentTimeMillis() < end) Thread.sleep(50)
        assertTrue("script count ${callCount()} < $n", callCount() >= n)
    }

    /** Runs [lint] on a pooled thread under [indicator]; the result lands in the returned reference. */
    private fun lintAsync(
        indicator: EmptyProgressIndicator = EmptyProgressIndicator(),
        result: AtomicReference<Any?> = AtomicReference(),
        ms: AtomicReference<Long> = AtomicReference(0L),
    ): java.util.concurrent.Future<*> = ApplicationManager.getApplication().executeOnPooledThread {
        val start = System.nanoTime()
        try {
            ProgressManager.getInstance().runProcess({ result.set(service.lint() ?: "null") }, indicator)
        } catch (e: ProcessCanceledException) {
            result.set(e)
        } finally {
            ms.set((System.nanoTime() - start) / 1_000_000)
        }
    }

    fun testSameStateIsCached() {
        val first = lint()
        val second = lint()
        assertEquals(first, second)
        assertEquals(1, callCount())
    }

    fun testVfsContentChangeOfSvBumpsCountAndReruns() {
        val v = vfile(File(dir, "a.sv"))
        lint()
        val before = service.changeCountForTest()
        runWriteAction { VfsUtil.saveText(v, "module a; wire x; endmodule\n") }
        assertEquals(before + 1, service.changeCountForTest())
        lint()
        assertEquals(2, callCount())
    }

    fun testVfsChangeOfTxtDoesNotRerun() {
        val txt = File(dir, "notes.txt").apply { writeText("x") }
        val v = vfile(txt)
        lint()
        val before = service.changeCountForTest()
        runWriteAction { VfsUtil.saveText(v, "y") }
        assertEquals(before, service.changeCountForTest())
        lint()
        assertEquals(1, callCount())
    }

    fun testVfsCreateDirectoryBumpsCount() {
        val root = vfile(dir)
        val before = service.changeCountForTest()
        runWriteAction { root.createChildDirectory(this, "subdir") }
        assertEquals(before + 1, service.changeCountForTest())
    }

    fun testVfsRenameTxtToSvBumpsCount() {
        val v = vfile(File(dir, "n.txt").apply { writeText("x") })
        val before = service.changeCountForTest()
        runWriteAction { v.rename(this, "n.sv") }
        assertEquals(before + 1, service.changeCountForTest())
    }

    fun testChangedDefinesRerun() {
        lint()
        RtlumeProjectSettings.getInstance(project).defines = listOf("X=1")
        lint()
        assertEquals(2, callCount())
    }

    fun testChangedExecutablePathReruns() {
        lint()
        val other = RtlumeSharedFakeExecutable.named("fake-verilator-2")
        other.install("echo x >> '${File(dir, "count").path}'\nexit 0\n")
        RtlumeSettings.getInstance().verilatorPath = other.path
        lint()
        assertEquals(2, callCount())
    }

    fun testTimeoutIsNegativeCachedUntilCountChanges() {
        installFake(null, exitCode = 0, body = "exec sleep 30")
        service.timeoutMs = 2000
        val r1 = lintOnce()
        assertNull(r1)
        val n = callCount()
        assertNull(lintOnce())
        assertEquals("n=$n", n, callCount())
        runWriteAction { VfsUtil.saveText(vfile(File(dir, "a.sv")), "module a; wire y; endmodule\n") }
        assertNull(lintOnce())
        assertEquals("n=$n", n + 1, callCount())
    }

    fun testStartFailureRerunsEachTime() {
        // Same key both times: the second call must try to start again, so it sees the repaired script.
        val broken = brokenScript()
        assertTrue(lint() is Outcome.ConfigProblem)
        broken.writeText("#!/bin/sh\necho x >> '${File(dir, "count").path}'\nexit 0\n")
        // Rewritten in place, but be safe against a fresh assessment: exec it once here, bounded, outside the
        // service's timeout. The warm-up's own count line is dropped.
        val p = ProcessBuilder(broken.path).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (!p.waitFor(5, TimeUnit.MINUTES)) {
            p.destroyForcibly()
            error("warm-up exec of ${broken.path} did not finish in 5 min")
        }
        File(dir, "count").delete()
        assertEquals(Outcome.Messages(emptyList()), lint())
        assertEquals(1, callCount())
    }

    fun testConcurrentSameKeyRunsOnce() {
        installFake(null, exitCode = 0, body = "sleep 2")
        val r1 = AtomicReference<Any?>()
        val r2 = AtomicReference<Any?>()
        val f1 = lintAsync(result = r1)
        waitForCount(1)
        val f2 = lintAsync(result = r2)
        f1.get(60, TimeUnit.SECONDS)
        f2.get(60, TimeUnit.SECONDS)
        assertEquals(1, callCount())
        assertEquals(Outcome.Messages(emptyList()), r1.get())
        assertEquals(r1.get(), r2.get())
    }

    fun testWaiterCancelThrowsQuicklyLeaderCompletesAndCaches() {
        installFake(null, exitCode = 0, body = "sleep 4")
        val leaderResult = AtomicReference<Any?>()
        val leaderMs = AtomicReference(0L)
        val fl = lintAsync(result = leaderResult, ms = leaderMs)
        waitForCount(1)
        val indicator = EmptyProgressIndicator()
        val waiterResult = AtomicReference<Any?>()
        val waiterMs = AtomicReference(0L)
        val fw = lintAsync(indicator, waiterResult, waiterMs)
        Thread.sleep(500)
        indicator.cancel()
        fw.get(60, TimeUnit.SECONDS)
        assertTrue("was ${waiterResult.get()}", waiterResult.get() is ProcessCanceledException)
        assertTrue("waiter took ${waiterMs.get()}ms", waiterMs.get() < 3000)
        fl.get(60, TimeUnit.SECONDS)
        assertEquals(Outcome.Messages(emptyList()), leaderResult.get())
        assertEquals(Outcome.Messages(emptyList()), lint())
        assertEquals(1, callCount())
    }

    fun testUppercaseExtensionCounts() {
        val v = vfile(File(dir, "n.txt").apply { writeText("x") })
        val before = service.changeCountForTest()
        runWriteAction { v.rename(this, "N.SV") }
        assertEquals(before + 1, service.changeCountForTest())
    }

    fun testOneBatchBumpsCountOnce() {
        val f1 = File(dir, "b1.sv").apply { writeText("module b1; endmodule\n") }
        val f2 = File(dir, "b2.sv").apply { writeText("module b2; endmodule\n") }
        val v1 = vfile(f1)
        val v2 = vfile(f2)
        val before = service.changeCountForTest()
        f1.writeText("module b1; wire x; endmodule\n")
        f2.writeText("module b2; wire x; endmodule\n")
        f1.setLastModified(System.currentTimeMillis() + 5000)
        f2.setLastModified(System.currentTimeMillis() + 5000)
        LocalFileSystem.getInstance().refreshFiles(listOf(v1, v2), false, false, null)
        assertEquals(before + 1, service.changeCountForTest())
    }

    private fun pump(timeoutMs: Long = 60_000, done: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < end) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
        assertTrue("condition not met in ${timeoutMs}ms", done())
    }

    private fun pidAlive(pid: String): Boolean = ProcessBuilder("kill", "-0", pid).start().waitFor() == 0

    private fun assertBumps(label: String, action: () -> Unit) {
        val before = service.changeCountForTest()
        action()
        assertEquals(label, before + 1, service.changeCountForTest())
    }

    private fun assertNoBump(label: String, action: () -> Unit) {
        val before = service.changeCountForTest()
        action()
        assertEquals(label, before, service.changeCountForTest())
    }

    private fun write(v: VirtualFile, text: String) = runWriteAction { VfsUtil.saveText(v, text) }

    // ---- caller cancel never kills the run (E3 revised) ----

    fun testCallerCancelThrowsQuicklyRunCompletesAndCaches() {
        installFake(null, exitCode = 0, body = "sleep 4")
        val indicator = EmptyProgressIndicator()
        val result = AtomicReference<Any?>()
        val f = lintAsync(indicator, result)
        waitForCount(1)
        val canceledAt = System.nanoTime()
        indicator.cancel()
        f.get(60, TimeUnit.SECONDS)
        val sinceCancelMs = (System.nanoTime() - canceledAt) / 1_000_000
        assertTrue("was ${result.get()}", result.get() is ProcessCanceledException)
        assertTrue("caller took ${sinceCancelMs}ms after cancel", sinceCancelMs < 3000)
        // The run was not killed: the next call joins it (or hits the cache), never reruns.
        assertEquals(Outcome.Messages(emptyList()), lint())
        assertEquals(1, callCount())
    }

    fun testLeaderCallerCancelWaiterStillGetsResult() {
        installFake(null, exitCode = 0, body = "sleep 3")
        val leaderIndicator = EmptyProgressIndicator()
        val leaderResult = AtomicReference<Any?>()
        val fl = lintAsync(leaderIndicator, leaderResult)
        waitForCount(1)
        val waiterResult = AtomicReference<Any?>()
        val fw = lintAsync(result = waiterResult)
        Thread.sleep(500)
        leaderIndicator.cancel()
        fl.get(60, TimeUnit.SECONDS)
        fw.get(60, TimeUnit.SECONDS)
        assertTrue("was ${leaderResult.get()}", leaderResult.get() is ProcessCanceledException)
        assertEquals(Outcome.Messages(emptyList()), waiterResult.get())
        assertEquals(1, callCount())
    }

    fun testDifferentKeySupersedesAndNeverOverlaps() {
        val pids = File(dir, "pids").path
        val pidFile = File(dir, "pid")
        val overlap = File(dir, "overlap").path
        val rounds = 10
        // Every run but the last one lingers; the runner kills it (SIGKILL) when it is superseded.
        // A verilator started without waiting for the old one to die sees its pid still alive.
        // installFake's preamble writes the run's own pid to `pid` before it bumps `count`, so a run
        // killed early cannot shift anything (no line-number lookup).
        // The last round is recognized by its define in argv (no marker file to race on).
        installFake(
            null,
            exitCode = 0,
            body = "for p in \$(cat '$pids' 2>/dev/null); do kill -0 \$p 2>/dev/null && echo overlap >> '$overlap'; done\n" +
                "echo \$\$ >> '$pids'\n" +
                "case \" \$* \" in *\" -DR$rounds=1 \"*) ;; *) sleep 30 ;; esac",
        )
        val settings = RtlumeProjectSettings.getInstance(project)
        val results = List(rounds) { AtomicReference<Any?>() }
        val futures = ArrayList<java.util.concurrent.Future<*>>()
        var prevPid = ""
        for (i in 1..rounds) {
            settings.defines = listOf("R$i=1")
            futures += lintAsync(result = results[i - 1])
            waitForCount(i)
            val pid = pidFile.readText().trim() // this round's script wrote it before the count was visible
            if (i > 1) {
                val old = i - 2
                futures[old].get(60, TimeUnit.SECONDS)
                assertEquals("round ${old + 1} waiter", "null", results[old].get())
                assertFalse("round ${old + 1} verilator (pid $prevPid) still alive", pidAlive(prevPid))
                assertFalse("two verilators alive at once in round $i", File(dir, "overlap").exists())
            }
            prevPid = pid
        }
        futures.last().get(60, TimeUnit.SECONDS)
        assertEquals(Outcome.Messages(emptyList()), results.last().get())
        assertEquals(rounds, callCount())
        assertFalse("two verilators alive at once", File(dir, "overlap").exists())
    }

    // ---- cache key ----

    fun testCountIsReadBeforeFilelist() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        service.projectRootProvider = {
            entered.countDown()
            proceed.await(60, TimeUnit.SECONDS)
            dir.toPath()
        }
        val f = ApplicationManager.getApplication().executeOnPooledThread<Outcome?> { service.lint() }
        pump { entered.count == 0L }
        write(vfile(File(dir, "a.sv")), "module a; wire z; endmodule\n")
        proceed.countDown()
        pump { f.isDone }
        service.projectRootProvider = { dir.toPath() }
        lint()
        assertEquals(2, callCount())
    }

    fun testCompletedConfigProblemIsCached() {
        installFake("invalid-option.txt", exitCode = 1)
        assertTrue(lint() is Outcome.ConfigProblem)
        assertTrue(lint() is Outcome.ConfigProblem)
        assertEquals(1, callCount())
    }

    fun testWorkDirIsInKey() {
        lint()
        val other = File(dir, "w2").apply { mkdirs() }
        service.projectRootProvider = { other.toPath() }
        lint()
        assertEquals(2, callCount())
    }

    // ---- VFS events ----

    fun testVfsDeleteOfSvBumps() {
        val v = vfile(File(dir, "d.sv").apply { writeText("x") })
        assertBumps("delete") { runWriteAction { v.delete(this) } }
    }

    fun testVfsMoveOfSvBumps() {
        val v = vfile(File(dir, "m.sv").apply { writeText("x") })
        val sub = vfile(File(dir, "msub").apply { mkdirs() })
        assertBumps("move") { runWriteAction { v.move(this, sub) } }
    }

    fun testVfsCopyTxtToSvBumps() {
        val v = vfile(File(dir, "c.txt").apply { writeText("x") })
        val parent = vfile(dir)
        assertBumps("copy") { runWriteAction { v.copy(this, parent, "c.sv") } }
    }

    fun testVfsRenameSvToTxtBumps() {
        val v = vfile(File(dir, "r.sv").apply { writeText("x") })
        assertBumps("rename away from .sv") { runWriteAction { v.rename(this, "r.txt") } }
    }

    fun testVfsWritableChangeOfSvDoesNotBump() {
        val v = vfile(File(dir, "w.sv").apply { writeText("x") })
        assertNoBump("writable") { runWriteAction { v.isWritable = false } }
        runWriteAction { v.isWritable = true }
    }

    fun testWritableChangeOfListedInputDoesNotBump() {
        lint() // a.sv is listed in build.f, so it is in the input set
        val v = vfile(File(dir, "a.sv"))
        assertNoBump("writable on listed input") { runWriteAction { v.isWritable = false } }
        runWriteAction { v.isWritable = true }
    }

    fun testEveryHdlExtensionBumps() {
        for (ext in listOf("v", "vh", "sv", "svh", "f", "vc", "inc")) {
            val v = vfile(File(dir, "e.$ext").apply { writeText("x") })
            assertBumps(ext) { write(v, "y $ext") }
        }
    }

    // ---- input set ----

    fun testListedInputsAndIncdirsInvalidate() {
        File(dir, "waiver.vlt").writeText("a\n")
        File(dir, "inc").mkdirs()
        File(dir, "inc/defs.h").writeText("a\n")
        File(dir, "other").mkdirs()
        File(dir, "other/x.h").writeText("a\n")
        File(dir, "build.f").writeText("a.sv\nwaiver.vlt\n+incdir+inc\n")
        lint()
        assertBumps("listed .vlt") { write(vfile(File(dir, "waiver.vlt")), "b\n") }
        assertBumps("header in incdir") { write(vfile(File(dir, "inc/defs.h")), "b\n") }
        assertNoBump("header outside incdirs") { write(vfile(File(dir, "other/x.h")), "b\n") }
    }

    fun testLibdirContentsInvalidate() {
        File(dir, "lib").mkdirs()
        File(dir, "lib/cell.txt").writeText("a\n")
        File(dir, "build.f").writeText("a.sv\n-y lib\n")
        lint()
        assertBumps("file in libdir") { write(vfile(File(dir, "lib/cell.txt")), "b\n") }
    }

    fun testNonHdlInputSetEvents() {
        File(dir, "inc").mkdirs()
        File(dir, "out").mkdirs()
        File(dir, "waiver.vlt").writeText("a\n")
        File(dir, "libf.txt").writeText("a\n")
        File(dir, "out/m.dat").writeText("a\n")
        File(dir, "out/other.txt").writeText("a\n")
        File(dir, "build.lst").writeText("a.sv\nwaiver.vlt\n-v libf.txt\n+incdir+inc\n")
        RtlumeProjectSettings.getInstance(project).buildFile = File(dir, "build.lst").absolutePath
        lint()
        val incV = vfile(File(dir, "inc"))
        val outV = vfile(File(dir, "out"))
        assertBumps("create in incdir") { runWriteAction { incV.createChildData(this, "new.txt") } }
        val created = incV.findChild("new.txt")!!
        assertBumps("rename in incdir") { runWriteAction { created.rename(this, "renamed.lst") } }
        assertBumps("move out of incdir") { runWriteAction { created.move(this, outV) } }
        assertBumps("move into incdir") { runWriteAction { created.move(this, incV) } }
        assertBumps("copy into incdir") { runWriteAction { vfile(File(dir, "out/m.dat")).copy(this, incV, "copy.dat") } }
        assertBumps("content of -v file") { write(vfile(File(dir, "libf.txt")), "b\n") }
        assertBumps("content of build file") { write(vfile(File(dir, "build.lst")), "a.sv\nwaiver.vlt\n-v libf.txt\n+incdir+inc\n// c\n") }
        assertBumps("delete listed waiver") { runWriteAction { vfile(File(dir, "waiver.vlt")).delete(this) } }
        assertNoBump("non-HDL file outside incdirs") { write(vfile(File(dir, "out/other.txt")), "b\n") }
    }

    fun testNonHdlRenameOfListedInputWithoutDirs() {
        // No +incdir+ / -y: only the listed .vlt is tracked, so the path check alone must see the rename.
        File(dir, "waiver.vlt").writeText("a\n")
        File(dir, "build.f").writeText("a.sv\nwaiver.vlt\n")
        lint()
        val v = vfile(File(dir, "waiver.vlt"))
        assertBumps("rename listed input away (only the old name matches)") { runWriteAction { v.rename(this, "waiver.dat") } }
        assertBumps("rename back (only the new name matches)") { runWriteAction { v.rename(this, "waiver.vlt") } }
    }
}
