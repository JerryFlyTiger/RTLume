package dev.rtlume.project.generator

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.run.verilator.sanitizeDirSegment
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * PLAN.md §4 M18 B2: [RtlumeFilelistGenerationRunner] against fake `bender` / `fusesoc` scripts that
 * record argv and cwd. The fakes are never real tools.
 */
class RtlumeFilelistGenerationRunnerTest : RtlumePlatformTestCase() {

    private val bender = RtlumeSharedFakeExecutable.named("fake-bender")
    private val fusesoc = RtlumeSharedFakeExecutable.named("fake-fusesoc")
    private lateinit var base: File
    private lateinit var root: Path
    private lateinit var argsFile: File
    private lateinit var pwdFile: File
    private lateinit var benderOut: File
    private lateinit var edam: File

    override fun setUp() {
        super.setUp()
        base = Files.createTempDirectory("rtlume-gen runner").toFile().canonicalFile
        root = File(base, "proj dir").apply { mkdirs() }.toPath()
        argsFile = File(base, "args.txt")
        pwdFile = File(base, "pwd.txt")
        benderOut = File(base, "bender.out").apply { writeText(fixture("bender-flist-plus.out") + "rel/sub/r.sv\n") }
        edam = File(base, "probe.eda.yml").apply { writeText(fixture("probe_0.1.eda.yml")) }
    }

    override fun tearDown() {
        try {
            bender.install("exit 3\n")
            fusesoc.install("exit 3\n")
            base.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun fixture(name: String): String = javaClass.getResource("/m18/$name")!!.readText()

    private fun recordCmd() =
        "for a in \"\$@\"; do printf '%s\\n' \"\$a\"; done > '${argsFile.path}'\npwd > '${pwdFile.path}'\n"

    private fun installBender(rest: String) = bender.install(recordCmd() + rest)
    private fun installFusesoc(rest: String) = fusesoc.install(recordCmd() + rest)

    private fun runBender(targets: List<String> = listOf("sim", "rtl"), timeoutMs: Int = 60_000, exe: String = bender.path) =
        RtlumeFilelistGenerationRunner.runBender(exe, root, targets, timeoutMs)

    // One level deeper than [root]'s parent, so "../proj dir/x" resolves differently against workRoot and root.
    private val workRoot get() = File(File(base, "w"), "work root").toPath()

    private fun runFusesoc(core: String = "::probe:0.1", target: String = "", timeoutMs: Int = 60_000) =
        RtlumeFilelistGenerationRunner.runFusesoc(fusesoc.path, root, core, target, workRoot, timeoutMs)

    private fun args() = argsFile.readLines()

    private fun converted(o: RtlumeGenerationOutcome): RtlumeGenerationOutcome.Converted {
        assertTrue("was $o", o is RtlumeGenerationOutcome.Converted)
        return o as RtlumeGenerationOutcome.Converted
    }

    private fun failed(o: RtlumeGenerationOutcome): RtlumeGenerationOutcome.Failed {
        assertTrue("was $o", o is RtlumeGenerationOutcome.Failed)
        return o as RtlumeGenerationOutcome.Failed
    }

    private fun installEdamCopy() = installFusesoc(
        """
        wr=; prev=
        for a in "${'$'}@"; do [ "${'$'}prev" = --work-root ] && wr=${'$'}a; prev=${'$'}a; done
        cp '${edam.path}' "${'$'}wr/probe_0.1.eda.yml"
        """.trimIndent() + "\n",
    )

    // --- Bender ---

    fun testBenderSuccess() {
        installBender("cat '${benderOut.path}'\n")
        val o = runBender()
        assertEquals(
            listOf("-d", root.toString(), "script", "flist-plus", "-t", "sim", "-t", "rtl"),
            args(),
        )
        assertEquals(root.toString(), File(pwdFile.readText().trim()).canonicalPath)
        val c = converted(o)
        assertEquals(BenderFlistConverter.convert(benderOut.readText(), root), c.list)
        assertTrue(c.command, c.command.contains("flist-plus"))
        // A relative line resolves against root (not the cwd, not the work root).
        assertTrue(c.list.sources.toString(), c.list.sources.contains(root.resolve("rel/sub/r.sv")))
    }

    fun testBenderNoTargets() {
        installBender("cat '${benderOut.path}'\n")
        val o = runBender(targets = emptyList())
        assertTrue("was $o", o is RtlumeGenerationOutcome.Converted)
        assertEquals(listOf("-d", root.toString(), "script", "flist-plus"), args())
        assertFalse(args().contains("-t"))
    }

    fun testBenderExitCodeKeepsStderrTail() {
        installBender("i=1; while [ \$i -le 30 ]; do echo \"err \$i\" >&2; i=\$((i+1)); done\nexit 1\n")
        val f = failed(runBender())
        assertTrue(f.message, f.message.contains("exited with code 1"))
        assertEquals((11..30).map { "err $it" }, f.stderrTail)
    }

    fun testBenderTimeout() {
        installBender("echo waiting >&2\nexec sleep 30\n")
        val start = System.nanoTime()
        val f = failed(runBender(timeoutMs = 2000))
        assertTrue(f.message, f.message.contains("timed out"))
        assertEquals(listOf("waiting"), f.stderrTail)
        assertTrue("took too long", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10))
    }

    fun testBenderCancelled() {
        val started = File(base, "started.txt")
        installBender("echo x > '${started.path}'\nexec sleep 30\n")
        val indicator = EmptyProgressIndicator()
        val result = AtomicReference<Any?>()
        val start = System.nanoTime()
        val future = ApplicationManager.getApplication().executeOnPooledThread {
            try {
                ProgressManager.getInstance().runProcess({ result.set(runBender()) }, indicator)
            } catch (e: Throwable) {
                result.set(e)
            }
        }
        waitForFile(started)
        indicator.cancel()
        future.get(10, TimeUnit.SECONDS)
        assertEquals(RtlumeGenerationOutcome.Cancelled, result.get())
        assertTrue("took too long", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10))
    }

