package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * M32 H6: `maskExtensions` in the platform tests bypasses the real registration, so nothing else
 * observes the EP declaration in plugin.xml. Parses the repo's plugin.xml (Gradle runs tests with the module dir as cwd).
 */
class EmbeddedWaveformHostPluginXmlTest : TestCase() {

    fun testEmbeddedWaveformHostExtensionPointIsDeclaredDynamic() {
        val file = File("src/main/resources/META-INF/plugin.xml")
        assertTrue("cannot find ${file.absolutePath}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val points = doc.documentElement.getElementsByTagName("extensionPoint").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) }
        }.filter { it.attributes.getNamedItem("qualifiedName")?.nodeValue == EmbeddedWaveformHost.EP_NAME.name }

        assertEquals("exactly one <extensionPoint> named ${EmbeddedWaveformHost.EP_NAME.name}", 1, points.size)
        // getElementsByTagName searches all descendants; the platform only reads <extensionPoints> directly under <idea-plugin>.
        val parent = points.single().parentNode
        assertEquals("extensionPoints", parent.nodeName)
        assertSame("<extensionPoints> must be a direct child of <idea-plugin>", doc.documentElement, parent.parentNode)
        val attributes = points.single().attributes
        assertEquals(EmbeddedWaveformHost::class.java.name, attributes.getNamedItem("interface")?.nodeValue)
        assertEquals("true", attributes.getNamedItem("dynamic")?.nodeValue)
    }
}
