package dev.rtlume.project.generator

import com.google.gson.Gson
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.Disposer
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.lsp.RtlumeHeavyLspTestCase
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeFilelistGenerator
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.filelist.FilelistParser
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import org.eclipse.lsp4j.ExecuteCommandParams

/**
 * PLAN.md §4 M18 C: shared plumbing for the real-tool chain tests (real bender / fusesoc -> [GenerateTask] -> `.f` ->
 * real slang-server). Not a test class itself (abstract).
 *
 * The tool project lives in `proj dir/` under the fixture project root, and its include directory is `inc dir/`,
 * so the generated `.f` must quote paths that contain a space and the real slang must read them back.
 *
 * Requires the tool on PATH; fails (does not skip) if it is missing, same rule as RtlumeRealVerilatorLintTest.
 */
abstract class RtlumeRealGenerateTestBase(private val tool: RtlumeFilelistGenerator) : RtlumeHeavyLspTestCase() {

    private var savedBenderPath = ""
    private var savedFusesocPath = ""
    protected lateinit var executable: String
    protected lateinit var projDir: Path

    private val toolName get() = if (tool == RtlumeFilelistGenerator.BENDER) "bender" else "fusesoc"

    override fun setUp() {
        super.setUp()
        // Everything tearDown restores is saved before the not-found fail() below.
        savedBenderPath = RtlumeSettings.getInstance().benderPath
        savedFusesocPath = RtlumeSettings.getInstance().fusesocPath
        RtlumeSettings.getInstance().benderPath = ""
        RtlumeSettings.getInstance().fusesocPath = ""
        val resolution = if (tool == RtlumeFilelistGenerator.BENDER) {
            RtlumeBenderPathResolver.resolve("")
        } else {
            RtlumeFusesocPathResolver.resolve("")
        }
        if (resolution !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("$toolName not found on PATH; this test must fail, not skip.")
        }
        executable = (resolution as RtlumeExecutablePathResolver.Resolution.Found).path
        // PLAN.md M9: absorb the first-exec delay outside the runner's timeout.
        RtlumeExecutableWarmup.warmUp(executable)
    }

    override fun tearDown() {
        var first: Throwable? = null
        fun step(block: () -> Unit) {
            try { block() } catch (t: Throwable) { if (first == null) first = t }
        }
        step { RtlumeSettings.getInstance().benderPath = savedBenderPath }
        step { RtlumeSettings.getInstance().fusesocPath = savedFusesocPath }
        step { RtlumeGenerateBuildFileState.getInstance(project).running.set(false) }
        step { File(RtlumeFilelistGenerationRunner.fusesocWorkRoot(project).toString()).deleteRecursively() }
        step { super.tearDown() }
        first?.let { throw it }
    }

    /** Writes the shared sv fixture under `proj dir/`, starts the server on `top.sv`. [markerDefine] is the name `top.sv` tests. */
    protected fun startWithFixture(markerDefine: String = "RTLUME_GEN") {
        myFixture.addFileToProject("proj dir/inc dir/defs.svh", "`define LEAF_MOD leaf\n")
        myFixture.addFileToProject("proj dir/rtl/leaf.sv", "module leaf; endmodule\n")
        val top = myFixture.addFileToProject(
            "proj dir/rtl/top.sv",
            "`include \"defs.svh\"\nmodule top;\n`ifdef $markerDefine\n  `LEAF_MOD u_leaf();\n`endif\nendmodule\n",
        )
        myFixture.addFileToProject("proj dir/rtl/e.vhd", "-- vhdl, must be filtered out\n")
        projDir = File(top.virtualFile.parent.parent.path).toPath()
        myFixture.configureFromExistingVirtualFile(top.virtualFile)
        openFileAndWaitForLspClient(top.virtualFile)
    }

    protected fun projectRootDir(): File = File(projDir.parent.toString())

    protected fun builtFile(name: String) = File(projectRootDir(), ".slang/local/builds/$name")

    internal fun newTask(targets: List<String>, core: String, target: String) =
        GenerateTask(project, tool, executable, projDir, targets, core, target)

    internal fun runTask(t: GenerateTask) {
        try {
            t.run(EmptyProgressIndicator())
            t.onSuccess()
        } finally {
            t.onFinished()
        }
    }