    /** Polls for [f] for at most 5 s, then fails. */
    private fun waitForFile(f: File) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!f.exists() && System.nanoTime() < end) Thread.sleep(20)
        assertTrue("fake tool never started: ${f.path}", f.exists())
    }

    // F6: a ProcessCanceledException from the indicator must reach the caller, not become Failed.
    fun testBenderProcessCanceledExceptionIsRethrown() {
        val started = File(base, "started.txt")
        installBender("echo x > '${started.path}'\nexec sleep 30\n")
        var armed = false
        val indicator = object : ProgressIndicator by EmptyProgressIndicator() {
            override fun isCanceled(): Boolean {
                if (armed && started.exists()) throw ProcessCanceledException()
                return false
            }
        }
        var thrown: Throwable? = null
        var returned: RtlumeGenerationOutcome? = null
        ProgressManager.getInstance().runProcess({
            armed = true
            try {
                returned = runBender()
            } catch (e: ProcessCanceledException) {
                thrown = e
            } finally {
                armed = false
            }
        }, indicator)
        assertNull("returned $returned", returned)
        assertTrue("was $thrown", thrown is ProcessCanceledException)
    }

    // G1: a plain java.util.concurrent.CancellationException from the indicator is rethrown too.
    fun testBenderCancellationExceptionIsRethrown() {
        val started = File(base, "started.txt")
        installBender("echo x > '${started.path}'\nexec sleep 30\n")
        var armed = false
        val indicator = object : ProgressIndicator by EmptyProgressIndicator() {
            override fun isCanceled(): Boolean {
                if (armed && started.exists()) throw java.util.concurrent.CancellationException()
                return false
            }
        }
        var thrown: Throwable? = null
        var returned: RtlumeGenerationOutcome? = null
        ProgressManager.getInstance().runProcess({
            armed = true
            try {
                returned = runBender()
            } catch (e: java.util.concurrent.CancellationException) {
                thrown = e
            } finally {
                armed = false
            }
        }, indicator)
        assertNull("returned $returned", returned)
        assertTrue("was $thrown", thrown is java.util.concurrent.CancellationException)
    }

    fun testMissingExecutable() {
        val f = failed(runBender(exe = File(base, "does-not-exist").path))
        assertTrue(f.message, f.message.startsWith("failed to start bender"))
        assertTrue(f.stderrTail.isEmpty())
    }

    fun testBenderOnlyNonVerilogSources() {
        File(base, "vhd.out").writeText("/work/proj dir/rtl/e.vhd\n")
        installBender("echo oops >&2\ncat '${File(base, "vhd.out").path}'\n")
        val f = failed(runBender())
        assertTrue(f.message, f.message.contains("no Verilog/SystemVerilog source files"))
        assertEquals(listOf("oops"), f.stderrTail)
    }

    fun testBenderUnknownPlusLine() {
        File(base, "bad.out").writeText("+bogus+x\n/work/a.sv\n")
        installBender("echo oops >&2\ncat '${File(base, "bad.out").path}'\n")
        val f = failed(runBender())
        assertTrue(f.message, f.message.contains("output could not be read"))
        assertEquals(listOf("oops"), f.stderrTail)
    }

    fun testBenderStderrTailDropsTrailingBlankLines() {
        installBender("printf 'a\\r\\nb\\r\\n  \\r\\n\\r\\n' >&2\nexit 1\n")
        val f = failed(runBender())
        assertEquals(listOf("a", "b"), f.stderrTail)
    }

    // G2: the platform reader turns CRLF into LF, so only a lone CR reaches stderrTail's line splitting.
    fun testBenderStderrTailSplitsOnLoneCr() {
        installBender("printf 'x\\ry\\n' >&2\nexit 1\n")
        val f = failed(runBender())
        assertEquals(listOf("x", "y"), f.stderrTail)
    }

    // F8: blank targets never become `-t ""`.
    fun testBenderBlankTargetsAreDropped() {
        installBender("cat '${benderOut.path}'\n")
        converted(runBender(targets = listOf("sim", " ", "")))
        assertEquals(listOf("-d", root.toString(), "script", "flist-plus", "-t", "sim"), args())
        converted(runBender(targets = listOf("", "  ")))
        assertEquals(listOf("-d", root.toString(), "script", "flist-plus"), args())
    }

    // G7c: targets are trimmed before they reach argv.
    fun testBenderTargetsAreTrimmed() {
        installBender("cat '${benderOut.path}'\n")
        converted(runBender(targets = listOf(" sim ")))
        assertEquals(listOf("-d", root.toString(), "script", "flist-plus", "-t", "sim"), args())
    }

    fun testBenderDashTargetDoesNotRun() {
        installBender("cat '${benderOut.path}'\n")
        val f = failed(runBender(targets = listOf("sim", "-x")))
        assertTrue(f.message, f.message.contains("must not start with '-'"))
        assertFalse(argsFile.exists())
        val g = failed(runBender(targets = listOf("sim", " -x")))
        assertTrue(g.message, g.message.contains("must not start with '-'"))
        assertFalse(argsFile.exists())
    }

    // --- FuseSoC ---

    fun testFusesocSuccess() {
        installEdamCopy()
        val o = runFusesoc()
        assertEquals(
            listOf(
                "--cores-root", root.toString(), "run", "--setup", "--no-export", "--tool", "icarus",
                "--work-root", workRoot.toString(), "::probe:0.1",
            ),
            args(),
        )
        val c = converted(o)
        assertEquals(EdamConverter.convert(edam.readText(), workRoot), c.list)
        // EDAM names are relative to the work root: base/w/work root + ../proj dir = base/w/proj dir.
        val resolved = File(File(base, "w"), "proj dir").toPath()
        assertEquals(
            listOf(resolved.resolve("rtl/leaf.sv"), resolved.resolve("rtl/top.sv")),
            c.list.sources,
        )
        assertTrue(c.command, c.command.contains("--setup"))
    }

    fun testFusesocTargetArgument() {
        installEdamCopy()
        runFusesoc(target = "sim")
        val a = args()
        assertEquals(listOf("--target", "sim"), a.subList(a.indexOf("--target"), a.indexOf("--target") + 2))
        assertTrue(a.indexOf("--target") < a.indexOf("--work-root"))
        runFusesoc(target = "")
        assertFalse(args().contains("--target"))
    }

    fun testFusesocStaleEdamIsDeleted() {
        Files.createDirectories(workRoot)
        val old = File(workRoot.toFile(), "old.eda.yml").apply { writeText(edam.readText()) }
        val keep = File(workRoot.toFile(), "keep.txt").apply { writeText("x") }
        installFusesoc("echo oops >&2\nexit 0\n")
        val f = failed(runFusesoc())
        assertTrue(f.message, f.message.contains("found 0"))
        assertEquals(listOf("oops"), f.stderrTail)
        assertFalse(old.exists())
        assertTrue(keep.exists())
    }

    // G4: an EDAM with only VHDL sources fails as "no sources" and keeps the stderr tail.
    fun testFusesocOnlyNonVerilogSourcesKeepsStderrTail() {
        File(base, "vhd.eda.yml").writeText(
            "version: 0.2.1\nname: probe_0.1\ntoplevel: top\nfiles:\n" +
                "- file_type: vhdlSource\n  name: ../proj dir/rtl/e.vhd\n  core: ::probe:0.1\n",
        )
        installFusesoc(
            """
            wr=; prev=
            for a in "${'$'}@"; do [ "${'$'}prev" = --work-root ] && wr=${'$'}a; prev=${'$'}a; done
            cp '${File(base, "vhd.eda.yml").path}' "${'$'}wr/x.eda.yml"
            echo oops >&2
            """.trimIndent() + "\n",
        )
        val f = failed(runFusesoc())
        assertTrue(f.message, f.message.contains("no Verilog/SystemVerilog source files"))
        assertEquals(listOf("oops"), f.stderrTail)
    }

    fun testFusesocTwoEdamFiles() {
        installFusesoc(
            """
            wr=; prev=
            for a in "${'$'}@"; do [ "${'$'}prev" = --work-root ] && wr=${'$'}a; prev=${'$'}a; done
            cp '${edam.path}' "${'$'}wr/a.eda.yml"
            cp '${edam.path}' "${'$'}wr/b.eda.yml"
            echo oops >&2
            """.trimIndent() + "\n",
        )
        val f = failed(runFusesoc())
        assertTrue(f.message, f.message.contains("found 2"))
        assertEquals(listOf("oops"), f.stderrTail)
    }

    fun testFusesocBadEdam() {
        File(base, "bad.yml").writeText("files: [unterminated\n")
        installFusesoc(
            """
            wr=; prev=
            for a in "${'$'}@"; do [ "${'$'}prev" = --work-root ] && wr=${'$'}a; prev=${'$'}a; done
            cp '${File(base, "bad.yml").path}' "${'$'}wr/x.eda.yml"
            echo oops >&2
            """.trimIndent() + "\n",
        )
        val f = failed(runFusesoc())
        assertTrue(f.message, f.message.contains("output could not be read"))
        assertEquals(listOf("oops"), f.stderrTail)
    }

    // The EDAM file exists but cannot be opened (IOException on read).
    fun testFusesocUnreadableEdam() {
        installFusesoc(
            """
            wr=; prev=
            for a in "${'$'}@"; do [ "${'$'}prev" = --work-root ] && wr=${'$'}a; prev=${'$'}a; done
            cp '${edam.path}' "${'$'}wr/x.eda.yml"
            chmod 000 "${'$'}wr/x.eda.yml"
            echo oops >&2
            """.trimIndent() + "\n",
        )
        val f = failed(runFusesoc())
        assertTrue(f.message, f.message.contains("cannot read FuseSoC output"))
        assertEquals(listOf("oops"), f.stderrTail)
    }

    // F13a: core and target are trimmed before they reach argv; a blank target adds no --target.
    fun testFusesocTrimsCoreAndTarget() {
        installEdamCopy()
        converted(runFusesoc(core = " ::probe:0.1 ", target = " sim "))
        val a = args()
        assertEquals(listOf("--target", "sim"), a.subList(a.indexOf("--target"), a.indexOf("--target") + 2))
        assertEquals("::probe:0.1", a.last())
        converted(runFusesoc(target = "  "))
        assertFalse(args().contains("--target"))
    }

    // F13b: the work root cannot be created (its parent is a regular file).
    fun testFusesocWorkRootCannotBeCreated() {
        installEdamCopy()
        val parent = File(base, "afile").apply { writeText("x") }
        val f = failed(
            RtlumeFilelistGenerationRunner.runFusesoc(
                fusesoc.path, root, "::probe:0.1", "", File(parent, "work").toPath(), 60_000,
            ),
        )
        assertTrue(f.message, f.message.contains("cannot prepare FuseSoC work root"))
        assertFalse(argsFile.exists())
    }

    // F5, F4: <system>/rtlume/fusesoc/<sanitized locationHash>.
    fun testFusesocWorkRootIsUnderSystemDirWithSanitizedHash() {
        val wr = RtlumeFilelistGenerationRunner.fusesocWorkRoot(project)
        val parent = PathManager.getSystemDir().resolve("rtlume").resolve("fusesoc")
        assertEquals(parent, wr.parent)
        assertEquals(sanitizeDirSegment(project.locationHash), wr.fileName.toString())
    }

    // G3: the pure function sanitizes the hash into a single path segment.
    fun testFusesocWorkRootPureSanitizesHash() {
        val systemDir = File(base, "sys").toPath()
        val hash = "a b/../c"
        val wr = RtlumeFilelistGenerationRunner.fusesocWorkRoot(systemDir, hash)
        assertEquals(systemDir.resolve("rtlume").resolve("fusesoc"), wr.parent)
        assertEquals(sanitizeDirSegment(hash), wr.fileName.toString())
    }

    fun testFusesocBadCoreDoesNotRun() {
        installEdamCopy()
        for (core in listOf("   ", "", "-bad", " -bad")) {
            failed(runFusesoc(core = core))
        }
        failed(runFusesoc(target = "-t"))
        failed(runFusesoc(target = " -t"))
        assertFalse(argsFile.exists())
    }
}
