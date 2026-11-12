package dev.rtlume.project

import com.google.gson.JsonPrimitive
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.eclipse.lsp4j.ExecuteCommandParams

/** lsp4j deserializes generic `List<Object>` command arguments as [JsonPrimitive], not raw Strings. */
private fun ExecuteCommandParams.stringArguments(): List<String> = arguments.map { (it as JsonPrimitive).asString }

/**
 * PLAN.md §4 M3a spec 6's "假 server" scenarios, on the same
 * [dev.rtlume.lsp.RtlumeFakeLspServer] seam as M2's fake-server tests.
 */
class RtlumeProjectSettingsFakeServerTest : RtlumeFakeServerLspTestCase() {

    override fun tearDown() {
        try {
            RtlumeTopFileReloadListener.resendEnabled = true
        } finally {
            super.tearDown()
        }
    }

    fun testVerilatorLintIsDisabledByDefault() {
        assertFalse(RtlumeProjectSettings.State().verilatorLintEnabled)
    }

    fun testServerInitializedSendsBuildFileCommandWithAbsolutePath() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val buildFile = File(psiFile.virtualFile.parent.path, "design.f").apply { writeText("top.sv\n") }

        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = buildFile.absolutePath

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.setBuildFile to be sent once the client initialized",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setBuildFile" } },
            15,
        )
        val request = fakeServer.executeCommandRequests.single { it.command == "slang.setBuildFile" }
        assertEquals(listOf(buildFile.absolutePath), request.stringArguments())
    }

    fun testServerInitializedSendsTopFileCommand() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")

        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.setTopLevel to be sent once the client initialized",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setTopLevel" } },
            15,
        )
        val request = fakeServer.executeCommandRequests.single { it.command == "slang.setTopLevel" }
        assertEquals(listOf(psiFile.virtualFile.path), request.stringArguments())
    }

    fun testServerInitializedWithNoneDoesNotSendAnyCommand() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(
            "NONE must not send any compilation-source command on initialize",
            fakeServer.executeCommandRequests.isEmpty(),
        )
    }

    fun testApplyChangingCompilationSourceSendsCommandWithoutRestartingClient() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val buildFile = File(psiFile.virtualFile.parent.path, "design.f").apply { writeText("top.sv\n") }
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received the first textDocument/initialize",
            { fakeServer.initializeRequests.get() >= 1 },
            10,
        )

        // Set the build file path directly (as if the user had already typed
        // it into the text field) so only the compilation-source radio
        // button needs to change - RtlumeProjectSettings itself stays NONE
        // until Apply, so the configurable (constructed below, after this)
        // sees the *old* value and can detect the change.
        RtlumeProjectSettings.getInstance(project).buildFile = buildFile.absolutePath

        val configurable = RtlumeProjectSettingsConfigurable(project)
        configurable.createComponent()
        try {
            // Simulates the user clicking "Build file (.f)" (was "None").
            configurable.selectCompilationSourceForTest(RtlumeCompilationSource.BUILD_FILE)
            configurable.apply()

            PlatformTestUtil.waitWithEventsDispatching(
                "expected slang.setBuildFile to be sent from Apply",
                { fakeServer.executeCommandRequests.any { it.command == "slang.setBuildFile" } },
                15,
            )
        } finally {
            configurable.disposeUIResources()
        }
        assertEquals("Apply must not restart the client", 1, fakeServer.initializeRequests.get())
    }

    /** 第 1 輪冷讀 item 2: Apply must compare the effective path too, not just the mode enum. */
    fun testApplySameModeDifferentPathSendsCommandWithNewPath() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val oldBuildFile = File(psiFile.virtualFile.parent.path, "old.f").apply { writeText("top.sv\n") }
        val newBuildFile = File(psiFile.virtualFile.parent.path, "new.f").apply { writeText("top.sv\n") }
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = oldBuildFile.absolutePath

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        PlatformTestUtil.waitWithEventsDispatching(
            "expected the initial slang.setBuildFile from server-initialized",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setBuildFile" } },
            15,
        )
        fakeServer.executeCommandRequests.clear()

        val configurable = RtlumeProjectSettingsConfigurable(project)
        configurable.createComponent()
        try {
            // Stays on "Build file (.f)" - only the path text changes.
            configurable.setBuildFilePathForTest(newBuildFile.absolutePath)
            configurable.apply()

            PlatformTestUtil.waitWithEventsDispatching(
                "expected slang.setBuildFile to be re-sent with the new path from Apply",
                { fakeServer.executeCommandRequests.any { it.command == "slang.setBuildFile" } },
                15,
            )
        } finally {
            configurable.disposeUIResources()
        }
        val request = fakeServer.executeCommandRequests.single { it.command == "slang.setBuildFile" }
        assertEquals(listOf(newBuildFile.absolutePath), request.stringArguments())
        assertEquals("Apply must not restart the client", 1, fakeServer.initializeRequests.get())
    }

    /** PLAN.md §4 M18 G3: the generator fields are not part of the compilation source, so Apply must not re-send anything. */
    fun testApplyChangingOnlyGeneratorFieldsSendsNoCommand() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val buildFile = File(psiFile.virtualFile.parent.path, "design.f").apply { writeText("top.sv\n") }
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        // Stored form, as Apply would compute it (project-relative inside the project root).
        RtlumeProjectSettings.getInstance(project).buildFile = RtlumeProjectPaths.toStoredPath(project, buildFile.absolutePath)

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        PlatformTestUtil.waitWithEventsDispatching(
            "expected the initial slang.setBuildFile from server-initialized",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setBuildFile" } },
            15,
        )
        // Let any further initialize-time resend settle before clearing.
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        fakeServer.executeCommandRequests.clear()

        val configurable = RtlumeProjectSettingsConfigurable(project)
        configurable.createComponent()
        try {
            configurable.setFilelistGeneratorForTest(
                RtlumeFilelistGenerator.FUSESOC,
                benderTargets = "sim rtl",
                fusesocCore = "::core:1.0",
                fusesocTarget = "synth",
            )
            configurable.apply()
            val settings = RtlumeProjectSettings.getInstance(project)
            assertEquals(RtlumeFilelistGenerator.FUSESOC, settings.filelistGenerator)
            assertEquals(listOf("sim", "rtl"), settings.benderTargets)
            assertEquals("::core:1.0", settings.fusesocCore)
            assertEquals("synth", settings.fusesocTarget)
        } finally {
            configurable.disposeUIResources()
        }

        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(
            "changing only the generator fields must not send any command, got: ${fakeServer.executeCommandRequests.map { it.command + it.arguments }}",
            fakeServer.executeCommandRequests.isEmpty(),
        )
        assertEquals("Apply must not restart the client", 1, fakeServer.initializeRequests.get())
    }

    fun testMissingCompilationSourceFileDoesNotSendAndNotifies() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val missingBuildFile = File(psiFile.virtualFile.parent.path, "does-not-exist.f").absolutePath

        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = missingBuildFile

        installFakeServer()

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

            myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
            openFileAndWaitForLspClient(psiFile.virtualFile)

            PlatformTestUtil.waitWithEventsDispatching(
                "expected a notification about the missing build file",
                { notifications.isNotEmpty() },
                15,
            )
        } finally {
            Disposer.dispose(disposable)
        }
        assertTrue(fakeServer.executeCommandRequests.isEmpty())
        assertTrue(notifications.single().content.contains(missingBuildFile))
        assertTrue(notifications.single().actions.any { it.templateText == "Open project settings" })
    }

    fun testTopFileModeResendsSetTopLevelAfterConfigChangeOrderedAfterDidChangeWatchedFiles() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path

        fakeServer.registersDidChangeWatchedFilesCapability = true
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never registered the didChangeWatchedFiles capability",
            { fakeServer.didChangeWatchedFilesCapabilityRegistered },
            15,
        )
        PlatformTestUtil.waitWithEventsDispatching(
            "expected the initial slang.setTopLevel from server-initialized",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setTopLevel" } },
            15,
        )
        fakeServer.executeCommandRequests.clear()
        fakeServer.eventLog.clear()

        WriteAction.runAndWait<RuntimeException> {
            val localConfDir = VfsUtil.createDirectoryIfMissing(psiFile.virtualFile.parent, ".slang/local")
            val file = localConfDir.findChild("server.json") ?: localConfDir.createChildData(this, "server.json")
            file.setBinaryContent("{\n  \"flags\": \"-DFOO\"\n}\n".toByteArray())
        }

        PlatformTestUtil.waitWithEventsDispatching(
            "expected a re-sent slang.setTopLevel after the .slang/local/server.json change",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setTopLevel" } },
            15,
        )
        val didChangeIndex = fakeServer.eventLog.indexOf("didChangeWatchedFiles")
        val resendIndex = fakeServer.eventLog.indexOf("executeCommand:slang.setTopLevel")
        assertTrue(
            "expected didChangeWatchedFiles before the re-sent setTopLevel in the fake server's event log, got: ${fakeServer.eventLog}",
            didChangeIndex in 0 until resendIndex,
        )
    }

    /**
     * 第 2 輪冷讀 item 1: two `.slang/**/*.json` writes in quick succession
     * must coalesce into exactly one resend, not one per write - and that
     * resend must still land after the fake server's own
     * `didChangeWatchedFiles` forwarding for both writes.
     */
    fun testTwoRapidConfigChangesCoalesceIntoOneResend() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path

        fakeServer.registersDidChangeWatchedFilesCapability = true
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never registered the didChangeWatchedFiles capability",
            { fakeServer.didChangeWatchedFilesCapabilityRegistered },
            15,
        )
        PlatformTestUtil.waitWithEventsDispatching(
            "expected the initial slang.setTopLevel from server-initialized",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setTopLevel" } },
            15,
        )
        fakeServer.executeCommandRequests.clear()
        fakeServer.eventLog.clear()

        WriteAction.runAndWait<RuntimeException> {
            val localConfDir = VfsUtil.createDirectoryIfMissing(psiFile.virtualFile.parent, ".slang/local")
            val file = localConfDir.findChild("server.json") ?: localConfDir.createChildData(this, "server.json")
            file.setBinaryContent("{\n  \"flags\": \"-DFOO\"\n}\n".toByteArray())
        }
        WriteAction.runAndWait<RuntimeException> {
            val slangDir = VfsUtil.createDirectoryIfMissing(psiFile.virtualFile.parent, ".slang")
            val file = slangDir.findChild("server.json") ?: slangDir.createChildData(this, "server.json")
            file.setBinaryContent("{\n  \"build\": \"design.f\"\n}\n".toByteArray())
        }

        PlatformTestUtil.waitWithEventsDispatching(
            "expected a re-sent slang.setTopLevel after the two rapid .slang/**/*.json changes",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setTopLevel" } },
            15,
        )
        // Comfortably past the 500ms resend delay: if coalescing were broken
        // (one delayed task per event), a second resend would have arrived
        // by now too.
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(700)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals(
            "two rapid config changes must coalesce into exactly one resend",
            1,
            fakeServer.executeCommandRequests.count { it.command == "slang.setTopLevel" },
        )
        val lastDidChangeIndex = fakeServer.eventLog.lastIndexOf("didChangeWatchedFiles")
        val resendIndex = fakeServer.eventLog.indexOf("executeCommand:slang.setTopLevel")
        assertTrue(
            "expected the resend after both didChangeWatchedFiles in the fake server's event log, got: ${fakeServer.eventLog}",
            lastDidChangeIndex in 0 until resendIndex,
        )
    }

    fun testTopFileModeDoesNotResendWhenListenerDisabled() {
        // Companion of the test above: disabling the resend seam must leave
        // getScopes-equivalent state stale - proven precisely on the real
        // server (RtlumeRealServerTopFileBugTest); here it's just "no command
        // sent", i.e. the seam actually gates the send.
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path

        fakeServer.registersDidChangeWatchedFilesCapability = true
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never registered the didChangeWatchedFiles capability",
            { fakeServer.didChangeWatchedFilesCapabilityRegistered },
            15,
        )
        fakeServer.executeCommandRequests.clear()
        RtlumeTopFileReloadListener.resendEnabled = false

        WriteAction.runAndWait<RuntimeException> {
            val localConfDir = VfsUtil.createDirectoryIfMissing(psiFile.virtualFile.parent, ".slang/local")
            val file = localConfDir.findChild("server.json") ?: localConfDir.createChildData(this, "server.json")
            file.setBinaryContent("{\n  \"flags\": \"-DFOO\"\n}\n".toByteArray())
        }

        PlatformTestUtil.waitWithEventsDispatching(
            "expected the fake server to see the didChangeWatchedFiles even with the resend disabled",
            { fakeServer.didChangeWatchedFilesRequests.isNotEmpty() },
            15,
        )
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(
            "resend must not happen while RtlumeTopFileReloadListener.resendEnabled is false",
            fakeServer.executeCommandRequests.none { it.command == "slang.setTopLevel" },
        )
    }
}
