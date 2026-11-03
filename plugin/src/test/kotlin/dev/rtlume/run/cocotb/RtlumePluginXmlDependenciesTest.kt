package dev.rtlume.run.cocotb

import junit.framework.TestCase
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * `:plugin:test` runs in a single core class loader, so the plugin's module dependencies are
 * never checked at runtime. A real plugin class loader only sees directly declared modules, and
 * `TestConsoleProperties` (base class of the SMTRunner properties) lives in testRunner, so both
 * must be declared. Parses the repo's plugin.xml (Gradle runs tests with the module dir as cwd).
 */
class RtlumePluginXmlDependenciesTest : TestCase() {

    fun testPluginXmlDeclaresSmRunnerAndTestRunnerModules() {
        val file = File("src/main/resources/META-INF/plugin.xml")
        assertTrue("cannot find ${file.absolutePath}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val dependencies = doc.documentElement.getElementsByTagName("dependencies")
        assertEquals("exactly one <dependencies> block", 1, dependencies.length)
        val modules = dependencies.item(0).childNodes.let { nodes ->
            (0 until nodes.length).map { nodes.item(it) }
        }.filter { it.nodeName == "module" }
            .map { it.attributes.getNamedItem("name").nodeValue }

        assertTrue("missing intellij.platform.smRunner in $modules", "intellij.platform.smRunner" in modules)
        assertTrue("missing intellij.platform.testRunner in $modules", "intellij.platform.testRunner" in modules)
    }

    /**
     * Without this optional dependency verifyPlugin fails on PyCharm (19 unresolved SMTRunner classes,
     * PLAN.md M22); it must stay optional so it never adds a load-time requirement.
     */
    fun testPluginXmlHasOptionalTestRunnerPluginDependency() {
        val file = File("src/main/resources/META-INF/plugin.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val depends = doc.documentElement.getElementsByTagName("depends").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) }
        }.filter { it.textContent.trim() == "intellij.testRunner.plugin" }

        assertEquals("exactly one <depends> on intellij.testRunner.plugin", 1, depends.size)
        // getElementsByTagName searches all descendants; the platform only reads top-level <depends>.
        assertSame("<depends> must be a direct child of <idea-plugin>", doc.documentElement, depends.single().parentNode)
        val attributes = depends.single().attributes
        assertEquals("true", attributes.getNamedItem("optional")?.nodeValue)
        val configFile = attributes.getNamedItem("config-file")?.nodeValue
        assertNotNull("optional <depends> needs a config-file", configFile)
        val config = File("src/main/resources/META-INF/$configFile")
        assertTrue("missing $configFile", config.isFile)
        // The platform parses this file whenever the IDE has the test runner plugin (IDEA and PyCharm both do).
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(config).documentElement
        assertEquals("root element of $configFile", "idea-plugin", root.nodeName)
    }
}