    protected fun collectNotifications(block: () -> Unit): List<Notification> {
        val notifications = CopyOnWriteArrayList<Notification>()
        val disposable = Disposer.newDisposable()
        try {
            project.messageBus.connect(disposable).subscribe(
                Notifications.TOPIC,
                object : Notifications {
                    override fun notify(notification: Notification) {
                        notifications.add(notification)
                    }
                },
            )
            block()
        } finally {
            Disposer.dispose(disposable)
        }
        return notifications
    }

    private fun getScopesJson(): String? {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).firstOrNull() ?: return null
        return try {
            Gson().toJson(
                client.sendRequestSync(10_000) { languageServer ->
                    languageServer.workspaceService.executeCommand(ExecuteCommandParams("slang.getScopes", listOf("")))
                },
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Before the tool runs, the server (client ready) must not already know `u_leaf`; else the later wait proves nothing. */
    protected fun assertServerHasNoLeafYet() {
        val json = getScopesJson()
        assertNotNull("slang.getScopes returned nothing from the ready client", json)
        assertFalse("u_leaf present before the generate task ran: $json", json!!.contains("\"instName\":\"u_leaf\""))
    }

    /** C4 (c): `u_leaf` exists only if the define, the header (incdir) and `leaf.sv` all reached the real slang. */
    protected fun assertServerElaboratesLeaf() {
        var json: String? = null
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "expected slang.getScopes to contain instName u_leaf within 30s",
                {
                    json = getScopesJson()
                    json?.contains("\"instName\":\"u_leaf\"") == true
                },
                30,
            )
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; last scopes: $json", e)
        }
    }

    /** C4 (a)+(b): the written `.f` read back, and the project settings. */
    protected fun assertSuccessArtifacts(fileName: String, expectedDefine: String) {
        val f = builtFile(fileName)
        assertTrue("build file missing: ${f.path}", f.isFile)
        val parsed: Filelist = FilelistParser(projectRootDir().toPath(), System.getenv()) { p ->
            if (Files.exists(p)) Files.readString(p) else null
        }.parse(f.toPath())
        assertEmpty(parsed.diagnostics)
        val incdirs = parsed.incdirs.map { File(it).toPath().toRealPath() }
        assertEquals("incdirs ${parsed.incdirs} in:\n${f.readText()}", listOf(projDir.resolve("inc dir").toRealPath()), incdirs)
        assertEquals("defines ${parsed.defines}", "1", parsed.defines[expectedDefine])
        val names = parsed.files.map { File(it).name }
        assertTrue("files ${parsed.files}", names.contains("top.sv") && names.contains("leaf.sv"))
        assertTrue("files ${parsed.files}", names.none { it.endsWith(".vhd") })
        val settings = RtlumeProjectSettings.getInstance(project)
        assertEquals(".slang/local/builds/$fileName", settings.buildFile)
        assertEquals(RtlumeCompilationSource.BUILD_FILE, settings.compilationSource)
    }

    /**
     * C5: a real tool failure (non-zero exit), notifies, carries the real stderr keyword and the culprit we built
     * ([culprit], e.g. the missing file or target name), and changes nothing.
     */
    internal fun assertToolFailure(
        t: GenerateTask, fileName: String, stderrKeyword: String, culprit: String, notifications: List<Notification>,
    ) {
        val r = t.result
        assertTrue(r.toString(), r is GenerateResult.Ended && r.outcome is RtlumeGenerationOutcome.Failed)
        val failed = (r as GenerateResult.Ended).outcome as RtlumeGenerationOutcome.Failed
        assertTrue("expected 'exited with code' in message: ${failed.message}", failed.message.contains("exited with code"))
        val n = notifications.single()
        assertEquals(com.intellij.notification.NotificationType.WARNING, n.type)
        assertTrue("expected '$stderrKeyword' in: ${n.content}", n.content.contains(com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(stderrKeyword)))
        val escapedCulprit = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(culprit)
        assertTrue("expected '$culprit' in: ${n.content}", n.content.contains(escapedCulprit))
        assertFalse(builtFile(fileName).exists())
    }
}
