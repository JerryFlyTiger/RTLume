package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.ExtensionTestUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.run.waveform.RtlumeWaveformOpener
import dev.rtlume.run.waveform.RtlumeWcpCommandResolver
import dev.rtlume.run.waveform.embedded.EmbeddedEligibility.Verdict
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import java.nio.file.Files
import java.nio.file.Path

/** M32 C1b: [EmbeddedEligibility.evaluate] against the real inputs (settings, dist locator, three config layers). */
class EmbeddedEligibilityPlatformTest : RtlumePlatformTestCase() {

    private class FakeHost : EmbeddedWaveformHost {
        override fun isSupported(): Boolean = true
        override fun show(project: Project) {}
    }

    private var savedHomeDir: String? = null
    private var savedMode: RtlumeWaveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
    private var savedTestOverride: Path? = null
    private var snapshotTaken = false
    private var distDir: Path? = null
    private var homeTmp: Path? = null

    override fun setUp() {
        super.setUp()
        savedHomeDir = RtlumeWaveformOpener.homeDir
        savedMode = RtlumeSettings.getInstance().waveformViewerMode
        savedTestOverride = SurferDistLocator.testOverride
        snapshotTaken = true
        // Never let this machine's real ~/.slang/server.json leak into a test.
        RtlumeWaveformOpener.homeDir = null
        RtlumeSettings.getInstance().waveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
        SurferDistLocator.testOverride = null
    }

    override fun tearDown() {
        // Read before super.tearDown(): UsefulTestCase nulls the fields there.
        val taken = snapshotTaken
        val dist = distDir
        val home = homeTmp
        val homeDirSaved = savedHomeDir
        val mode = savedMode
        val override = savedTestOverride
        // Each resource has its own try/finally so one failure cannot skip the rest; super.tearDown() always runs.
        try {
            try {
                if (taken) SurferDistLocator.testOverride = override
            } finally {
                try {
                    if (taken) RtlumeWaveformOpener.homeDir = homeDirSaved
                } finally {
                    try {
                        if (taken) RtlumeSettings.getInstance().waveformViewerMode = mode
                    } finally {
                        try {
                            if (dist != null) EmbeddedTestSupport.deleteAndAssertGone(dist)
                        } finally {
                            if (home != null) EmbeddedTestSupport.deleteAndAssertGone(home)
                        }
                    }
                }
            }
        } finally {
            super.tearDown()
        }
    }

    private fun registerFakeHost() {
        ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, listOf<EmbeddedWaveformHost>(FakeHost()), testRootDisposable)
    }

    private fun useValidDist() {
        val dir = Files.createTempDirectory("rtlume-c1b-dist")
        distDir = dir
        EmbeddedTestSupport.writeDist(dir)
        SurferDistLocator.testOverride = dir
    }

    private fun projectRootDir(): VirtualFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n").virtualFile.parent

    private fun writeWorkspaceConf(text: String) {
        val root = projectRootDir()
        WriteAction.runAndWait<RuntimeException> {
            val dir = VfsUtil.createDirectoryIfMissing(root, ".slang")
            val file = dir.findChild("server.json") ?: dir.createChildData(this, "server.json")
            file.setBinaryContent(text.toByteArray())
        }
    }

    // P1
    fun testNoHostRegistered() {
        ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, emptyList<EmbeddedWaveformHost>(), testRootDisposable)
        useValidDist()
        assertEquals(Verdict.NO_HOST, EmbeddedEligibility.evaluate(project, darkfield = false))
    }

    // P2
    fun testEligibleWithHostDistAndNoConfig() {
        registerFakeHost()
        useValidDist()
        assertNull("precondition: no workspace .slang/server.json", projectRootDir().findChild(".slang")?.findChild("server.json"))
        assertEquals(Verdict.ELIGIBLE, EmbeddedEligibility.evaluate(project, darkfield = false))
    }

    // P7: the user-level (home) layer is read too.
    fun testUserHomeWcpCommandIsCustom() {
        registerFakeHost()
        useValidDist()
        val home = Files.createTempDirectory("rtlume-c1b-home")
        homeTmp = home
        Files.createDirectories(home.resolve(".slang"))
        Files.writeString(home.resolve(".slang").resolve("server.json"), "{\n  \"wcpCommand\": \"user-viewer {}\"\n}\n")
        RtlumeWaveformOpener.homeDir = home.toString()
        assertEquals(Verdict.CUSTOM_WCP_COMMAND, EmbeddedEligibility.evaluate(project, darkfield = false))
    }

    // P3
    fun testWorkspaceWcpCommandIsCustom() {
        registerFakeHost()
        useValidDist()
        writeWorkspaceConf("{\n  \"wcpCommand\": \"other-viewer {}\"\n}\n")
        assertEquals(Verdict.CUSTOM_WCP_COMMAND, EmbeddedEligibility.evaluate(project, darkfield = false))
    }

    // P4
    fun testBrokenWorkspaceJsonIsUnreadable() {
        registerFakeHost()
        useValidDist()
        writeWorkspaceConf("{ not json,\n")
        assertEquals(Verdict.UNREADABLE_CONFIG, EmbeddedEligibility.evaluate(project, darkfield = false))
    }

    // P5
    fun testDarkfieldBlocks() {
        registerFakeHost()
        useValidDist()
        assertEquals(Verdict.DARKFIELD, EmbeddedEligibility.evaluate(project, darkfield = true))
    }

    // P6
    fun testExternalModeBlocks() {
        registerFakeHost()
        useValidDist()
        RtlumeSettings.getInstance().waveformViewerMode = RtlumeWaveformViewerMode.EXTERNAL
        assertEquals(Verdict.MODE_EXTERNAL, EmbeddedEligibility.evaluate(project, darkfield = false))
    }

    // F9: the overload that takes an already-resolved Resolution uses exactly what it is given.
    fun testEvaluateWithGivenResolution() {
        registerFakeHost()
        useValidDist()
        val default = RtlumeWcpCommandResolver.Resolution(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, null)
        assertEquals(Verdict.ELIGIBLE, EmbeddedEligibility.evaluate(darkfield = false, default))
        assertEquals(
            Verdict.CUSTOM_WCP_COMMAND,
            EmbeddedEligibility.evaluate(darkfield = false, RtlumeWcpCommandResolver.Resolution("other-viewer {}", null)),
        )
        assertEquals(
            Verdict.UNREADABLE_CONFIG,
            EmbeddedEligibility.evaluate(
                darkfield = false,
                RtlumeWcpCommandResolver.Resolution(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, ".slang/server.json"),
            ),
        )
    }

    /** Extra: no dist means NO_DIST even with a host (testOverride is null and the system property is unset in unit tests). */
    fun testNoDistWithHost() {
        registerFakeHost()
        assertNull("precondition: no dist is locatable in this environment", SurferDistLocator.current())
        assertEquals(Verdict.NO_DIST, EmbeddedEligibility.evaluate(project, darkfield = false))
    }
}
