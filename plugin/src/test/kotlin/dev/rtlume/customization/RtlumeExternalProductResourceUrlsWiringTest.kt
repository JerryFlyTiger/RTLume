package dev.rtlume.customization

import junit.framework.TestCase
import javax.xml.parsers.DocumentBuilderFactory

/**
 * M7f-2 SEVERE 1: static checks on the plugin.xml / rtlume-product.xml wiring that
 * [RtlumeExternalProductResourceUrlsTest] can't exercise (it only instantiates the class
 * directly, never goes through the plugin descriptor). Parses the XML files themselves rather
 * than the classpath resources so this fails loudly if the wiring is ever misspelled -- a
 * classpath `getResourceAsStream` lookup on a typo'd config-file name would just come back
 * `null` from the platform at runtime, not fail a build.
 */
class RtlumeExternalProductResourceUrlsWiringTest : TestCase() {

    private val implementationClassName = RtlumeExternalProductResourceUrls::class.java.name

    fun testPluginXmlDependsOnRtlumeProductConfigFile() {
        val doc = parse("META-INF/plugin.xml")
        val depends = doc.getElementsByTagName("depends").asElementList()
            .firstOrNull { it.getAttribute("config-file") == "rtlume-product.xml" }
            ?: error("plugin.xml has no <depends config-file=\"rtlume-product.xml\"> element")
        assertEquals("true", depends.getAttribute("optional"))
        assertEquals("com.intellij.modules.rtlume", depends.textContent.trim())
    }

    fun testRtlumeProductXmlRegistersOverrideWithCurrentClassName() {
        val doc = parse("META-INF/rtlume-product.xml")
        val service = doc.getElementsByTagName("applicationService").asElementList()
            .firstOrNull { it.getAttribute("serviceImplementation") == implementationClassName }
            ?: error(
                "rtlume-product.xml has no <applicationService> for $implementationClassName " +
                    "(class renamed without updating the XML?)",
            )
        assertEquals(
            "com.intellij.platform.ide.customization.ExternalProductResourceUrls",
            service.getAttribute("serviceInterface"),
        )
        assertEquals("true", service.getAttribute("overrides"))
    }

    private fun parse(resourcePath: String): org.w3c.dom.Document {
        val stream = javaClass.classLoader.getResourceAsStream(resourcePath)
            ?: error("resource not found on test classpath: $resourcePath")
        return stream.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
    }

    private fun org.w3c.dom.NodeList.asElementList(): List<org.w3c.dom.Element> =
        (0 until length).map { item(it) as org.w3c.dom.Element }
}
