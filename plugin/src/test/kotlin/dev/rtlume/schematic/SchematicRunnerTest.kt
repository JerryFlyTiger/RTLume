package dev.rtlume.schematic

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.ProgressIndicator
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.exec.RtlumeStdinProcessRunner
import dev.rtlume.run.filelist.Filelist
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

private typealias Runner = (GeneralCommandLine, String?, Int) -> ProcessOutput

/**
 * [SchematicRunner] with a fake yosys (copies a fixture to the `write_json` path of its `-p` argument) and a fake
 * dot (records argv and stdin, prints a fixture). No real tool runs (PLAN.md M23 E1).
 *
 * In the fake scripts a section sign stands for a dollar sign, so the Kotlin strings need no escaping.
 */
class SchematicRunnerTest : RtlumePlatformTestCase() {

    private val fakeYosys = RtlumeSharedFakeExecutable.named("fake-yosys-schematic")
    private val fakeDot = RtlumeSharedFakeExecutable.named("fake-dot-schematic")
    private lateinit var work: Path
    private lateinit var jsonPath: Path

    override fun setUp() {
        super.setUp()
        work = Files.createTempDirectory("rtlume-schematic-runner-test").toRealPath()
        jsonPath = work.resolve("netlist").resolve("n.json")
        Files.writeString(work.resolve("a.sv"), "module top; endmodule\n")
        Files.writeString(work.resolve("schem.svg"), res("view/schem.svg"))
        Files.writeString(work.resolve("schem.json"), res("view/schem.json"))
        Files.writeString(work.resolve("fsm.svg"), res("view/fsm.svg"))
        Files.writeString(work.resolve("fsm.json"), res("view/fsm.json"))
        installDot()
    }

