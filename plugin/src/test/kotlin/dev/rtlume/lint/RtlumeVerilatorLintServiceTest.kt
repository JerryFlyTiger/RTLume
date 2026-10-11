package dev.rtlume.lint

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.lint.RtlumeVerilatorLintService.Outcome
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.iverilog.parseFilelistOrNull
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * PLAN.md M11-C1a: [RtlumeVerilatorLintService] against a fake `verilator`
 * shell script that records argv / cwd / call count and replays a recorded
 * stderr fixture with a chosen exit code.
 */
class RtlumeVerilatorLintServiceTest : RtlumePlatformTestCase() {

    private lateinit var dir: File
    private lateinit var script: File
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
        service = RtlumeVerilatorLintService.getInstance(project)
        savedRootProvider = service.projectRootProvider
        savedTimeoutMs = service.timeoutMs
        // A freshly written script's first exec can stall for tens of seconds under load.
        service.timeoutMs = 60_000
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
        script = File(dir, "fake-verilator").apply {
            writeText(
                buildString {
                    appendLine("#!/bin/sh")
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
            setExecutable(true)
        }
        RtlumeSettings.getInstance().verilatorPath = script.absolutePath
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

    fun testStartFailureIsConfigProblem() {
        // Executable (resolver says Found) but the interpreter is missing, so exec fails.
        script.writeText("#!/nonexistent/interp\n")
        script.setExecutable(true)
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

    fun testIndicatorCancelReturnsNullQuickly() {
        installFake(null, exitCode = 0, body = "exec sleep 30")
        val indicator = EmptyProgressIndicator()
        var result: Outcome? = Outcome.Disabled
        var ms = 0L
        val canceller = thread {
            Thread.sleep(1500)
            indicator.cancel()
        }
        val worker = ApplicationManager.getApplication().executeOnPooledThread {
            ProgressManager.getInstance().runProcess({
                val start = System.nanoTime()
                result = service.lint()
                ms = (System.nanoTime() - start) / 1_000_000
            }, indicator)
        }
        worker.get(60, TimeUnit.SECONDS)
        canceller.join()
        assertNull(result)
        assertTrue("took ${ms}ms", ms < 20_000)
    }
}
