package dev.rtlume.lsp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspServer
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.ProjectWideLspServerDescriptor
import com.intellij.platform.lsp.api.customization.LspCallHierarchyDisabled
import com.intellij.platform.lsp.api.customization.LspCodeLensSupport
import com.intellij.platform.lsp.api.customization.LspDocumentHighlightsSupport
import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspRenameSupport
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.ChooserInterceptor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.UiInterceptors
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.run.waveform.RtlumeWaveformOpener
import dev.rtlume.run.waveform.embedded.EmbeddedLaunch
import dev.rtlume.run.waveform.embedded.EmbeddedTestSupport
import dev.rtlume.run.waveform.embedded.EmbeddedWaveformHost
import dev.rtlume.run.waveform.embedded.SurferDistLocator
import dev.rtlume.run.waveform.embedded.WcpBridge
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.eclipse.lsp4j.CodeLens
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.WorkspaceService
import java.awt.Component
import java.awt.event.MouseEvent
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.JList
import javax.swing.ListSelectionModel

/**
 * Compile-level / construction-level evidence for M0 checklist items that
 * don't require a running slang-server process (see RtlumeLspIntegrationTest
 * for the process-level checks).
 */
class RtlumeLspClientDescriptorTest : RtlumePlatformTestCase() {

    fun testSupportsSystemVerilogAndVerilogExtensions() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val vFile = myFixture.configureByText("top.v", "module top; endmodule").virtualFile
        val txtFile = myFixture.configureByText("notes.txt", "not verilog").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        assertTrue(descriptor.isSupportedFile(svFile))
        assertTrue(descriptor.isSupportedFile(vFile))
        assertFalse(descriptor.isSupportedFile(txtFile))
    }

    fun testCommandLineUsesConfiguredServerPath() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val commandLine = descriptor.createCommandLine()
        assertEquals("slang-server", commandLine.exePath)
    }

    fun testNoDarkfieldMeansNoParametersAndSlangDisplayName() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        assertTrue(descriptor.createCommandLine().parametersList.list.isEmpty())
        assertEquals("RTLume (slang-server)", descriptor.presentableName)
    }

    fun testDarkfieldCommandLineWithoutUvm() {
        val plain = RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine()
        val descriptor = RtlumeLspClientDescriptor(
            project,
            "/opt/slang-server",
            darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", null),
        )
        val commandLine = descriptor.createCommandLine()
        assertNotNull(plain.workDirectory)
        assertEquals("/opt/darkfield-lsp", commandLine.exePath)
        assertEquals(listOf("--slang-server", "/opt/slang-server"), commandLine.parametersList.list)
        assertEquals(plain.workDirectory, commandLine.workDirectory)
    }

    fun testDarkfieldCommandLineWithUvm() {
        val plain = RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine()
        val descriptor = RtlumeLspClientDescriptor(
            project,
            "/opt/slang-server",
            darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", "/opt/uvm/src"),
        )
        val commandLine = descriptor.createCommandLine()
        assertNotNull(plain.workDirectory)
        assertEquals("/opt/darkfield-lsp", commandLine.exePath)
        assertEquals(
            listOf("--slang-server", "/opt/slang-server", "--uvm-src", "/opt/uvm/src"),
            commandLine.parametersList.list,
        )
        assertEquals(plain.workDirectory, commandLine.workDirectory)
    }

    fun testDarkfieldDisplayName() {
        val descriptor = RtlumeLspClientDescriptor(
            project,
            "/opt/slang-server",
            darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", null),
        )
        assertEquals("RTLume (darkfield-lsp)", descriptor.presentableName)
    }

    /**
     * M0 checklist item 4: individual LSP features can be turned off via
     * LspCustomization. We disable formatting because verible-verilog-format
     * owns it (PLAN.md §2), not slang-server.
     */
    fun testFormattingIsDisabledInFavorOfVerible() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer: LspFormattingCustomizer = descriptor.lspCustomization.formattingCustomizer
        assertSame(LspFormattingDisabled, customizer)
    }

    /**
     * PLAN.md §4 M2 spec 3: rename is opt-in per-language by default
     * ([LspRenameSupport.shouldRunRename] only returns true for TEXT/textmate),
     * so RTLume files must explicitly opt in.
     */
    fun testShouldRunRenameIsTrueForRtlumeFilesOnly() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule")
        val vFile = myFixture.configureByText("top.v", "module top; endmodule")
        val txtFile = myFixture.configureByText("notes.txt", "not verilog")

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val renameCustomizer = descriptor.lspCustomization.renameCustomizer as LspRenameSupport
        assertTrue(renameCustomizer.shouldRunRename(svFile))
        assertTrue(renameCustomizer.shouldRunRename(vFile))
        assertFalse(renameCustomizer.shouldRunRename(txtFile))
    }

    /**
     * PLAN.md §4 M2 spec 3: only IDENTIFIER/ESCAPED_IDENTIFIER tokens are
     * renameable - keywords, macros, system tasks, comments, strings must
     * all return null. This is also the fallback range slang-server v0.3.0
     * actually uses, since it doesn't support `textDocument/prepareRename`
     * (PLAN.md §4 M2 開工前偵察).
     */
    fun testGetRenameableRangeAtOffsetOnlyAcceptsIdentifiers() {
        val svFile = myFixture.configureByText("top.sv", "module top;\n  wire foo;\nendmodule\n")
        val document = com.intellij.psi.PsiDocumentManager.getInstance(project).getDocument(svFile)!!

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val renameCustomizer = descriptor.lspCustomization.renameCustomizer as LspRenameSupport

        val identifierOffset = svFile.text.indexOf("foo") + 1
        val identifierRange = renameCustomizer.getRenameableRangeAtOffset(document, identifierOffset)
        assertEquals(com.intellij.openapi.util.TextRange(svFile.text.indexOf("foo"), svFile.text.indexOf("foo") + 3), identifierRange)

        val keywordOffset = svFile.text.indexOf("module") + 1
        assertNull(renameCustomizer.getRenameableRangeAtOffset(document, keywordOffset))
    }

    /**
     * PLAN.md §4 M2 spec 4: `.vh`/`.svh` diagnostics are dropped entirely
     * (no compilation context, all false positives - PLAN.md §4 M2 開工前偵察);
     * other RTLume files use the platform default (always ask).
     */
    fun testShouldAskServerForDiagnosticsIsFalseOnlyForHeaderFiles() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val svhFile = myFixture.configureByText("top.svh", "module top; endmodule").virtualFile
        val vhFile = myFixture.configureByText("top.vh", "module top; endmodule").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val diagnosticsCustomizer = descriptor.lspCustomization.diagnosticsCustomizer as com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
        assertTrue(diagnosticsCustomizer.shouldAskServerForDiagnostics(svFile))
        assertFalse(diagnosticsCustomizer.shouldAskServerForDiagnostics(svhFile))
        assertFalse(diagnosticsCustomizer.shouldAskServerForDiagnostics(vhFile))
    }

    /**
     * PLAN.md M13-5a: the platform default of `shouldAskServerForDocumentHighlights` is true
     * only for TEXT/textmate files, so RTLume files must opt in and others must not.
     */
    fun testShouldAskServerForDocumentHighlightsIsTrueForRtlumeFilesOnly() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule")
        val vFile = myFixture.configureByText("top.v", "module top; endmodule")
        val txtFile = myFixture.configureByText("notes.txt", "not verilog")
        val pyFile = myFixture.configureByText("script.py", "x = 1\n")

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer = descriptor.lspCustomization.documentHighlightsCustomizer as LspDocumentHighlightsSupport
        assertTrue(customizer.shouldAskServerForDocumentHighlights(svFile))
        assertTrue(customizer.shouldAskServerForDocumentHighlights(vFile))
        assertFalse(customizer.shouldAskServerForDocumentHighlights(pyFile))
        assertFalse(customizer.shouldAskServerForDocumentHighlights(txtFile))
    }

    /**
     * PLAN.md M13-6 / M17-A2 / M17-B1: the "Go to Instantiation" (`slang.activateInstance`), "show in hierarchy"
     * (`slang.showInHierarchy`) and quick pick (`slang.quickPick`) lenses are displayed; a lens without a command is not.
     */
    fun testCodeLensDisplaysGoToInstantiationShowInHierarchyAndQuickPick() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val vFile = myFixture.configureByText("top.v", "module top; endmodule").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer = descriptor.lspCustomization.codeLensCustomizer as LspCodeLensSupport
        val range = Range(Position(0, 7), Position(0, 10))
        fun lens(command: String?) = CodeLens(range, command?.let { Command("title", it) }, null)
        for (file in listOf(svFile, vFile)) {
            assertTrue(customizer.shouldAskServerForCodeLenses(file))
            assertTrue(customizer.shouldDisplayCodeLens(file, lens("slang.activateInstance")))
            assertTrue(customizer.shouldDisplayCodeLens(file, lens("slang.showInHierarchy")))
            assertTrue(customizer.shouldDisplayCodeLens(file, lens("slang.quickPick")))
            assertFalse(customizer.shouldDisplayCodeLens(file, lens(null)))
        }
    }

    private fun clickShowInHierarchy(arguments: List<Any?>?, mouseEvent: MouseEvent? = null): List<Pair<Project, String>> {
        val file = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer = descriptor.lspCustomization.codeLensCustomizer as LspCodeLensSupport
        val calls = mutableListOf<Pair<Project, String>>()
        RtlumeShowInHierarchyDispatch.handler = { p, path -> calls.add(p to path) }
        try {
            val command = Command("top (1)", "slang.showInHierarchy")
            command.arguments = arguments
            // The click is handled in the IDE and must never reach the server: any call on this client fails the test.
            val client = Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(LspClient::class.java),
            ) { _, method, _ -> throw AssertionError("lsp client must not be used: ${method.name}") } as LspClient
            customizer.codeLensClicked(client, file, command, mouseEvent)
        } finally {
            RtlumeShowInHierarchyDispatch.resetForTest()
        }
        return calls
    }

    private fun hierArgs(vararg fields: Pair<String, JsonElement>): List<Any?> =
        listOf(JsonObject().also { o -> fields.forEach { (k, v) -> o.add(k, v) } })

    fun testShowInHierarchyClickDispatchesHierPath() {
        for (path in listOf("top", "top.u_single", "top.g[0].u")) {
            val calls = clickShowInHierarchy(
                hierArgs("hierPath" to JsonPrimitive(path), "interactionSource" to JsonPrimitive(1)),
            )
            assertEquals(listOf(project to path), calls)
        }
    }

    fun testShowInHierarchyClickWorksWithoutMouseEvent() {
        val calls = clickShowInHierarchy(hierArgs("hierPath" to JsonPrimitive("top")), mouseEvent = null)
        assertEquals(listOf(project to "top"), calls)
    }

    fun testShowInHierarchyClickWithMalformedArgumentsDoesNothing() {
        val prim = { v: String -> JsonPrimitive(v) }
        val cases: Map<String, List<Any?>?> = mapOf(
            "null arguments" to null,
            "empty arguments" to emptyList(),
            "first is a string" to listOf("top"),
            "first is null" to listOf<Any?>(null),
            "first is a JsonPrimitive" to listOf(prim("top")),
            "first is an array" to listOf(JsonArray()),
            "no hierPath" to hierArgs("interactionSource" to JsonPrimitive(1)),
            "hierPath is a number" to hierArgs("hierPath" to JsonPrimitive(3)),
            "hierPath is JSON null" to hierArgs("hierPath" to JsonNull.INSTANCE),
            "hierPath is an object" to hierArgs("hierPath" to JsonObject()),
            "hierPath is empty" to hierArgs("hierPath" to prim("")),
            // lsp4j hands the IDE a Gson JsonObject here (pinned by the real-server test), so a Map is deliberately rejected.
            "first is a java.util.Map" to listOf(mapOf("hierPath" to "top")),
            "first is JsonNull" to listOf(JsonNull.INSTANCE),
            // Only arguments[0] counts, a valid object further along must not be picked up.
            "garbage then a valid object" to listOf("garbage") + hierArgs("hierPath" to prim("top")),
        )
        for ((name, args) in cases) {
            assertEquals("$name: dispatch must not happen", emptyList<Pair<Project, String>>(), clickShowInHierarchy(args))
        }
    }

    fun testShowInHierarchyClickUsesOnlyFirstArgument() {
        val valid = hierArgs("hierPath" to JsonPrimitive("top")).single()
        val calls = clickShowInHierarchy(listOf(valid, "garbage"))
        assertEquals(listOf(project to "top"), calls)
    }

    /** An LspClient that runs each notification against a fake server and records the executeCommand calls it receives. */
    private class FakeLspClient(private val serverDescriptor: ProjectWideLspServerDescriptor) {
        val commands = mutableListOf<ExecuteCommandParams>()
        var notifications = 0

        private val workspace = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(WorkspaceService::class.java),
        ) { _, method, args ->
            if (method.name != "executeCommand") throw AssertionError("unexpected workspace call: ${method.name}")
            commands.add(args[0] as ExecuteCommandParams)
            CompletableFuture.completedFuture<Any?>(null)
        } as WorkspaceService

        private val server = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(LanguageServer::class.java),
        ) { _, method, _ ->
            if (method.name != "getWorkspaceService") throw AssertionError("unexpected server call: ${method.name}")
            workspace
        } as LanguageServer

        val client = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(LspClient::class.java),
        ) { _, method, args ->
            if (method.name != "sendNotification") throw AssertionError("unexpected lsp client call: ${method.name}")
            notifications++
            @Suppress("UNCHECKED_CAST")
            (args[0] as (LanguageServer) -> Unit)(server)
            Unit
        } as LspClient

        /** The same fake, an [LspServer] underneath (the platform's own click handler casts to it) but typed [LspClient] so our override is picked. */
        val lspServer: LspClient = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(LspServer::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getDescriptor" -> serverDescriptor
                "sendNotification" -> {
                    notifications++
                    @Suppress("UNCHECKED_CAST")
                    (args[0] as (LanguageServer) -> Unit)(server)
                    Unit
                }
                else -> throw AssertionError("unexpected lsp server call: ${method.name}")
            }
        } as LspServer
    }

    /** Records that a popup was shown, then picks list index [select] and confirms it, or cancels when null. */
    private class PickInterceptor(val select: Int?) : UiInterceptors.UiInterceptor<JBPopup>(JBPopup::class.java) {
        var shown = 0
        var labels: List<String> = emptyList()
        var list: JBList<*>? = null

        override fun doIntercept(popup: JBPopup) {
            shown++
            val found = findList(popup.content)!!
            list = found
            labels = (0 until found.model.size).map { found.model.getElementAt(it).toString() }
            if (select == null) {
                popup.cancel()
            } else {
                found.selectedIndex = select
                popup.closeOk(null)
            }
        }

        private fun findList(c: Component): JBList<*>? {
            if (c is JBList<*>) return c
            if (c is java.awt.Container) c.components.forEach { child -> findList(child)?.let { return it } }
            return null
        }
    }

    private fun item(label: String, value: JsonElement?, description: String? = null): JsonObject = JsonObject().also {
        it.add("label", JsonPrimitive(label))
        if (description != null) it.add("description", JsonPrimitive(description))
        if (value != null) it.add("value", value)
    }

    private fun interaction(path: String): JsonObject = JsonObject().also {
        it.add("hierPath", JsonPrimitive(path))
        it.add("interactionSource", JsonPrimitive(1))
    }

    private fun pickArgs(items: JsonElement?, onSelect: JsonElement? = JsonPrimitive("slang.activateInstance"), placeholder: String? = "Select"): List<Any?> =
        listOf(
            JsonObject().also {
                if (placeholder != null) it.add("placeholder", JsonPrimitive(placeholder))
                if (items != null) it.add("items", items)
                if (onSelect != null) it.add("onSelectCommand", onSelect)
                it.add("interactionSource", JsonPrimitive("codeLensSelect"))
            },
        )

    private fun jsonArrayOf(vararg e: JsonElement): JsonArray = JsonArray().also { a -> e.forEach { a.add(it) } }

    /** A server descriptor with the platform defaults, which is what the platform's own code lens click handler asks. */
    private fun serverDescriptor() = object : ProjectWideLspServerDescriptor(project, "test") {
        override fun isSupportedFile(file: VirtualFile): Boolean = false
        override fun createCommandLine(): GeneralCommandLine = GeneralCommandLine("slang-server")
    }

    /**
     * Clears the registered interceptors; the exception's message (it lists the unconsumed interceptors) when one was
     * never consumed, which is how "no popup was shown" is observed, else null.
     */
    private fun clearReportingUnconsumed(): String? = try {
        UiInterceptors.clear()
        null
    } catch (e: IllegalStateException) {
        e.message ?: e.toString()
    }

    /**
     * Clicks a quickPick lens with [interceptor] registered; returns the fake client. [case] names the scenario in
     * failure messages. [closeEditors] leaves the project without a selected editor.
     */
    private fun clickQuickPick(
        case: String,
        arguments: List<Any?>?,
        interceptor: UiInterceptors.UiInterceptor<*>,
        mouseEvent: MouseEvent? = null,
        expectShown: Boolean = true,
        closeEditors: Boolean = false,
    ): FakeLspClient {
        val file = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        if (closeEditors) {
            val manager = FileEditorManager.getInstance(project)
            manager.openFiles.forEach { manager.closeFile(it) }
            assertNull("$case: precondition", manager.selectedTextEditor)
        }
        val customizer = RtlumeLspClientDescriptor(project, "slang-server").lspCustomization.codeLensCustomizer as LspCodeLensSupport
        val fake = FakeLspClient(serverDescriptor())
        UiInterceptors.register(interceptor)
        val unconsumed: String?
        try {
            val command = Command("top.u_leaf0 (2)", "slang.quickPick")
            command.arguments = arguments
            customizer.codeLensClicked(fake.client, file, command, mouseEvent)
        } finally {
            // Also runs when the click threw, so the original exception is not replaced by a failure about the interceptor.
            unconsumed = clearReportingUnconsumed()
        }
        if (expectShown && unconsumed != null) fail("$case: the quick pick popup was not shown ($unconsumed)")
        if (!expectShown && unconsumed == null) fail("$case: a quick pick popup was shown")
        return fake
    }

    private fun twoItems(): Triple<JsonArray, JsonObject, JsonObject> {
        val v0 = interaction("top.u_leaf0")
        val v1 = interaction("top.u_leaf1")
        return Triple(jsonArrayOf(item("top.u_leaf0", v0, "(current)"), item("top.u_leaf1", v1)), v0, v1)
    }

    fun testQuickPickChoiceSendsSameValueObjectToServer() {
        val (items, _, v1) = twoItems()
        val chooser = ChooserInterceptor(listOf("top.u_leaf0", "top.u_leaf1"), "top\\.u_leaf1")
        val fake = clickQuickPick("chooser", pickArgs(items), chooser)
        assertEquals(1, fake.notifications)
        assertEquals(1, fake.commands.size)
        val sent = fake.commands.single()
        assertEquals("slang.activateInstance", sent.command)
        assertEquals(1, sent.arguments.size)
        assertSame(v1, sent.arguments[0])
    }

    fun testQuickPickPicksTheSelectedIndexAndUsesTheGivenOnSelectCommand() {
        val (items, _, v1) = twoItems()
        val interceptor = PickInterceptor(1)
        val fake = clickQuickPick("index", pickArgs(items, onSelect = JsonPrimitive("x.custom")), interceptor)
        assertEquals(listOf("top.u_leaf0", "top.u_leaf1"), interceptor.labels)
        assertEquals("x.custom", fake.commands.single().command)
        assertSame(v1, fake.commands.single().arguments.single())
    }

    fun testQuickPickDropsInvalidItems() {
        val good = interaction("a")
        val good2 = interaction("b")
        val items = jsonArrayOf(
            item("bad-null-value", JsonNull.INSTANCE),
            item("bad-no-value", null),
            item("", interaction("empty-label")),
            JsonObject().also { it.add("value", interaction("no-label")) },
            JsonObject().also { it.add("label", JsonPrimitive(3)); it.add("value", interaction("num-label")) },
            JsonPrimitive("not-an-object"),
            JsonNull.INSTANCE,
            item("a", good, description = null),
            JsonObject().also { it.add("label", JsonPrimitive("b")); it.add("description", JsonPrimitive(5)); it.add("value", good2) },
        )
        val parsed = RtlumeQuickPick.parse(Command("t", "slang.quickPick").also { it.arguments = pickArgs(items) })!!
        assertEquals(listOf("a", "b"), parsed.items.map { it.label })
        assertNull("a non-string description is dropped", parsed.items[1].description)
        val interceptor = PickInterceptor(1)
        val fake = clickQuickPick("invalid items", pickArgs(items), interceptor)
        assertEquals(listOf("a", "b"), interceptor.labels)
        assertSame(good2, fake.commands.single().arguments.single())
    }

    fun testQuickPickCancelDoesNotTouchTheClient() {
        val interceptor = PickInterceptor(null)
        val fake = clickQuickPick("cancel", pickArgs(twoItems().first), interceptor)
        assertEquals(1, interceptor.shown)
        assertEquals(0, fake.notifications)
        assertTrue(fake.commands.isEmpty())
    }

    fun testQuickPickShowsWithoutMouseEventAndWithOne() {
        val withoutMouse = PickInterceptor(null)
        clickQuickPick("without mouse", pickArgs(twoItems().first), withoutMouse, mouseEvent = null)
        assertEquals(1, withoutMouse.shown)
        val withMouse = PickInterceptor(null)
        val event = MouseEvent(javax.swing.JPanel(), MouseEvent.MOUSE_CLICKED, 0L, 0, 5, 5, 1, false)
        clickQuickPick("with mouse", pickArgs(twoItems().first), withMouse, mouseEvent = event)
        assertEquals(1, withMouse.shown)
    }

    fun testQuickPickUsesOnlyFirstArgument() {
        val (items, _, v1) = twoItems()
        val interceptor = PickInterceptor(1)
        val fake = clickQuickPick("garbage second argument", pickArgs(items) + "garbage", interceptor)
        assertEquals(1, interceptor.shown)
        assertSame(v1, fake.commands.single().arguments.single())
    }

    fun testQuickPickWithoutMouseEventAndWithoutEditorShowsNothing() {
        val interceptor = PickInterceptor(0)
        val fake = clickQuickPick("no editor", pickArgs(twoItems().first), interceptor, mouseEvent = null, expectShown = false, closeEditors = true)
        assertEquals(0, interceptor.shown)
        assertEquals(0, fake.notifications)
    }

    fun testQuickPickWithMouseEventAndWithoutEditorStillShows() {
        val (items, _, v1) = twoItems()
        val interceptor = PickInterceptor(1)
        val event = MouseEvent(javax.swing.JPanel(), MouseEvent.MOUSE_CLICKED, 0L, 0, 5, 5, 1, false)
        val fake = clickQuickPick("mouse, no editor", pickArgs(items), interceptor, mouseEvent = event, closeEditors = true)
        assertEquals(1, interceptor.shown)
        assertSame(v1, fake.commands.single().arguments.single())
    }

    /** Which show variant is used: at the click point with a mouse event, in the selected editor without one. */
    private class PointInterceptor : UiInterceptors.PersistentUiInterceptor<JBPopup>(JBPopup::class.java) {
        val points = mutableListOf<RelativePoint?>()

        override fun shouldIntercept(popup: JBPopup): Boolean = true

        override fun doIntercept(popup: JBPopup, point: RelativePoint?) {
            points.add(point)
            popup.cancel()
        }
    }

    fun testQuickPickShowsAtTheClickPointOnlyWithAMouseEvent() {
        val file = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val customizer = RtlumeLspClientDescriptor(project, "slang-server").lspCustomization.codeLensCustomizer as LspCodeLensSupport
        val interceptor = PointInterceptor()
        UiInterceptors.registerPersistent(testRootDisposable, interceptor)
        val command = Command("top.u_leaf0 (2)", "slang.quickPick")
        command.arguments = pickArgs(twoItems().first)
        val event = MouseEvent(javax.swing.JPanel(), MouseEvent.MOUSE_CLICKED, 0L, 0, 5, 5, 1, false)

        customizer.codeLensClicked(FakeLspClient(serverDescriptor()).client, file, command, event)
        customizer.codeLensClicked(FakeLspClient(serverDescriptor()).client, file, command, null)

        assertEquals(2, interceptor.points.size)
        assertNotNull("with a mouse event: shown at the click", interceptor.points[0])
        assertNull("without one: shown without a click point", interceptor.points[1])
    }

    /** The list in the popup is rendered by [RtlumeQuickPick.renderer], whatever the platform wraps around it. */
    fun testQuickPickPopupListUsesTheRenderer() {
        val interceptor = PickInterceptor(null)
        clickQuickPick("renderer", pickArgs(twoItems().first), interceptor)
        @Suppress("UNCHECKED_CAST")
        val list = interceptor.list as JBList<Any?>
        assertEquals(ListSelectionModel.SINGLE_SELECTION, list.selectionMode)
        val row = list.cellRenderer.getListCellRendererComponent(list, list.model.getElementAt(0), 0, false, false)
        val fragments = fragmentsOf(row)
        assertEquals("top.u_leaf0", fragments[0].first)
        assertNotSame(SimpleTextAttributes.GRAYED_ATTRIBUTES, fragments[0].second)
        assertEquals(" (current)", fragments[1].first)
        assertSame(SimpleTextAttributes.GRAYED_ATTRIBUTES, fragments[1].second)
    }

    /** The click handler is the platform's for the lens we don't handle: the command goes to the server as it came. */
    fun testGoToInstantiationClickGoesToTheServerWithItsArguments() {
        val file = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val customizer = RtlumeLspClientDescriptor(project, "slang-server").lspCustomization.codeLensCustomizer as LspCodeLensSupport
        val fake = FakeLspClient(serverDescriptor())
        val arguments = listOf<Any?>(interaction("top.u_leaf0"))
        val command = Command("Go to Instantiation", "slang.activateInstance")
        command.arguments = arguments

        customizer.codeLensClicked(fake.lspServer, file, command, null)

        assertEquals(1, fake.notifications)
        val sent = fake.commands.single()
        assertEquals("slang.activateInstance", sent.command)
        assertSame(arguments[0], sent.arguments.single())
    }

    fun testQuickPickMalformedArgumentsShowNothing() {
        val valid = twoItems().first
        val cases: Map<String, List<Any?>?> = mapOf(
            "null arguments" to null,
            "empty arguments" to emptyList(),
            "first is a Map" to listOf(
                mapOf(
                    "placeholder" to "Select",
                    "onSelectCommand" to "slang.activateInstance",
                    "items" to listOf(mapOf("label" to "a", "value" to mapOf("hierPath" to "p"))),
                ),
            ),
            "first is JsonNull" to listOf(JsonNull.INSTANCE),
            "first is a string" to listOf("x"),
            "first is null" to listOf<Any?>(null),
            "no onSelectCommand" to pickArgs(valid, onSelect = null),
            "empty onSelectCommand" to pickArgs(valid, onSelect = JsonPrimitive("")),
            "numeric onSelectCommand" to pickArgs(valid, onSelect = JsonPrimitive(3)),
            "JsonNull onSelectCommand" to pickArgs(valid, onSelect = JsonNull.INSTANCE),
            "no items" to pickArgs(null),
            "items is an object" to pickArgs(item("a", interaction("p"))),
            "items is JsonNull" to pickArgs(JsonNull.INSTANCE),
            "empty items" to pickArgs(JsonArray()),
            "all items invalid" to pickArgs(jsonArrayOf(item("x", null), JsonPrimitive("y"), item("", interaction("p")))),
            "valid object only in the second argument" to listOf("garbage") + pickArgs(valid),
        )
        for ((name, args) in cases) {
            val interceptor = PickInterceptor(0)
            val fake = clickQuickPick(name, args, interceptor, expectShown = false)
            assertEquals("$name: no popup", 0, interceptor.shown)
            assertEquals("$name: no client call", 0, fake.notifications)
        }
    }

    private fun fragmentsOf(component: Component): List<Pair<String, SimpleTextAttributes>> {
        val iter = (component as SimpleColoredComponent).iterator()
        val out = mutableListOf<Pair<String, SimpleTextAttributes>>()
        while (iter.hasNext()) {
            val text = iter.next()
            out.add(text to iter.textAttributes)
        }
        return out
    }

    fun testQuickPickRendererGraysOnlyTheDescription() {
        val renderer = RtlumeQuickPick.renderer()
        val items = twoItems().first.map { RtlumeQuickPick.parse(Command("t", "slang.quickPick").also { c -> c.arguments = pickArgs(jsonArrayOf(it)) })!!.items.single() }
        val list = JList(items.toTypedArray())

        fun fragments(item: RtlumeQuickPick.Item) = fragmentsOf(renderer.getListCellRendererComponent(list, item, 0, false, false))

        val withDescription = fragments(items[0])
        assertEquals("top.u_leaf0", withDescription[0].first)
        assertNotSame(SimpleTextAttributes.GRAYED_ATTRIBUTES, withDescription[0].second)
        assertEquals(" (current)", withDescription[1].first)
        assertSame(SimpleTextAttributes.GRAYED_ATTRIBUTES, withDescription[1].second)
        assertEquals(2, withDescription.size)

        val withoutDescription = fragments(items[1])
        assertEquals(listOf("top.u_leaf1"), withoutDescription.map { it.first })
        assertTrue(withoutDescription.none { it.second === SimpleTextAttributes.GRAYED_ATTRIBUTES })
    }

    /** PLAN.md M13-6: slang-server's callHierarchy is signal driver tracing, so it is turned off. */
    fun testCallHierarchyIsDisabled() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        assertSame(LspCallHierarchyDisabled, descriptor.lspCustomization.callHierarchyCustomizer)
    }

    private fun collectNotifications(block: () -> Unit): List<Notification> {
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

    /**
     * PLAN.md §4 M2: shutdown-unexpectedly dedup lives on the descriptor
     * instance itself ([RtlumeLspClientDescriptor.lspServerListener]'s KDoc),
     * not on a project-wide reason, so repeated calls on the *same* instance
     * dedup - see [testNewDescriptorInstanceNotifiesAgainWithoutEverInitializing]
     * for the companion "different instance" case.
     */
    fun testShutdownUnexpectedlyDedupIsPerDescriptorInstance() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")

        val notifications = collectNotifications {
            descriptor.lspServerListener.serverStopped(false)
            descriptor.lspServerListener.serverStopped(false)
        }

        assertEquals("repeated calls on the same descriptor instance must dedup", 1, notifications.size)
    }

    /**
     * A *different* instance (what a restart actually creates - see
     * [RtlumeLspIntegrationProvider.fileOpened]) starts with its own,
     * untouched dedup state and notifies again - even though
     * `serverInitialized` was never called on either instance, i.e. even a
     * restart that never successfully initializes still notifies each time.
     */
    fun testNewDescriptorInstanceNotifiesAgainWithoutEverInitializing() {
        val firstAttempt = RtlumeLspClientDescriptor(project, "slang-server")
        val secondAttempt = RtlumeLspClientDescriptor(project, "slang-server")

        val notifications = collectNotifications {
            firstAttempt.lspServerListener.serverStopped(false)
            secondAttempt.lspServerListener.serverStopped(false)
        }

        assertEquals("a fresh descriptor instance must notify again", 2, notifications.size)
    }

    /** Companion of the two tests above: a *normal* stop must never notify. */
    fun testShutdownNormallyDoesNotNotify() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")

        val notifications = collectNotifications {
            descriptor.lspServerListener.serverStopped(true)
        }

        assertTrue(notifications.isEmpty())
    }

    /**
     * F9 (PLAN.md M17 D3): the wrapped client's refreshCodeLenses advances the PSI modification count first, then
     * calls the platform handler; other handler methods pass straight through. Called from a pooled thread like the
     * real LSP message thread, so the work must be queued to the EDT rather than done inline.
     */
    fun testCodeLensRefreshAdvancesModificationCountBeforeThePlatformHandler() {
        val tracker = PsiModificationTracker.getInstance(project)
        val countAtCall = mutableListOf<Long>()
        val logged = mutableListOf<MessageParams>()
        val fake = object : LspServerNotificationsHandler by unusedHandler() {
            override fun refreshCodeLenses(): CompletableFuture<Void> {
                countAtCall += tracker.modificationCount
                return CompletableFuture.completedFuture(null)
            }

            override fun logMessage(params: MessageParams) {
                logged += params
            }
        }
        val client = RtlumeLspClientDescriptor(project, "slang-server").createLsp4jClient(fake)

        val before = tracker.modificationCount
        val future = refreshFromPooledThread(client)
        assertTrue("the future must complete without waiting for the EDT work", future.isDone)
        assertTrue("the platform handler must not run before the EDT is dispatched: $countAtCall", countAtCall.isEmpty())
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals("platform handler must be called exactly once", 1, countAtCall.size)
        assertTrue("count must already have advanced when the platform handler ran (before=$before, atCall=$countAtCall)", countAtCall.single() > before)
        assertTrue(tracker.modificationCount > before)

        val message = MessageParams()
        client.logMessage(message)
        assertEquals(listOf(message), logged)
    }

    fun testCodeLensRefreshesQueuedTogetherAreCoalesced() {
        var platformCalls = 0
        val fake = object : LspServerNotificationsHandler by unusedHandler() {
            override fun refreshCodeLenses(): CompletableFuture<Void> {
                platformCalls++
                return CompletableFuture.completedFuture(null)
            }
        }
        val client = RtlumeLspClientDescriptor(project, "slang-server").createLsp4jClient(fake)

        repeat(3) { assertTrue(refreshFromPooledThread(client).isDone) }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals("three refreshes queued before the EDT ran must collapse into one", 1, platformCalls)

        // The pending flag must have been cleared, otherwise later refreshes would be swallowed.
        refreshFromPooledThread(client)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(2, platformCalls)
    }

    /** The pending flag is cleared at the start of the block, so a refresh arriving from the platform handler queues another one. */
    fun testCodeLensRefreshArrivingWhileTheBlockRunsIsNotSwallowed() {
        var platformCalls = 0
        lateinit var client: com.intellij.platform.lsp.api.Lsp4jClient
        val fake = object : LspServerNotificationsHandler by unusedHandler() {
            override fun refreshCodeLenses(): CompletableFuture<Void> {
                platformCalls++
                if (platformCalls == 1) refreshFromPooledThread(client)
                return CompletableFuture.completedFuture(null)
            }
        }
        client = RtlumeLspClientDescriptor(project, "slang-server").createLsp4jClient(fake)

        refreshFromPooledThread(client)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals("a refresh arriving while the block runs must queue a second run", 2, platformCalls)
    }

    /** Same as above, but the refresh arrives while caches are being dropped, before the platform handler runs. */
    fun testCodeLensRefreshArrivingWhileDroppingCachesIsNotSwallowed() {
        var platformCalls = 0
        var drops = 0
        lateinit var client: RtlumeLsp4jClient
        val fake = object : LspServerNotificationsHandler by unusedHandler() {
            override fun refreshCodeLenses(): CompletableFuture<Void> {
                platformCalls++
                return CompletableFuture.completedFuture(null)
            }
        }
        client = RtlumeLsp4jClient(project, fake) { if (++drops == 1) refreshFromPooledThread(client) }

        refreshFromPooledThread(client)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals("a refresh arriving during the drop must queue a second run", 2, platformCalls)
        assertEquals(2, drops)
    }

    fun testCodeLensRefreshStillReachesPlatformHandlerWhenDroppingCachesFails() {
        var platformCalls = 0
        val fake = object : LspServerNotificationsHandler by unusedHandler() {
            override fun refreshCodeLenses(): CompletableFuture<Void> {
                platformCalls++
                return CompletableFuture.completedFuture(null)
            }
        }
        val client = RtlumeLsp4jClient(project, fake) { throw IllegalStateException("drop failed") }

        val errors = mutableListOf<Throwable>()
        // The exception must still propagate (not be swallowed); it is only captured here so it does not fail the test.
        LoggedErrorProcessor.executeWith<RuntimeException>(object : LoggedErrorProcessor() {
            override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?): Set<Action> {
                // The current platform rethrows in test mode (NonBlockingFlushQueue.kt:358-361, IdeEventQueue.kt:462-465);
                // this processor is the fallback should the platform switch to LOG.error. Only our own failure is eaten.
                if (t?.message?.contains("drop failed") != true && t?.cause?.message?.contains("drop failed") != true &&
                    !message.contains("drop failed")
                ) {
                    return Action.ALL
                }
                if (t != null) errors += t
                return emptySet()
            }
        }) {
            fun dispatchCatchingDropFailure() {
                try {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                } catch (e: IllegalStateException) {
                    if (e.message?.contains("drop failed") != true) throw e
                    errors += e
                }
            }
            client.refreshCodeLenses()
            dispatchCatchingDropFailure()
            // A failed drop must not leave the pending flag stuck: a later refresh still goes through.
            client.refreshCodeLenses()
            dispatchCatchingDropFailure()
        }

        assertEquals("the platform invalidation must still happen for each refresh", 2, platformCalls)
        assertTrue("the failure must not be swallowed: $errors", errors.any { it.message?.contains("drop failed") == true || it.cause?.message?.contains("drop failed") == true })
    }

    fun testCodeLensRefreshOnDisposedProjectDoesNothing() {
        var platformCalls = 0
        val fake = object : LspServerNotificationsHandler by unusedHandler() {
            override fun refreshCodeLenses(): CompletableFuture<Void> {
                platformCalls++
                return CompletableFuture.completedFuture(null)
            }
        }
        // Any use of the project other than isDisposed (e.g. PsiManager.getInstance) fails loudly.
        val disposed = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { proxy, method, args ->
            when (method.name) {
                "isDisposed" -> true
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "disposed project"
                else -> throw AssertionError("disposed project must not be used: ${method.name}")
            }
        } as Project

        assertTrue(RtlumeLsp4jClient(disposed, fake).refreshCodeLenses().isDone)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals(0, platformCalls)
    }

    // ---- M32 C1c: embedded waveform viewer environment ----

    private val embeddedToken = "0123456789abcdef0123456789abcdef"

    private class EmbeddedFakeHost : EmbeddedWaveformHost {
        override fun isSupported(): Boolean = true
        override fun show(project: Project) {}
    }

    /**
     * Runs [body] with a fake host, a valid fake dist, a fake shim dir and a fake launch source (never the real
     * `prepareLaunch()`: that would start the app-level HTTP server). Everything is restored afterwards.
     */
    private fun withEmbeddedConditions(registerHost: Boolean = true, body: (shimDir: String) -> Unit) {
        val savedHome = RtlumeWaveformOpener.homeDir
        val savedMode = RtlumeSettings.getInstance().waveformViewerMode
        val savedOverride = SurferDistLocator.testOverride
        val savedLaunch = EmbeddedLaunch.testLaunchSource
        val savedShim = EmbeddedLaunch.testShimDirSource
        var dist: java.nio.file.Path? = null
        var shim: java.nio.file.Path? = null
        try {
            dist = Files.createTempDirectory("rtlume-c1c-dist")
            shim = Files.createTempDirectory("rtlume-c1c-shim")
            RtlumeWaveformOpener.homeDir = null
            RtlumeSettings.getInstance().waveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
            EmbeddedTestSupport.writeDist(dist)
            SurferDistLocator.testOverride = dist
            val shimPath = shim
            EmbeddedLaunch.testShimDirSource = { shimPath }
            EmbeddedLaunch.testLaunchSource = { WcpBridge.Launch("http://127.0.0.1:1/wcp/attach", embeddedToken) }
            if (registerHost) {
                ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, listOf<EmbeddedWaveformHost>(EmbeddedFakeHost()), testRootDisposable)
            } else {
                // M32 D2: the optional JCEF module registers a real host in the sandbox; "no host" must be explicit.
                ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, emptyList<EmbeddedWaveformHost>(), testRootDisposable)
            }
            body(shim.toString())
        } finally {
            try {
                EmbeddedLaunch.testLaunchSource = savedLaunch
                EmbeddedLaunch.testShimDirSource = savedShim
                SurferDistLocator.testOverride = savedOverride
                RtlumeWaveformOpener.homeDir = savedHome
                RtlumeSettings.getInstance().waveformViewerMode = savedMode
            } finally {
                try {
                    if (dist != null) EmbeddedTestSupport.deleteAndAssertGone(dist)
                } finally {
                    if (shim != null) EmbeddedTestSupport.deleteAndAssertGone(shim)
                }
            }
        }
    }

    private fun assertNoEmbeddedVariables(commandLine: GeneralCommandLine) {
        assertTrue("environment: ${commandLine.environment.keys}", commandLine.environment.isEmpty())
    }

    // D1
    fun testEmbeddedConditionsAddFourVariables() {
        val plain = RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine()
        withEmbeddedConditions { shim ->
            val commandLine = RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine()
            val env = commandLine.environment
            assertEquals("http://127.0.0.1:1/wcp/attach", env[EmbeddedLaunch.ENV_ATTACH_URL])
            assertEquals(embeddedToken, env[EmbeddedLaunch.ENV_TOKEN])
            assertEquals(shim, env[EmbeddedLaunch.ENV_SHIM_DIR])
            assertEquals(shim, env["PATH"]!!.split(File.pathSeparator).first())
            assertEquals(shim + File.pathSeparator + plain.effectiveEnvironment["PATH"], env["PATH"])
            assertEquals(plain.exePath, commandLine.exePath)
            assertEquals(plain.parametersList.list, commandLine.parametersList.list)
            assertEquals(plain.workDirectory, commandLine.workDirectory)
        }
    }

    // D2
    fun testNoHostAddsNoVariables() {
        withEmbeddedConditions(registerHost = false) {
            assertNoEmbeddedVariables(RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine())
        }
    }

    // D3
    fun testDarkfieldDescriptorAddsNoVariables() {
        withEmbeddedConditions {
            val commandLine = RtlumeLspClientDescriptor(
                project,
                "/opt/slang-server",
                darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", null),
            ).createCommandLine()
            assertNoEmbeddedVariables(commandLine)
            assertEquals("/opt/darkfield-lsp", commandLine.exePath)
            assertEquals(listOf("--slang-server", "/opt/slang-server"), commandLine.parametersList.list)
        }
    }

    // D4
    fun testExternalModeAddsNoVariables() {
        withEmbeddedConditions {
            RtlumeSettings.getInstance().waveformViewerMode = RtlumeWaveformViewerMode.EXTERNAL
            assertNoEmbeddedVariables(RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine())
        }
    }

    // D5
    fun testCustomWcpCommandInWorkspaceAddsNoVariables() {
        val root = myFixture.addFileToProject("top.sv", "module top; endmodule\n").virtualFile.parent
        WriteAction.runAndWait<RuntimeException> {
            val dir = VfsUtil.createDirectoryIfMissing(root, ".slang")
            val file = dir.findChild("server.json") ?: dir.createChildData(this, "server.json")
            file.setBinaryContent("{\n  \"wcpCommand\": \"other-viewer {}\"\n}\n".toByteArray())
        }
        withEmbeddedConditions {
            assertNoEmbeddedVariables(RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine())
        }
    }

    // D6
    fun testTokenNeverAppearsInCommandLineStrings() {
        withEmbeddedConditions {
            val commandLine = RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine()
            assertEquals("precondition: the token is in the environment", embeddedToken, commandLine.environment[EmbeddedLaunch.ENV_TOKEN])
            assertFalse(commandLine.toString().contains(embeddedToken))
            assertFalse(commandLine.commandLineString.contains(embeddedToken))
        }
    }

    private fun refreshFromPooledThread(client: com.intellij.platform.lsp.api.Lsp4jClient): CompletableFuture<Void> =
        ApplicationManager.getApplication().executeOnPooledThread<CompletableFuture<Void>> { client.refreshCodeLenses() }
            .get(10, TimeUnit.SECONDS)

    private fun unusedHandler(): LspServerNotificationsHandler =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LspServerNotificationsHandler::class.java)) { _, method, _ ->
            throw AssertionError("unexpected call to ${method.name}")
        } as LspServerNotificationsHandler
}
