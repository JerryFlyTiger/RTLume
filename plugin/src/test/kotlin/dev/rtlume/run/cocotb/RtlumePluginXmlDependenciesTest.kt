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

    /**
     * A non-optional jcef dependency would stop RTLume loading on OS/CPU combinations without the jcef plugin
     * (PLAN.md M32 D2); verifyPlugin does not catch it because both target IDEs bundle jcef.
     */
    fun testPluginXmlHasOptionalJcefModuleDependency() {
        val file = File("src/main/resources/META-INF/plugin.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val depends = doc.documentElement.getElementsByTagName("depends").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) }
        }.filter { it.textContent.trim() == "com.intellij.modules.jcef" }

        assertEquals("exactly one <depends> on com.intellij.modules.jcef", 1, depends.size)
        assertSame("<depends> must be a direct child of <idea-plugin>", doc.documentElement, depends.single().parentNode)
        val attributes = depends.single().attributes
        assertEquals("true", attributes.getNamedItem("optional")?.nodeValue)
        assertEquals("rtlume-jcef.xml", attributes.getNamedItem("config-file")?.nodeValue)
        assertTrue("missing rtlume-jcef.xml", File("src/main/resources/META-INF/rtlume-jcef.xml").isFile)
    }

    /** A `<dependencies>` entry naming jcef would make it a required dependency (K9); no such block passes. */
    fun testPluginXmlDependenciesBlockNamesNoJcef() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/resources/META-INF/plugin.xml"))
        val blocks = doc.documentElement.getElementsByTagName("dependencies")
        for (i in 0 until blocks.length) {
            val all = (blocks.item(i) as org.w3c.dom.Element).getElementsByTagName("*")
            for (j in 0 until all.length) {
                val attrs = all.item(j).attributes
                for (k in 0 until attrs.length) {
                    val a = attrs.item(k)
                    assertFalse(
                        "<dependencies> must not name jcef: ${all.item(j).nodeName} ${a.nodeName}=${a.nodeValue}",
                        a.nodeValue.contains("jcef", ignoreCase = true),
                    )
                }
            }
        }
    }

    fun testJcefClassesAreOnlyReferencedFromTheOptionalXml() {
        val core = File("src/main/resources/META-INF/plugin.xml").readText()
        assertFalse("core plugin.xml must not mention embedded.jcef", core.contains("embedded.jcef"))
        val optional = File("src/main/resources/META-INF/rtlume-jcef.xml").readText()
        assertTrue(optional.contains("embedded.jcef.RtlumeWaveformToolWindowFactory"))
        assertTrue(optional.contains("embedded.jcef.RtlumeJcefWaveformHost"))
    }
}