    override fun tearDown() {
        var failure: Throwable? = null
        fun step(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        step { fakeYosys.install("exit 3\n") }
        step { fakeDot.install("exit 3\n") }
        if (::work.isInitialized) step { check(work.toFile().deleteRecursively()) { "couldn't delete $work" } }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        failure?.let { throw it }
    }

    private fun res(path: String): String = javaClass.getResource("/schematic/$path")!!.readText()

    private fun sh(s: String) = s.replace('§', '$')

    private fun f(name: String): File = work.resolve(name).toFile()

    private fun lines(name: String): List<String> = if (f(name).exists()) f(name).readLines() else emptyList()

    /** Fake yosys: records count, cwd, argv; copies [fixture] (a path) to the `write_json` target; then [extra]. */
    private fun installYosys(fixture: String?, extra: String = "") {
        val copy = if (fixture == null) "" else "cp '$fixture' \"§out\""
        fakeYosys.install(
            sh(
                """
                echo x >> '${work.resolve("ycount")}'
                pwd > '${work.resolve("ycwd")}'
                for a in "§@"; do printf '%s\n' "§a" >> '${work.resolve("yargv")}'; done
                out=; prev=
                for a in "§@"; do
                  if [ "§prev" = -p ]; then
                    case "§a" in 'write_json "'*) out=§{a#'write_json "'}; out=§{out%'"'};; esac
                  fi
                  prev=§a
                done
                $copy
                $extra
                """.trimIndent() + "\n",
            ),
        )
    }

    private fun yosysFixture(name: String): String {
        val p = work.resolve("fixture-${name.replace('/', '_')}")
        Files.writeString(p, res(name))
        return p.toString()
    }

    /** Fake dot: appends argv and stdin to files; prints the svg or json by its first argument. */
    private fun installDot(svg: String = "schem.svg", json: String = "schem.json", extra: String = "") {
        fakeDot.install(
            sh(
                """
                echo x >> '${work.resolve("dcount")}'
                printf '%s\n' "§*" >> '${work.resolve("dargv")}'
                $extra
                cat >> '${work.resolve("dstdin")}'
                case "§1" in
                  -Tsvg) cat '${work.resolve(svg)}';;
                  -Tjson) cat '${work.resolve(json)}';;
                  *) exit 5;;
                esac
                """.trimIndent() + "\n",
            ),
        )
    }

    private fun filelist(
        files: List<String> = listOf(work.resolve("a.sv").toString()),
        unknownArgs: List<String> = emptyList(),
    ) = Filelist(files, emptyList(), emptyMap(), emptyList(), emptyList(), emptyList(), unknownArgs, emptyList())

    /** The real process runner, for the test wrappers to delegate to. */
    private val real: Runner = { c, s, t -> RtlumeStdinProcessRunner.run(c, s, t) }

    private class Call(val exe: String, val stdin: String?, val timeoutMs: Int)

    /** Records every call, delegates to the real runner, then lets [after] see or replace the output. */
    private fun recorder(calls: MutableList<Call>, after: (Call, ProcessOutput) -> ProcessOutput = { _, o -> o }): Runner =
        { c, s, t ->
            val call = Call(c.exePath, s, t)
            calls += call
            after(call, real(c, s, t))
        }

    private fun run(
        top: String = "top",
        mode: SchematicMode = SchematicMode.SCHEMATIC,
        filelist: Filelist = filelist(),
        path: Path = jsonPath,
        yosysTimeoutMs: Int = 20_000,
        dotTimeoutMs: Int = 20_000,
        maxCells: Int = SchematicDot.DEFAULT_MAX_CELLS,
        maxNetlistBytes: Long = SchematicRunner.MAX_NETLIST_BYTES,
        palette: DotPalette = DotPalette.LIGHT,
        workDir: Path = work,
        runner: Runner = real,
    ): SchematicRunResult {
        try {
            return SchematicRunner.run(
                filelist, workDir, fakeYosys.path, fakeDot.path, top, mode, palette, path,
                yosysTimeoutMs, dotTimeoutMs, maxCells, maxNetlistBytes, runner,
            )
        } finally {
            assertFalse("the netlist must be deleted on every path", Files.exists(path))
        }
    }

    /** `run()` with no arguments would resolve to `TestCase.run()`. */
    private fun runIt(): SchematicRunResult = run(top = "top")

    private fun failed(r: SchematicRunResult): SchematicRunResult.Failed {
        assertTrue(r.toString(), r is SchematicRunResult.Failed)
        return r as SchematicRunResult.Failed
    }

    private fun ok(r: SchematicRunResult): SchematicRunResult.Ok {
        assertTrue(r.toString(), r is SchematicRunResult.Ok)
        return r as SchematicRunResult.Ok
    }

    fun testSchematicOk() {
        installYosys(yosysFixture("top.json"))
        val diagrams = ok(run(filelist = filelist(unknownArgs = listOf("--foo")))).diagrams
        assertEquals(1, diagrams.size)
        val d = diagrams.single()
        assertEquals("top schematic", d.title)
        assertEquals(work, d.workDirectory)
        assertEquals(DotPalette.LIGHT, d.palette)
        assertEquals(res("view/schem.svg"), d.svg)
        assertTrue(d.nodes.isNotEmpty())
        assertTrue(d.notes.toString(), d.notes.any { it.contains("--foo") })

        val argv = lines("yargv")
        assertEquals(12, argv.size)
        assertEquals(listOf("-Q", "-T", "-p"), argv.subList(0, 3))
        assertTrue(argv[3], argv[3].startsWith("read_verilog -sv ") && argv[3].contains("a.sv"))
        assertEquals(
            listOf(
                "-p", "hierarchy -top top", "-p", "proc", "-p", "opt_clean", "-p", "write_json \"$jsonPath\"",
            ),
            argv.subList(4, 12),
        )
        assertEquals(listOf(work.toString()), lines("ycwd"))
        assertEquals(listOf("-Tsvg", "-Tjson"), lines("dargv"))
        // Both dot runs get the same graph text on stdin.
        val stdin = f("dstdin").readText()
        assertTrue(stdin.length % 2 == 0 && stdin.substring(0, stdin.length / 2) == stdin.substring(stdin.length / 2))
        assertTrue(stdin, stdin.contains("digraph"))
    }

    fun testFsmOk() {
        installYosys(yosysFixture("fsm/two_fsm.json"))
        installDot("fsm.svg", "fsm.json")
        val diagrams = ok(run(top = "two_fsm", mode = SchematicMode.FSM)).diagrams
        assertEquals(2, diagrams.size)
        val titles = diagrams.map { it.title }
        assertEquals(titles.toString(), 2, titles.toSet().size)
        for (t in titles) assertTrue(t, t.startsWith("two_fsm ") && t.endsWith(" FSM"))
        assertEquals(res("view/fsm.svg"), diagrams[0].svg)
        assertEquals(
            listOf(
                "-p", "hierarchy -top two_fsm", "-p", "proc", "-p", "opt -nosdff -nodffe", "-p", "fsm_detect",
                "-p", "fsm_extract", "-p", "write_json \"$jsonPath\"",
            ),
            lines("yargv").drop(4),
        )
        assertEquals(listOf("-Tsvg", "-Tjson", "-Tsvg", "-Tjson"), lines("dargv"))
    }

    fun testFsmWithoutFsmCellIsNoFsm() {
        installYosys(yosysFixture("top.json"))
        assertEquals(SchematicRunResult.NoFsm, run(top = "top", mode = SchematicMode.FSM))
        assertFalse("dot must not run", f("dcount").exists())
    }

    /** `two_fsm.json` with two more `$fsm` cells (copies of `sa`): `sc` is good, `sd` lacks STATE_NUM_LOG2. */
    private fun fourFsmNetlist(): String {
        val root = JsonParser.parseString(res("fsm/two_fsm.json")).asJsonObject
        val cells = root.getAsJsonObject("modules").getAsJsonObject("two_fsm").getAsJsonObject("cells")
        val sa = cells.getAsJsonObject("\$fsm\$\\sa\$35")
        val sc = sa.deepCopy()
        sc.getAsJsonObject("parameters").addProperty("NAME", "\\sc")
        cells.add("\$fsm\$\\sc\$40", sc)
        val sd: JsonObject = sa.deepCopy()
        sd.getAsJsonObject("parameters").remove("STATE_NUM_LOG2")
        cells.add("\$fsm\$\\sd\$41", sd)
        return root.toString()
    }

    fun testPartialFsmErrorGoesToNotesOfEveryDiagram() {
        val p = work.resolve("partial.json")
        Files.writeString(p, fourFsmNetlist())
        installYosys(p.toString())
        installDot("fsm.svg", "fsm.json")
        val diagrams = ok(
            run(top = "two_fsm", mode = SchematicMode.FSM, filelist = filelist(unknownArgs = listOf("--foo"))),
        ).diagrams
        assertEquals(diagrams.map { it.title }.toString(), 3, diagrams.size)
        assertEquals(setOf("two_fsm sa FSM", "two_fsm sb FSM", "two_fsm sc FSM"), diagrams.map { it.title }.toSet())
        for (d in diagrams) {
            assertTrue(d.notes.toString(), d.notes.contains("\$fsm\$\\sd\$41: missing parameter STATE_NUM_LOG2"))
            assertTrue(d.notes.toString(), d.notes.any { it.startsWith("Ignored unknown filelist arguments: --foo") })
        }
        assertEquals(listOf("-Tsvg", "-Tjson", "-Tsvg", "-Tjson", "-Tsvg", "-Tjson"), lines("dargv"))
    }

    fun testSchematicNotesReachTheDiagram() {
        installYosys(yosysFixture("mystery.json"))
        val d = ok(run(top = "t2", filelist = filelist(unknownArgs = listOf("--foo")))).diagrams.single()
        assertTrue(d.notes.toString(), d.notes.contains("m0 (mystery): port directions unknown"))
        assertTrue(d.notes.toString(), d.notes.any { it.contains("--foo") })
    }

    fun testCustomPaletteReachesDot() {
        installYosys(yosysFixture("top.json"))
        val palette = DotPalette.LIGHT.copy(background = "#abcdef", accent = "#123457")
        val d = ok(run(palette = palette)).diagrams.single()
        assertEquals(palette, d.palette)
        val stdin = f("dstdin").readText()
        assertTrue(stdin, stdin.contains("#abcdef"))
        assertFalse(stdin, stdin.contains(DotPalette.LIGHT.background))
    }

    fun testCustomPaletteReachesFsmDot() {
        installYosys(yosysFixture("fsm/two_fsm.json"))
        installDot("fsm.svg", "fsm.json")
        val palette = DotPalette.LIGHT.copy(background = "#abcdef", accent = "#123457")
        val diagrams = ok(run(top = "two_fsm", mode = SchematicMode.FSM, palette = palette)).diagrams
        assertEquals(2, diagrams.size)
        for (d in diagrams) assertEquals(palette, d.palette)
        val stdin = f("dstdin").readText()
        assertTrue(stdin, stdin.contains("#abcdef"))
        assertFalse(stdin, stdin.contains(DotPalette.LIGHT.background))
    }

    fun testSpaceInWorkDirMakesIncludeDirectoryRelative() {
        installYosys(yosysFixture("top.json"))
        val spaced = work.resolve("w s")
        val inc = Files.createDirectories(spaced.resolve("inc"))
        val fl = Filelist(
            listOf(work.resolve("a.sv").toString()), listOf(inc.toString()), emptyMap(), emptyList(), emptyList(),
            emptyList(), emptyList(), emptyList(),
        )
        ok(run(filelist = fl, workDir = spaced))
        val read = lines("yargv")[3]
        assertTrue(read, read.startsWith("read_verilog -sv -Iinc "))
        assertEquals(listOf(spaced.toString()), lines("ycwd"))
    }

    fun testAllFsmErrorsIsFailed() {
        val text = res("fsm/two_fsm.json").replace("\"STATE_NUM_LOG2\"", "\"X_NUM_LOG2\"")
        val p = work.resolve("allbad.json")
        Files.writeString(p, text)
        installYosys(p.toString())
        val r = failed(run(top = "two_fsm", mode = SchematicMode.FSM))
        assertTrue(r.message, r.message.contains("state machines"))
        assertFalse(f("dcount").exists())
    }

    fun testTopInjectionDoesNotRun() {
        installYosys(yosysFixture("top.json"))
        for (top in listOf("a;b", "", "a b", "1a", "a\nb")) {
            val r = failed(run(top = top))
            assertTrue(r.message, r.message.contains("not a plain identifier"))
        }
        assertFalse("yosys must not run", f("ycount").exists())
        assertFalse(f("dcount").exists())
    }

    fun testReadErrorsDoNotRun() {
        installYosys(yosysFixture("top.json"))
        failed(run(filelist = filelist(files = listOf(work.resolve("bad\nname.sv").toString()))))
        assertFalse("yosys must not run", f("ycount").exists())
    }

    fun testQuoteInNetlistPathDoesNotRun() {
        installYosys(yosysFixture("top.json"))
        val r = failed(run(path = work.resolve("q\"x").resolve("n.json")))
        assertTrue(r.message, r.message.contains("netlist path"))
        assertFalse("yosys must not run", f("ycount").exists())
        assertFalse("directory must not be created", f("q\"x").exists())
    }

    // The yosys fakes below write the netlist first, so run()'s "deleted on every path" check is not vacuous.
    fun testYosysNonZeroExit() {
        installYosys(yosysFixture("top.json"), "echo 'ERROR: boom' >&2\nexit 1")
        val r = failed(runIt())
        assertTrue(r.message, r.message.contains("yosys exited with code 1"))
        assertEquals(listOf("ERROR: boom"), r.stderrTail)
        assertFalse(f("dcount").exists())
    }

    fun testYosysStderrTailKeepsTheLastTwentyLinesInOrder() {
        installYosys(null, sh("for i in §(seq 1 25); do echo \"line §i\" >&2; done\nexit 1"))
        val r = failed(runIt())
        assertEquals((6..25).map { "line $it" }, r.stderrTail)
    }

    fun testYosysTimeout() {
        installYosys(yosysFixture("top.json"), "echo 'slow' >&2\nexec sleep 30")
        val r = failed(run(yosysTimeoutMs = 3_000))
        assertTrue(r.message, r.message.contains("yosys timed out"))
        assertEquals(listOf("slow"), r.stderrTail)
        assertFalse(f("dcount").exists())
    }

    fun testYosysWritesNoNetlist() {
        installYosys(null, "echo 'warning: nothing' >&2")
        val r = failed(runIt())
        assertTrue(r.message, r.message.contains("no netlist"))
        assertEquals(listOf("warning: nothing"), r.stderrTail)
    }

    fun testNetlistOverTheLimitIsFailed() {
        installYosys(yosysFixture("top.json"))
        val size = res("top.json").toByteArray().size
        val r = failed(run(maxNetlistBytes = 10))
        assertTrue(r.message, r.message.contains("$size") && r.message.contains("10 bytes") && r.message.contains("too large"))
        assertFalse("dot must not run", f("dcount").exists())
        // The limit applies to FSM mode too.
        val r2 = failed(run(top = "two_fsm", mode = SchematicMode.FSM, maxNetlistBytes = 10))
        assertTrue(r2.message, r2.message.contains("too large"))
        assertFalse(f("dcount").exists())
    }

    fun testNetlistAtTheLimitIsRead() {
        installYosys(yosysFixture("top.json"))
        ok(run(maxNetlistBytes = res("top.json").toByteArray().size.toLong()))
    }

    /** The product path misses several levels on the first run. */
    fun testMissingNetlistDirectoriesAreAllCreated() {
        installYosys(yosysFixture("top.json"))
        ok(run(path = work.resolve("a").resolve("b").resolve("n.json")))
    }

    fun testRelativeNetlistPathDoesNotRun() {
        installYosys(yosysFixture("top.json"))
        val r = failed(run(path = Path.of("rel", "n.json")))
        assertTrue(r.message, r.message.contains("not absolute"))
        assertFalse("yosys must not run", f("ycount").exists())
    }

    fun testNewlineInNetlistPathDoesNotRun() {
        installYosys(yosysFixture("top.json"))
        val r = failed(run(path = work.resolve("a\nb").resolve("n.json")))
        assertTrue(r.message, r.message.contains("netlist path"))
        assertFalse("yosys must not run", f("ycount").exists())
        assertFalse("directory must not be created", f("a\nb").exists())
    }

    fun testNetlistDirectoryCannotBeCreated() {
        installYosys(yosysFixture("top.json"))
        Files.writeString(work.resolve("plain"), "x")
        val r = failed(run(path = work.resolve("plain").resolve("sub").resolve("n.json")))
        assertTrue(r.message, r.message.startsWith("could not create the netlist directory"))
        assertFalse("yosys must not run", f("ycount").exists())
    }

    fun testToolCallsGetTheirTimeouts() {
        installYosys(yosysFixture("top.json"))
        val calls = mutableListOf<Call>()
        ok(run(yosysTimeoutMs = 11_111, dotTimeoutMs = 22_222, runner = recorder(calls)))
        assertEquals(listOf(fakeYosys.path, fakeDot.path, fakeDot.path), calls.map { it.exe })
        assertEquals(listOf(11_111, 22_222, 22_222), calls.map { it.timeoutMs })
    }

    /** The default [SchematicRunner.run] `processRunner` is what the product uses; every other test passes one. */
    fun testDefaultProcessRunnerRunsTheWholePipeline() {
        installYosys(yosysFixture("top.json"))
        try {
            ok(
                SchematicRunner.run(
                    filelist(), work, fakeYosys.path, fakeDot.path, "top", SchematicMode.SCHEMATIC, DotPalette.LIGHT,
                    jsonPath,
                ),
            )
        } finally {
            assertFalse(Files.exists(jsonPath))
        }
        assertTrue(f("dstdin").readText().contains("digraph"))
    }

    fun testDefaultTimeoutsAreTheDocumentedOnes() {
        installYosys(yosysFixture("top.json"))
        val calls = mutableListOf<Call>()
        try {
            ok(
                SchematicRunner.run(
                    filelist(), work, fakeYosys.path, fakeDot.path, "top", SchematicMode.SCHEMATIC, DotPalette.LIGHT,
                    jsonPath, processRunner = recorder(calls),
                ),
            )
        } finally {
            assertFalse(Files.exists(jsonPath))
        }
        assertEquals(listOf(300_000, 60_000, 60_000), calls.map { it.timeoutMs })
    }

    fun testCancelledWinsOverTimeout() {
        val both = ProcessOutput().also {
            it.setCancelled()
            it.setTimeout()
        }
        installYosys(yosysFixture("top.json"))
        try {
            run(runner = { _, _, _ -> both })
            fail("run returned instead of cancelling")
        } catch (e: ProcessCanceledException) {
            // expected
        }
    }

    fun testCancellationExceptionBecomesProcessCanceled() {
        val ce = java.util.concurrent.CancellationException("x")
        installYosys(yosysFixture("top.json"))
        try {
            run(runner = { _, _, _ -> throw ce })
            fail("run returned instead of throwing")
        } catch (e: ProcessCanceledException) {
            assertSame(ce, e.cause)
        }
    }

    fun testYosysCannotStart() {
        val r = SchematicRunner.run(
            filelist(), work, work.resolve("nosuch-yosys").toString(), fakeDot.path, "top", SchematicMode.SCHEMATIC,
            DotPalette.LIGHT, jsonPath,
        )
        assertTrue(r.toString(), r is SchematicRunResult.Failed && r.message.contains("failed to start yosys"))
    }

    fun testBrokenJson() {
        val p = work.resolve("broken.json")
        Files.writeString(p, "{ not json")
        installYosys(p.toString())
        val r = failed(runIt())
        assertTrue(r.message, r.message.contains("yosys netlist"))
        assertFalse(f("dcount").exists())
    }

    fun testModuleNotInJson() {
        installYosys(yosysFixture("top.json"))
        for (mode in SchematicMode.values()) {
            val r = failed(run(top = "nosuch", mode = mode))
            assertTrue(r.message, r.message.contains("'nosuch' is not in the yosys netlist"))
        }
        assertFalse(f("dcount").exists())
    }

    fun testTooLarge() {
        installYosys(yosysFixture("top.json"))
        val r = run(maxCells = 0)
        assertTrue(r.toString(), r is SchematicRunResult.TooLarge && r.cellCount > 0)
        assertFalse(f("dcount").exists())
    }

    fun testDotNonZeroExit() {
        installYosys(yosysFixture("top.json"))
        installDot(extra = "echo 'dot: bad' >&2\nexit 2")
        val r = failed(runIt())
        assertTrue(r.message, r.message.contains("dot exited with code 2"))
        assertEquals(listOf("dot: bad"), r.stderrTail)
    }

    fun testDotTimeout() {
        installYosys(yosysFixture("top.json"))
        installDot(extra = "exec sleep 30")
        val r = failed(run(dotTimeoutMs = 500))
        assertTrue(r.message, r.message.contains("dot timed out"))
    }

    fun testSecondDotRunFails() {
        installYosys(yosysFixture("top.json"))
        installDot(extra = "if [ \"§1\" = -Tjson ]; then exit 4; fi".let { sh(it) })
        val r = failed(runIt())
        assertTrue(r.message, r.message.contains("dot exited with code 4"))
        assertEquals(listOf("-Tsvg", "-Tjson"), lines("dargv"))
    }

    fun testUnparsableLayoutIsFailedWithVersionHint() {
        installYosys(yosysFixture("top.json"))
        Files.writeString(work.resolve("junk.txt"), "junk")
        installDot("junk.txt", "junk.txt")
        val r = failed(runIt())
        assertTrue(r.message, r.message.contains("Graphviz version may be too old"))
    }

    private fun runCancelled(
        indicator: ProgressIndicator,
        result: Array<Throwable?>,
        runner: Runner = real,
        maxNetlistBytes: Long = SchematicRunner.MAX_NETLIST_BYTES,
    ) {
        try {
            ProgressManager.getInstance().runProcess({
                try {
                    run(top = "top", runner = runner, maxNetlistBytes = maxNetlistBytes)
                    result[0] = AssertionError("run returned instead of cancelling")
                } catch (e: ProcessCanceledException) {
                    result[0] = e
                }
            }, indicator)
        } catch (e: ProcessCanceledException) {
            result[0] = e
        }
    }

    private fun cancelWhenStarted(marker: File, indicator: EmptyProgressIndicator): Thread {
        val canceller = Thread {
            val deadline = System.nanoTime() + 20_000_000_000L
            while (!marker.exists() && System.nanoTime() < deadline) Thread.sleep(20)
            indicator.cancel()
        }
        canceller.start()
        return canceller
    }

    fun testCancelWhileYosysRuns() {
        val started = f("ystarted")
        installYosys(yosysFixture("top.json"), "touch '${started.path}'\nexec sleep 30")
        val indicator = EmptyProgressIndicator()
        val canceller = cancelWhenStarted(started, indicator)
        val result = arrayOfNulls<Throwable>(1)
        try {
            runCancelled(indicator, result)
        } finally {
            canceller.join(30_000)
        }
        assertTrue("yosys must have started", started.exists())
        assertTrue(result[0].toString(), result[0] is ProcessCanceledException)
        assertFalse("dot must not run", f("dcount").exists())
    }

    fun testCancelWhileDotRuns() {
        val started = f("dstarted")
        installYosys(yosysFixture("top.json"))
        installDot(extra = "touch '${started.path}'\nexec sleep 30")
        val indicator = EmptyProgressIndicator()
        val canceller = cancelWhenStarted(started, indicator)
        val result = arrayOfNulls<Throwable>(1)
        try {
            runCancelled(indicator, result)
        } finally {
            canceller.join(30_000)
        }
        assertTrue("dot must have started", started.exists())
        assertTrue(result[0].toString(), result[0] is ProcessCanceledException)
        assertEquals("the second dot run must not start", 1, lines("dcount").size)
    }

    /**
     * Deterministic: the wrapper cancels the indicator right after the yosys run returned normally, so only the
     * check before the next step (the netlist read, then the dot run) can end the pipeline.
     */
    fun testCancelBetweenYosysAndDot() {
        installYosys(yosysFixture("top.json"))
        val indicator = EmptyProgressIndicator()
        val calls = mutableListOf<Call>()
        val runner = recorder(calls) { call, out ->
            if (call.exe == fakeYosys.path) indicator.cancel()
            out
        }
        val result = arrayOfNulls<Throwable>(1)
        runCancelled(indicator, result, runner)
        assertTrue(result[0].toString(), result[0] is ProcessCanceledException)
        assertEquals(listOf(fakeYosys.path), calls.map { it.exe })
        assertEquals(listOf("x"), lines("ycount"))
        assertFalse("dot must not run after the cancel", f("dcount").exists())
    }

    /** Only the check after yosys can catch this one: without it the broken netlist gives a Failed. */
    fun testCancelAfterYosysWinsOverTheNetlistChecks() {
        val p = work.resolve("broken.json")
        Files.writeString(p, "{ not json")
        installYosys(p.toString())
        val indicator = EmptyProgressIndicator()
        val runner = recorder(mutableListOf()) { _, out ->
            indicator.cancel()
            out
        }
        val result = arrayOfNulls<Throwable>(1)
        runCancelled(indicator, result, runner)
        assertTrue(result[0].toString(), result[0] is ProcessCanceledException)
    }

    /** The check sits before the size check: moved behind the read, this would be a Failed. */
    fun testCancelAfterYosysWinsOverTheSizeLimit() {
        installYosys(yosysFixture("top.json"))
        val indicator = EmptyProgressIndicator()
        val runner = recorder(mutableListOf()) { _, out ->
            indicator.cancel()
            out
        }
        val result = arrayOfNulls<Throwable>(1)
        runCancelled(indicator, result, runner, maxNetlistBytes = 10)
        assertTrue(result[0].toString(), result[0] is ProcessCanceledException)
    }

    /** Only the check in front of each process can catch this one. */
    fun testCancelBetweenTheTwoDotRuns() {
        installYosys(yosysFixture("top.json"))
        val indicator = EmptyProgressIndicator()
        val calls = mutableListOf<Call>()
        val runner = recorder(calls) { call, out ->
            if (call.exe == fakeDot.path) indicator.cancel()
            out
        }
        val result = arrayOfNulls<Throwable>(1)
        runCancelled(indicator, result, runner)
        assertTrue(result[0].toString(), result[0] is ProcessCanceledException)
        assertEquals(listOf(fakeYosys.path, fakeDot.path), calls.map { it.exe })
    }

    /** The include directory is only reachable through the real path of [workDir]: `canonicalize` must be wired. */
    fun testSymlinkedWorkDirIncludeGoesThroughTheRealPath() {
        installYosys(yosysFixture("top.json"))
        val realDir = work.resolve("r s")
        val inc = Files.createDirectories(realDir.resolve("inc"))
        val link = Files.createSymbolicLink(work.resolve("link"), realDir)
        val fl = Filelist(
            listOf(work.resolve("a.sv").toString()), listOf(inc.toString()), emptyMap(), emptyList(), emptyList(),
            emptyList(), emptyList(), emptyList(),
        )
        ok(run(filelist = fl, workDir = link))
        val read = lines("yargv")[3]
        assertTrue(read, read.startsWith("read_verilog -sv -Iinc "))
    }
}
