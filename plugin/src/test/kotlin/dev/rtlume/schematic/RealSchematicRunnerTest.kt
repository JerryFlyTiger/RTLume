package dev.rtlume.schematic

import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.yosys.RtlumeYosysPathResolver
import dev.rtlume.schematic.view.RtlumeDiagram
import dev.rtlume.schematic.view.diagramTarget
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path

/**
 * Drives [SchematicRunner] with a real yosys and a real Graphviz `dot` (PLAN.md M23 F1): schematic and FSM mode on
 * the fixtures of A1 and A2, both palettes, a netlist path with a space and a semicolon, a missing FSM and a missing
 * top. Requires yosys and dot on PATH; fails (does not skip) if either is missing.
 * Registered in dev/check-real-server-tests.sh.
 *
 * CI runs the Ubuntu apt yosys (about 0.33) and its Graphviz (about 2.42), a developer machine much newer ones, so
 * assertions use only what the product parses out of the tools' output (node kinds and names, source targets, layout
 * boxes, the palette colours in the svg), never the text of a yosys or dot message.
 */
class RealSchematicRunnerTest : RtlumePlatformTestCase() {

    private var preexistingChildPids: Set<Long> = emptySet()
    private var savedYosysPath: String? = null
    private var savedDotPath: String? = null
    private lateinit var yosysPath: String
    private lateinit var dotPath: String
    private var tempDir: Path? = null
    private lateinit var workDir: Path

    override fun setUp() {
        super.setUp()
        preexistingChildPids = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()
        val settings = RtlumeSettings.getInstance()
        savedYosysPath = settings.yosysPath
        savedDotPath = settings.dotPath
        settings.yosysPath = ""
        settings.dotPath = ""
        // Resolved after the overrides are cleared, so this checks the PATH lookup the product will use.
        val yosys = RtlumeYosysPathResolver.resolve()
        if (yosys !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("yosys not found on PATH (brew install yosys / apt-get install yosys); this test must fail, not skip.")
        }
        val dot = RtlumeDotPathResolver.resolve()
        if (dot !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("dot not found on PATH (brew install graphviz / apt-get install graphviz); this test must fail, not skip.")
        }
        yosysPath = (yosys as RtlumeExecutablePathResolver.Resolution.Found).path
        dotPath = (dot as RtlumeExecutablePathResolver.Resolution.Found).path
        RtlumeExecutableWarmup.warmUp(yosysPath)
        RtlumeExecutableWarmup.warmUp(dotPath)
        // A space in the path: the write_json argument is quoted for it.
        val dir = Files.createTempDirectory("rtlume real schematic")
        tempDir = dir
        workDir = dir.toRealPath()
    }

