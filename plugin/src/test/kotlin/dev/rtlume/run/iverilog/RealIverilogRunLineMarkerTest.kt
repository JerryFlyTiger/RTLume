package dev.rtlume.run.iverilog

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.lineMarker.LineMarkerActionWrapper
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CustomizedDataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * M13-3b: the gutter click path of a portless module, executed with real
 * iverilog/vvp. Two portless modules live in one file; only `-s <module>`
 * (from the configuration's topModule) decides which one runs, so each module
 * must print its own line and not the other's. Fails (does not skip) when
 * iverilog or vvp is missing, same rule as [RealIverilogRunConfigurationTest].
 */
class RealIverilogRunLineMarkerTest : RtlumePlatformTestCase() {

    private var tempDir: Path? = null

    override fun setUp() {
        super.setUp()
        if (RtlumeIverilogPathResolver.resolve() !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("iverilog not found on PATH; this test must fail, not skip.")
        }
        if (RtlumeVvpPathResolver.resolve() !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("vvp not found on PATH; this test must fail, not skip.")
        }
    }

    override fun tearDown() {
        try {
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.compilationSource = RtlumeCompilationSource.NONE
            settings.buildFile = ""
            tempDir?.toFile()?.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testGutterOfTbBRunsOnlyTbB() {
        val file = openTwoModuleFile()
        val configuration = configurationFromGutter("tb_b")
        assertEquals("tb_b", configuration.topModule)
        assertSingleFileMode(configuration, file)

        val (exitCode, output) = runToCompletion(configuration, 30)

        assertEquals("output: $output", 0, exitCode)
        assertTrue("output: $output", output.contains("from tb_b"))
        assertFalse("output: $output", output.contains("from tb_a"))
    }

    fun testGutterOfTbARunsOnlyTbA() {
        val file = openTwoModuleFile()
        val configuration = configurationFromGutter("tb_a")
        assertEquals("tb_a", configuration.topModule)
        assertSingleFileMode(configuration, file)

        val (exitCode, output) = runToCompletion(configuration, 30)

        assertEquals("output: $output", 0, exitCode)
        assertTrue("output: $output", output.contains("from tb_a"))
        assertFalse("output: $output", output.contains("from tb_b"))
    }

    fun testGutterInFilelistModeRunsOnlyTbB() {
        // Settings go in before the file is opened, so a language server that the
        // open starts never sees a half-configured project (review F2).
        lateinit var filelist: Path
        openTwoModuleFile { file ->
            filelist = file.resolveSibling("build.f")
            Files.writeString(filelist, "${file}\n")
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.buildFile = filelist.toString()
            settings.compilationSource = RtlumeCompilationSource.BUILD_FILE
        }

        val configuration = configurationFromGutter("tb_b")
        assertEquals("tb_b", configuration.topModule)
        assertEquals(filelist.toString(), configuration.filelistPath)
        assertTrue("filelist mode must not also carry source files: ${configuration.sourceFiles}", configuration.sourceFiles.isEmpty())

        val (exitCode, output) = runToCompletion(configuration, 30)

        assertEquals("output: $output", 0, exitCode)
        assertTrue("output: $output", output.contains("from tb_b"))
        assertFalse("output: $output", output.contains("from tb_a"))
    }

    private fun assertSingleFileMode(configuration: RtlumeIverilogRunConfiguration, file: Path) {
        assertTrue("single-file mode must not carry a filelist: ${configuration.filelistPath}", configuration.filelistPath.isBlank())
        assertEquals(listOf(file.toString()), configuration.sourceFiles)
    }

    /**
     * Writes the fixture to real disk (iverilog needs a real path), runs [beforeOpen]
     * on it, then opens it in the editor.
     */
    private fun openTwoModuleFile(beforeOpen: (Path) -> Unit = {}): Path {
        val dir = Files.createTempDirectory("rtlume-real-marker-test").toRealPath()
        tempDir = dir
        VfsRootAccess.allowRootAccess(testRootDisposable, dir.toString())
        val file = dir.resolve("two.sv")
        Files.writeString(
            file,
            """
            module tb_a;
                initial begin
                    ${'$'}display("from tb_a");
                    ${'$'}finish;
                end
            endmodule

            module tb_b;
                initial begin
                    ${'$'}display("from tb_b");
                    ${'$'}finish;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        beforeOpen(file)
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
        myFixture.configureFromExistingVirtualFile(vf)
        return file
    }

    /** The real click path: the platform's [LineMarkerActionWrapper] of the gutter whose tooltip names [module]. */
    private fun configurationFromGutter(module: String): RtlumeIverilogRunConfiguration {
        val gutter = myFixture.findAllGutters()
            .filter { it.icon == AllIcons.RunConfigurations.TestState.Run && it.tooltipText == "Run '$module'" }
            .single() as GutterIconRenderer
        val wrappers = mutableListOf<LineMarkerActionWrapper>()
        fun collect(a: AnAction) {
            if (a is LineMarkerActionWrapper) wrappers += a
            else if (a is ActionGroup) a.getChildren(null).forEach { collect(it) }
        }
        collect(gutter.popupMenuActions!!)
        assertTrue("no LineMarkerActionWrapper found", wrappers.isNotEmpty())
        val ctx = CustomizedDataContext.withSnapshot(SimpleDataContext.getProjectContext(project), wrappers.first())
        val configuration = ConfigurationContext.getFromContext(ctx, ActionPlaces.UNKNOWN).configuration!!.configuration
        assertTrue(configuration.javaClass.name, configuration is RtlumeIverilogRunConfiguration)
        // The real Run action validates the settings before running them (review F5).
        configuration.checkConfiguration()
        return configuration as RtlumeIverilogRunConfiguration
    }

    /** Runs [configuration] to completion and returns (exit code, all console text). */
    private fun runToCompletion(configuration: RtlumeIverilogRunConfiguration, timeoutSeconds: Long): Pair<Int, String> {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeIverilogRunProfileState
        val handler = state.execute(executor, environment.runner).processHandler!!
        val output = StringBuilder()
        val exitCode = AtomicInteger(Int.MIN_VALUE)
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: com.intellij.openapi.util.Key<*>) {
                    synchronized(output) { output.append(event.text) }
                }

                override fun processTerminated(event: ProcessEvent) {
                    exitCode.set(event.exitCode)
                }
            },
        )
        handler.startNotify()
        val terminated = handler.waitFor(timeoutSeconds * 1000)
        var reapNote = ""
        if (!terminated) {
            // Don't leave iverilog/vvp running past a failed test (review F1).
            handler.destroyProcess()
            if (!handler.waitFor(30_000)) reapNote = " (destroyProcess also failed to reap it within 30s)"
        }
        val snapshot = synchronized(output) { output.toString() }
        assertTrue("process did not terminate within ${timeoutSeconds}s$reapNote, output so far: $snapshot", terminated)
        return exitCode.get() to snapshot
    }
}
