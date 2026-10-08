package dev.rtlume.run.iverilog

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import java.nio.file.Files
import java.nio.file.Path

/** PLAN.md §4 M13-3 spec 3/4: the producer's module path. */
class RtlumeIverilogRunConfigurationProducerModuleTest : RtlumePlatformTestCase() {

    private var tempDir: Path? = null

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

    private fun nameLeaf(file: PsiFile, name: String): PsiElement {
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null) {
            if (leaf.text == name && PsiTreeUtil.prevLeaf(leaf)?.let { it.text == " " } == true) return leaf
            leaf = PsiTreeUtil.nextLeaf(leaf)
        }
        error("no name token $name")
    }

    private fun configure(element: PsiElement): RtlumeIverilogRunConfiguration {
        val from = RtlumeIverilogRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(element))
        assertNotNull(from)
        return from!!.configuration as RtlumeIverilogRunConfiguration
    }

    private fun claims(configuration: RtlumeIverilogRunConfiguration, element: PsiElement): Boolean =
        RtlumeIverilogRunConfigurationProducer().isConfigurationFromContext(configuration, ConfigurationContext(element))

    private fun buildFile(listing: String): Path {
        val dir = Files.createTempDirectory("rtlume-m13-3").toRealPath()
        tempDir = dir
        val f = dir.resolve("build.f")
        Files.writeString(f, listing)
        return f
    }

    private fun useBuildFile(path: Path, source: RtlumeCompilationSource = RtlumeCompilationSource.BUILD_FILE) {
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.buildFile = path.toString()
        settings.compilationSource = source
    }

    fun testSingleFileModeSetsTopModule() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val leaf = nameLeaf(file, "tb")
        val configuration = configure(leaf)
        assertEquals("tb", configuration.topModule)
        assertEquals("tb", configuration.name)
        assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        assertEquals("", configuration.filelistPath)
        assertTrue(claims(configuration, leaf))
    }

    fun testBuildFileContainingSourceUsesFilelistMode() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val f = buildFile("${file.virtualFile.path}\n")
        useBuildFile(f)
        val leaf = nameLeaf(file, "tb")
        val configuration = configure(leaf)
        assertEquals(f.toString(), configuration.filelistPath)
        assertEquals(f.parent.toString(), configuration.workingDirectory)
        assertTrue(configuration.sourceFiles.isEmpty())
        assertEquals("tb", configuration.topModule)
        assertTrue(claims(configuration, leaf))
    }

    fun testBuildFileNotContainingSourceFallsBackToSingleFile() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        useBuildFile(buildFile("/somewhere/else.sv\n"))
        val configuration = configure(nameLeaf(file, "tb"))
        assertEquals("", configuration.filelistPath)
        assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        assertEquals("tb", configuration.topModule)
    }

    fun testNonBuildFileSourcesFallBackToSingleFile() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val f = buildFile("${file.virtualFile.path}\n")
        for (source in listOf(RtlumeCompilationSource.TOP_FILE, RtlumeCompilationSource.NONE)) {
            useBuildFile(f, source)
            val configuration = configure(nameLeaf(file, "tb"))
            assertEquals("", configuration.filelistPath)
            assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        }
    }

    fun testMissingOrBrokenBuildFileFallsBackToSingleFile() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        useBuildFile(Path.of("/nonexistent-dir-rtlume/build.f"))
        assertEquals("", configure(nameLeaf(file, "tb")).filelistPath)
        useBuildFile(buildFile("-f /nonexistent-dir-rtlume/inner.f\n${file.virtualFile.path}\n"))
        assertEquals("", configure(nameLeaf(file, "tb")).filelistPath)
    }

    fun testSingleFileBranchDoesNotClaimFilelistConfiguration() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val configuration = configure(nameLeaf(file, "tb"))
        configuration.filelistPath = "/somewhere/build.f"
        configuration.sourceFiles = mutableListOf(file.virtualFile.path)
        configuration.topModule = "tb"
        assertFalse(claims(configuration, nameLeaf(file, "tb")))
    }

    fun testTwoModulesDoNotClaimEachOther() {
        val file = myFixture.addFileToProject("tb.sv", "module tb1;\nendmodule\nmodule tb2;\nendmodule\n")
        val leaf1 = nameLeaf(file, "tb1")
        val leaf2 = nameLeaf(file, "tb2")
        val c1 = configure(leaf1)
        val c2 = configure(leaf2)
        assertEquals("tb1", c1.topModule)
        assertEquals("tb2", c2.topModule)
        assertTrue(claims(c1, leaf1))
        assertTrue(claims(c2, leaf2))
        assertFalse(claims(c1, leaf2))
        assertFalse(claims(c2, leaf1))
    }

    fun testFileLevelContextKeepsOldBehaviourAndIgnoresModuleConfigs() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val moduleConfig = configure(nameLeaf(file, "tb"))
        val fileContext = ConfigurationContext(file)
        val fileConfig = RtlumeIverilogRunConfigurationProducer().createConfigurationFromContext(fileContext)!!
            .configuration as RtlumeIverilogRunConfiguration
        assertEquals("", fileConfig.topModule)
        assertEquals("tb.sv", fileConfig.name)
        assertFalse(RtlumeIverilogRunConfigurationProducer().isConfigurationFromContext(moduleConfig, fileContext))
        assertTrue(RtlumeIverilogRunConfigurationProducer().isConfigurationFromContext(fileConfig, fileContext))
    }

    fun testModuleContextDoesNotClaimFileLevelConfig() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val fileConfig = RtlumeIverilogRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(file))!!
            .configuration as RtlumeIverilogRunConfiguration
        assertFalse(claims(fileConfig, nameLeaf(file, "tb")))
    }

    fun testNonNameLeafUsesFileLevelBehaviour() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val moduleKeyword = PsiTreeUtil.firstChild(file)
        val configuration = configure(moduleKeyword)
        assertEquals("", configuration.topModule)
        assertEquals("tb.sv", configuration.name)
    }

    fun testModuleWithPortsIsFileLevel() {
        val file = myFixture.addFileToProject("dut.sv", "module dut(input a);\nendmodule\n")
        val configuration = configure(nameLeaf(file, "dut"))
        assertEquals("", configuration.topModule)
    }

    fun testBuildFileSwitchDoesNotClaimOldFilelistConfig() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val a = buildFile("${file.virtualFile.path}\n")
        val leaf = nameLeaf(file, "tb")
        useBuildFile(a)
        val configuration = configure(leaf)
        assertEquals(a.toString(), configuration.filelistPath)
        val dirB = Files.createTempDirectory("rtlume-m13-3b").toRealPath()
        try {
            val b = dirB.resolve("build.f")
            Files.writeString(b, "${file.virtualFile.path}\n")
            useBuildFile(b)
            assertFalse(claims(configuration, leaf))
            assertEquals(b.toString(), configure(leaf).filelistPath)
        } finally {
            dirB.toFile().deleteRecursively()
        }
    }

    fun testSingleFileConfigIsNotClaimedAcrossFiles() {
        val file1 = myFixture.addFileToProject("a/tb.sv", "module tb;\nendmodule\n")
        val file2 = myFixture.addFileToProject("b/tb.sv", "module tb;\nendmodule\n")
        val leaf1 = nameLeaf(file1, "tb")
        val leaf2 = nameLeaf(file2, "tb")
        val c1 = configure(leaf1)
        assertTrue(claims(c1, leaf1))
        assertFalse(claims(c1, leaf2))
    }

    fun testRelativeBuildFileResolvesAgainstProjectRoot() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val f = buildFile("${file.virtualFile.path}\n")
        val root = f.parent
        val producer = object : RtlumeIverilogRunConfigurationProducer() {
            override fun projectRootPath(project: com.intellij.openapi.project.Project): Path? = root
        }
        useBuildFile(Path.of("build.f"))
        val leaf = nameLeaf(file, "tb")
        val from = producer.createConfigurationFromContext(ConfigurationContext(leaf))!!
        val configuration = from.configuration as RtlumeIverilogRunConfiguration
        assertEquals(f.toString(), configuration.filelistPath)
        assertTrue(producer.isConfigurationFromContext(configuration, ConfigurationContext(leaf)))
    }

    /** Cancellation must propagate out of the producer, not be swallowed by the RuntimeException fallback. */
    fun testCancellationIsNotSwallowed() {
        assertCancellationPropagates(com.intellij.openapi.progress.ProcessCanceledException())
    }

    /** Plain (non-PCE) cancellation must propagate too. */
    fun testPlainCancellationExceptionIsNotSwallowed() {
        assertCancellationPropagates(java.util.concurrent.CancellationException())
    }

    private fun assertCancellationPropagates(thrown: RuntimeException) {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val producer = object : RtlumeIverilogRunConfigurationProducer() {
            override fun projectRootPath(project: com.intellij.openapi.project.Project): Path? = throw thrown
        }
        useBuildFile(Path.of("build.f"))
        val leaf = nameLeaf(file, "tb")
        // The platform may catch and log a non-PCE exception instead of rethrowing it; either way it must
        // have left the producer, which the swallowing RuntimeException fallback would not allow.
        var reachedPlatform = false
        var producerLog: Throwable? = null
        val processor = object : com.intellij.testFramework.LoggedErrorProcessor() {
            override fun processError(
                category: String,
                message: String,
                details: Array<String>,
                t: Throwable?,
            ): MutableSet<Action> {
                // Count only a log written by the platform's own catch: the first frame above the logging
                // machinery must be the platform RunConfigurationProducer, not our subclass or its helpers.
                val caller = Throwable().stackTrace.first {
                    !it.className.startsWith("com.intellij.openapi.diagnostic.") &&
                        !it.className.startsWith("com.intellij.testFramework.TestLoggerFactory") &&
                        !it.className.startsWith(javaClass.name)
                }
                if (generateSequence(t) { it.cause }.any { it === thrown }) {
                    if (caller.className == "com.intellij.execution.actions.RunConfigurationProducer") {
                        // The platform logs the very object it caught; a wrapper means the producer converted
                        // the cancellation into another exception. A PCE is always rethrown, never logged.
                        if (t === thrown && thrown !is com.intellij.openapi.progress.ProcessCanceledException) {
                            reachedPlatform = true
                        }
                    } else {
                        // Our own log-and-swallow. Do not rethrow: the platform would catch that wrapper and
                        // log it again, which would fake a platform-side log.
                        producerLog = t
                    }
                    return Action.NONE
                }
                return super.processError(category, message, details, t)
            }
        }
        com.intellij.testFramework.LoggedErrorProcessor.executeWith(processor).use {
            try {
                producer.createConfigurationFromContext(ConfigurationContext(leaf))
            } catch (expected: RuntimeException) {
                assertSame(thrown, expected)
                reachedPlatform = true
            }
        }
        assertNull(
            "${thrown.javaClass.name} was logged by the producer:\n${producerLog?.stackTraceToString()}",
            producerLog,
        )
        assertTrue("${thrown.javaClass.name} was swallowed", reachedPlatform)
    }

    fun testResolveBuildFilelist() {
        val root = Path.of("/proj/root")
        assertEquals(Path.of("/proj/root/sub/build.f"), resolveBuildFilelist(root, "sub/build.f"))
        assertEquals(Path.of("/proj/build.f"), resolveBuildFilelist(root, "../build.f"))
        assertEquals(Path.of("/abs/build.f"), resolveBuildFilelist(root, "/abs/x/../build.f"))
        assertEquals(Path.of("/abs/build.f"), resolveBuildFilelist(null, "/abs/build.f"))
    }

    fun testParseFilelistOrNullResolvesRelativeEntriesAgainstFilelistDir() {
        val dir = Files.createTempDirectory("rtlume-m13-3c").toRealPath()
        tempDir = dir
        Files.writeString(dir.resolve("tb.sv"), "module tb;\nendmodule\n")
        val f = dir.resolve("build.f")
        Files.writeString(f, "tb.sv\n")
        val parsed = parseFilelistOrNull(f)
        assertNotNull(parsed)
        assertEquals(listOf(dir.resolve("tb.sv").toString()), parsed!!.files)
    }
}