    override fun tearDown() {
        // Every step runs even if an earlier one fails, but the first failure is rethrown at the end.
        var failure: Throwable? = null
        fun record(t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        fun step(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                record(t)
            }
        }
        savedYosysPath?.let { saved -> step { RtlumeSettings.getInstance().yosysPath = saved } }
        savedDotPath?.let { saved -> step { RtlumeSettings.getInstance().dotPath = saved } }
        step {
            val leaked = ProcessHandle.current().descendants()
                .filter { it.pid() !in preexistingChildPids && it.isAlive }
                .filter {
                    val name = it.info().command().orElse("").substringAfterLast('/')
                    name.startsWith("yosys") || name.startsWith("dot")
                }
                .toList()
            val described = leaked.map { "${it.pid()} ${it.info().commandLine().orElse("?")}" }
            leaked.forEach { it.destroyForcibly() }
            if (leaked.isNotEmpty()) throw AssertionError("leaked yosys or dot process(es): $described")
        }
        tempDir?.let { d ->
            step {
                if (!d.toFile().deleteRecursively() || Files.exists(d)) throw AssertionError("could not delete temp dir $d")
            }
        }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            record(t)
        }
        failure?.let { throw it }
    }

    private fun fixture(name: String): Path {
        val text = javaClass.getResource("/schematic/$name")!!.readText()
        val target = workDir.resolve(name.substringAfterLast('/'))
        Files.writeString(target, text)
        return target
    }

    private fun filelist(file: Path) =
        Filelist(listOf(file.toString()), emptyList(), emptyMap(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    /** The netlist goes to a directory whose name has a space and a semicolon. */
    private fun jsonPath(): Path = workDir.resolve("json dir;x").resolve("netlist.json")

    /** The real processes and the default runner; the netlist must be gone on every path. */
    private fun runReal(
        file: Path,
        top: String,
        mode: SchematicMode,
        palette: DotPalette = DotPalette.LIGHT,
    ): SchematicRunResult {
        val json = jsonPath()
        try {
            return SchematicRunner.run(filelist(file), workDir, yosysPath, dotPath, top, mode, palette, json)
        } finally {
            assertFalse("the netlist must be deleted on every path", Files.exists(json))
        }
    }

    private fun ok(r: SchematicRunResult): List<RtlumeDiagram> {
        if (r is SchematicRunResult.Failed) fail("Failed: ${r.message}; stderr tail: ${r.stderrTail}")
        assertTrue(r.toString(), r is SchematicRunResult.Ok)
        return (r as SchematicRunResult.Ok).diagrams
    }

    private fun assertBoxesAndSize(d: RtlumeDiagram) {
        for (id in d.nodes.keys) {
            assertEquals("layout box for node $id of ${d.title}", 1, d.layout.boxes.count { it.id == id })
        }
        assertTrue("layout width ${d.layout.width}", d.layout.width > 0)
        assertTrue("layout height ${d.layout.height}", d.layout.height > 0)
        // A click is hit-tested against these boxes in viewBox coordinates; 1 unit of slack for rounding.
        for (box in d.layout.boxes) {
            assertTrue("empty box $box of ${d.title}", box.area > 0)
            assertTrue("box $box outside width ${d.layout.width}", box.left >= -1 && box.right <= d.layout.width + 1)
            assertTrue("box $box outside height ${d.layout.height}", box.top >= -1 && box.bottom <= d.layout.height + 1)
        }
    }

    fun testSchematicOfTopHasInstancesBoxesAndLightColours() {
        val file = fixture("top.sv")
        val diagrams = ok(runReal(file, "top", SchematicMode.SCHEMATIC))
        assertEquals(1, diagrams.size)
        val d = diagrams[0]
        assertEquals("top schematic", d.title)

        val leaf = d.nodes.values.filter { it.kind == DotNodeKind.INSTANCE && it.name == "u_leaf" }
        assertEquals("u_leaf INSTANCE nodes in ${d.nodes.values}", 1, leaf.size)
        val target = diagramTarget(leaf[0], workDir)
        assertNotNull("no source target for u_leaf: ${leaf[0]}", target)
        assertEquals(file.toRealPath(), target!!.path.toRealPath())
        // `leaf u_leaf(...)` is on line 21 of top.sv; the target line is 0-based.
        assertEquals(20, target.line)
        assertEquals(1, d.nodes.values.count { it.kind == DotNodeKind.INSTANCE && it.name == "u_fsm" })

        assertBoxesAndSize(d)
        assertTrue("light svg lacks ${DotPalette.LIGHT.background}", d.svg.contains(DotPalette.LIGHT.background, ignoreCase = true))
        assertFalse("light svg has ${DotPalette.DARK.background}", d.svg.contains(DotPalette.DARK.background, ignoreCase = true))
    }

    /** Stands in for a runIde check that the palette reaches the real dot. */
    fun testSchematicWithDarkPaletteColoursTheSvgDark() {
        val file = fixture("top.sv")
        val d = ok(runReal(file, "top", SchematicMode.SCHEMATIC, DotPalette.DARK)).single()
        assertTrue("dark svg lacks ${DotPalette.DARK.background}", d.svg.contains(DotPalette.DARK.background, ignoreCase = true))
        assertFalse("dark svg has ${DotPalette.LIGHT.background}", d.svg.contains(DotPalette.LIGHT.background, ignoreCase = true))
        assertBoxesAndSize(d)
    }

    fun testFsmOfEnumFsmHasThreeNamedStates() {
        val file = fixture("fsm/enum_fsm.sv")
        val diagrams = ok(runReal(file, "fsm", SchematicMode.FSM))
        assertEquals(1, diagrams.size)
        val d = diagrams[0]
        // "$top ${m.name} FSM": the machine is the register `st` of module fsm.
        assertEquals("fsm st FSM", d.title)
        val states = d.nodes.values.filter { it.kind == DotNodeKind.STATE }
        assertEquals(states.toString(), 3, states.size)
        assertEquals(setOf("IDLE", "RUN", "DONE"), states.map { it.name }.toSet())
        assertBoxesAndSize(d)
    }

    fun testFsmOfTwoFsmsGivesTwoDiagramsOfThreeStates() {
        val file = fixture("fsm/two_fsm.sv")
        val diagrams = ok(runReal(file, "two_fsm", SchematicMode.FSM, DotPalette.DARK))
        assertEquals(diagrams.map { it.title }.toString(), 2, diagrams.size)
        assertEquals(setOf("two_fsm sa FSM", "two_fsm sb FSM"), diagrams.map { it.title }.toSet())
        for (d in diagrams) {
            assertEquals(d.title, 3, d.nodes.values.count { it.kind == DotNodeKind.STATE })
            assertBoxesAndSize(d)
            // The FSM generator has its own graph attributes, so the palette needs its own check.
            assertTrue("dark svg lacks ${DotPalette.DARK.background}", d.svg.contains(DotPalette.DARK.background, ignoreCase = true))
            assertFalse("dark svg has ${DotPalette.LIGHT.background}", d.svg.contains(DotPalette.LIGHT.background, ignoreCase = true))
        }
    }

    fun testFsmModeOnCombinationalModuleIsNoFsm() {
        val file = fixture("comb.sv")
        val r = runReal(file, "comb", SchematicMode.FSM)
        if (r is SchematicRunResult.Failed) fail("Failed: ${r.message}; stderr tail: ${r.stderrTail}")
        assertEquals(SchematicRunResult.NoFsm, r)
    }

    fun testMissingTopIsFailedWithTheNameInStderr() {
        val file = fixture("top.sv")
        val r = runReal(file, "nosuch", SchematicMode.SCHEMATIC)
        assertTrue(r.toString(), r is SchematicRunResult.Failed)
        r as SchematicRunResult.Failed
        assertTrue("message: ${r.message}", r.message.startsWith("yosys exited with code"))
        assertTrue("stderr tail lacks the top name: ${r.stderrTail}", r.stderrTail.any { it.contains("nosuch") })
    }
}
