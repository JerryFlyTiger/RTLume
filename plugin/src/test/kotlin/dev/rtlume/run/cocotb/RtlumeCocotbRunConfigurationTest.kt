package dev.rtlume.run.cocotb

import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.RuntimeConfigurationException
import com.intellij.execution.configurations.RuntimeConfigurationWarning
import dev.rtlume.RtlumePlatformTestCase
import org.jdom.Element
import java.nio.file.Files
import java.nio.file.Path

/** PLAN.md M22-B1b: type registration, options round trip and [RtlumeCocotbRunConfiguration.checkConfiguration]. */
class RtlumeCocotbRunConfigurationTest : RtlumePlatformTestCase() {

    private val tempDirs = mutableListOf<Path>()

    override fun tearDown() {
        var failure: Throwable? = null
        try {
            for (dir in tempDirs) {
                if (!dir.toFile().deleteRecursively() || Files.exists(dir)) {
                    failure = AssertionError("couldn't delete $dir")
                }
            }
        } finally {
            try {
                super.tearDown()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        failure?.let { throw it }
    }

    private fun newDir(withMakefile: Boolean = true): Path =
        Files.createTempDirectory("rtlume-cocotb").also {
            tempDirs.add(it)
            if (withMakefile) Files.writeString(it.resolve("Makefile"), "")
        }

    private fun newConfiguration(): RtlumeCocotbRunConfiguration =
        RtlumeCocotbRunConfiguration(project, RtlumeCocotbConfigurationType.getInstance(), "test")

    /** Returns the exception checkConfiguration throws, or null when it passes. */
    private fun outcome(c: RtlumeCocotbRunConfiguration): RuntimeConfigurationException? =
        try {
            c.checkConfiguration()
            null
        } catch (e: RuntimeConfigurationException) {
            e
        }

    private fun assertError(c: RtlumeCocotbRunConfiguration): RuntimeConfigurationException {
        val e = outcome(c)
        assertTrue("expected RuntimeConfigurationError, got $e", e is RuntimeConfigurationError)
        return e!!
    }

    fun testTypeIsRegistered() {
        val type = RtlumeCocotbConfigurationType.getInstance()
        assertEquals("RtlumeCocotbConfigurationType", type.id)
        assertEquals("cocotb", type.displayName)
        assertEquals("Run a cocotb Makefile and show the test results as a tree", type.configurationTypeDescription)
    }

    fun testTypeIsInTheRunConfigurationTypeList() {
        val ids = com.intellij.execution.configurations.ConfigurationType.CONFIGURATION_TYPE_EP.extensionList.map { it.id }
        assertTrue("RtlumeCocotbConfigurationType missing from $ids", "RtlumeCocotbConfigurationType" in ids)
    }

    fun testDefaults() {
        val c = newConfiguration()
        assertEquals("", c.workingDirectory)
        assertEquals("", c.makeTarget)
        assertEquals("", c.makeArgs)
        assertEquals("", c.testFilter)
        assertTrue(c.envs.isEmpty())
        assertTrue(c.passParentEnvs)
        val executor = com.intellij.execution.executors.DefaultRunExecutor.getRunExecutorInstance()
        val state = c.getState(executor, com.intellij.execution.runners.ExecutionEnvironmentBuilder.create(executor, c).build())
        assertTrue("state: $state", state is RtlumeCocotbRunProfileState)
    }

    fun testDefaultsSurviveXmlRoundTrip() {
        val element = Element("configuration")
        newConfiguration().writeExternal(element)
        val restored = newConfiguration()
        restored.readExternal(element)
        assertEquals("", restored.workingDirectory)
        assertTrue(restored.envs.isEmpty())
        assertTrue(restored.passParentEnvs)
    }

    fun testOptionsRoundTripThroughXmlSerialization() {
        val original = newConfiguration()
        original.workingDirectory = "/proj/tb"
        original.makeTarget = "sim"
        original.makeArgs = "SIM=icarus WAVES=1"
        original.testFilter = "^test_dff.passes$"
        original.envs = mutableMapOf("PYTHONPATH" to "/p/py", "COCOTB_LOG_LEVEL" to "DEBUG")
        original.passParentEnvs = false

        val element = Element("configuration")
        original.writeExternal(element)
        val restored = newConfiguration()
        restored.readExternal(element)

        assertEquals("/proj/tb", restored.workingDirectory)
        assertEquals("sim", restored.makeTarget)
        assertEquals("SIM=icarus WAVES=1", restored.makeArgs)
        assertEquals("^test_dff.passes$", restored.testFilter)
        assertEquals(mapOf("PYTHONPATH" to "/p/py", "COCOTB_LOG_LEVEL" to "DEBUG"), restored.envs)
        assertFalse(restored.passParentEnvs)

        // Name and value must pair up (a swapped @OptionTag would still round-trip).
        val xml = org.jdom.output.XMLOutputter().outputString(element)
        for ((tag, value) in listOf(
            "WORKING_DIRECTORY" to "/proj/tb", "MAKE_TARGET" to "sim", "MAKE_ARGS" to "SIM=icarus WAVES=1",
            "TEST_FILTER" to "^test_dff.passes$", "PASS_PARENT_ENVS" to "false",
        )) {
            assertTrue("missing $tag=$value in $xml", xml.contains("name=\"$tag\" value=\"$value\""))
        }
        assertTrue("env entry missing in $xml", xml.contains("name=\"PYTHONPATH\"") && xml.contains("value=\"/p/py\""))
    }

    fun testPassParentEnvsTrueIsRestoredAsTrue() {
        val original = newConfiguration()
        original.passParentEnvs = false
        var element = Element("configuration")
        original.writeExternal(element)
        original.passParentEnvs = true
        element = Element("configuration")
        original.writeExternal(element)
        val restored = newConfiguration()
        restored.passParentEnvs = false
        restored.readExternal(element)
        assertTrue(restored.passParentEnvs)
    }

    fun testCheckConfigurationRejectsEmptyWorkingDirectory() {
        assertError(newConfiguration())
    }

    fun testCheckConfigurationRejectsWorkingDirectoryThatIsNotADirectory() {
        val c = newConfiguration()
        val dir = newDir()
        c.workingDirectory = dir.resolve("nope").toString()
        assertError(c)
        val file = dir.resolve("afile")
        Files.writeString(file, "")
        c.workingDirectory = file.toString()
        assertError(c)
    }

    fun testCheckConfigurationAcceptsDirectoryWithMakefile() {
        for (name in listOf("Makefile", "makefile", "GNUmakefile")) {
            val dir = newDir(withMakefile = false)
            Files.writeString(dir.resolve(name), "")
            val c = newConfiguration()
            c.workingDirectory = dir.toString()
            assertNull("$name should be accepted", outcome(c))
        }
    }

    fun testCheckConfigurationOnlyWarnsWithoutMakefile() {
        val c = newConfiguration()
        c.workingDirectory = newDir(withMakefile = false).toString()
        val e = outcome(c)
        assertTrue("expected a warning, got $e", e is RuntimeConfigurationWarning)
        assertFalse(e is RuntimeConfigurationError)
    }

    fun testRelativeWorkingDirectoryResolvesAgainstProjectBase() {
        assertNotNull(project.basePath)
        val c = newConfiguration()
        c.workingDirectory = "sim/dir"
        assertEquals(Path.of(project.basePath!!).resolve("sim/dir"), c.resolvedWorkingDirectory())
        val abs = newDir()
        c.workingDirectory = abs.toString()
        assertEquals(abs, c.resolvedWorkingDirectory())
    }

    /** Pure function with a real temp base: independent of the process cwd and of the light fixture's basePath. */
    fun testResolveWorkingDirectoryUsesTheGivenBase() {
        val base = newDir(withMakefile = false)
        assertTrue(base.isAbsolute)
        assertFalse(base == Path.of("").toAbsolutePath())
        val resolved = RtlumeCocotbRunConfiguration.resolveWorkingDirectory("sub", base.toString())
        assertEquals(base.resolve("sub"), resolved)
        assertTrue(resolved.isAbsolute)
        val abs = newDir()
        assertEquals(abs, RtlumeCocotbRunConfiguration.resolveWorkingDirectory(abs.toString(), base.toString()))
    }

    /** Without a project base path (default project) the base is `.`: the result stays relative, i.e. the process cwd. */
    fun testResolveWorkingDirectoryWithoutBasePathIsRelativeToDot() {
        val resolved = RtlumeCocotbRunConfiguration.resolveWorkingDirectory("sub", null)
        assertEquals(Path.of(".").resolve("sub"), resolved)
        assertFalse(resolved.isAbsolute)
    }

    /**
     * Negative end to end: a name that is a directory under the process cwd but not under the project base must be
     * an error. Reading it against the cwd would give a directory (warning or null), so this fails if
     * checkConfiguration or resolvedWorkingDirectory stops using the project base.
     */
    fun testCheckConfigurationResolvesRelativePathAgainstProjectBaseNotCwd() {
        val base = project.basePath
        assertNotNull(base)
        val cwd = Path.of("").toAbsolutePath()
        val name = Files.list(cwd).use { s ->
            s.filter { Files.isDirectory(it) }.map { it.fileName.toString() }.sorted().findFirst().orElse(null)
        }
        assertNotNull("process cwd $cwd has no subdirectory to probe with", name)
        // premises: a directory from the cwd, but not one under the project base
        assertTrue(Files.isDirectory(Path.of(name!!)))
        assertFalse("fixture base already has $name", Files.isDirectory(Path.of(base!!).resolve(name)))
        val c = newConfiguration()
        c.workingDirectory = name
        assertError(c)
    }

    fun testDirectoryNamedMakefileDoesNotCount() {
        val dir = newDir(withMakefile = false)
        Files.createDirectory(dir.resolve("Makefile"))
        val c = newConfiguration()
        c.workingDirectory = dir.toString()
        val e = outcome(c)
        assertTrue("expected a warning, got $e", e is RuntimeConfigurationWarning)
        assertFalse(e is RuntimeConfigurationError)
    }

    fun testCheckConfigurationRejectsMakeTargetWithWhitespace() {
        val c = newConfiguration()
        c.workingDirectory = newDir().toString()
        c.makeTarget = "sim all"
        assertError(c)
        c.makeTarget = "sim\tall"
        assertError(c)
        c.makeTarget = "sim"
        assertNull(outcome(c))
    }

    fun testCheckConfigurationRejectsUnsafeTestFilterAndExplainsWhy() {
        val c = newConfiguration()
        c.workingDirectory = newDir().toString()
        for (f in listOf("(a)", "a|b", "it's", "a b", "a\$b")) {
            c.testFilter = f
            val e = assertError(c)
            assertTrue("message should name Makefile.inc: ${e.message}", e.message!!.contains("Makefile.inc"))
        }
        c.testFilter = "^test_dff.passes$"
        assertNull(outcome(c))
        c.testFilter = ""
        assertNull(outcome(c))
    }

    fun testErrorsWinOverTheMissingMakefileWarning() {
        val c = newConfiguration()
        c.workingDirectory = newDir(withMakefile = false).toString()
        c.testFilter = "a|b"
        assertError(c)
    }
}
