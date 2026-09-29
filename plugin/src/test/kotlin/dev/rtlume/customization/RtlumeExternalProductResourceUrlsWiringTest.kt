package dev.rtlume.customization

import dev.rtlume.ide.RtlumeExternalProductResourceUrls
import junit.framework.TestCase
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * M7f-3: static checks on the product-side wiring of [RtlumeExternalProductResourceUrls] that
 * [RtlumeExternalProductResourceUrlsTest] can't exercise (it only instantiates the class directly).
 * Reads the repo files themselves rather than classpath resources, so a misspelled include or a
 * renamed class fails loudly here instead of silently at IDE startup. Gradle runs tests with the
 * plugin project directory as the working directory, so the product module is at `../product`.
 */
class RtlumeExternalProductResourceUrlsWiringTest : TestCase() {

    private val implementationClassName = RtlumeExternalProductResourceUrls::class.java.name

    private val productDir = File("../product")

    fun testRtlumePropertiesDeprecatedIncludesCustomizationXml() {
        val text = stripKotlinComments(repoFile(productDir, "build/src/RTLumeProperties.kt").readText())
        val expected = "deprecatedInclude(\"dev.rtlume.ide\", \"META-INF/rtlume-customization.xml\")"
        assertTrue(
            "RTLumeProperties.kt does not contain $expected: packaged builds (and traverseUI) " +
                "would not load the ExternalProductResourceUrls override",
            text.contains(expected),
        )
    }

    fun testCustomizationXmlRegistersOverrideWithCurrentClassName() {
        val doc = parse(repoFile(productDir, "resources/META-INF/rtlume-customization.xml"))
        val service = doc.getElementsByTagName("applicationService").asElementList()
            .firstOrNull { it.getAttribute("serviceImplementation") == implementationClassName }
            ?: error(
                "rtlume-customization.xml has no <applicationService> for $implementationClassName " +
                    "(class renamed without updating the XML?)",
            )
        assertEquals(
            "rtlume-customization.xml: wrong serviceInterface",
            "com.intellij.platform.ide.customization.ExternalProductResourceUrls",
            service.getAttribute("serviceInterface"),
        )
        assertEquals(
            "rtlume-customization.xml: registration is not overrides=\"true\", so it would not " +
                "replace LegacyExternalProductResourceUrls",
            "true",
            service.getAttribute("overrides"),
        )
    }

    fun testRTLumePluginXmlMirrorsCustomizationInclude() {
        val doc = parse(repoFile(productDir, "resources/META-INF/RTLumePlugin.xml"))
        val include = doc.getElementsByTagName("xi:include").asElementList()
            .firstOrNull { it.getAttribute("href") == "/META-INF/rtlume-customization.xml" }
        assertNotNull(
            "RTLumePlugin.xml has no <xi:include href=\"/META-INF/rtlume-customization.xml\"/>: " +
                "dev-mode (which reads this file, not the generated descriptor) would miss the override",
            include,
        )
    }

    fun testPluginXmlDoesNotRegisterServiceOrReferenceRtlumeProductXml() {
        val text = repoFile(File("."), "src/main/resources/META-INF/plugin.xml").readText()
        assertFalse(
            "plugin.xml still references rtlume-product.xml: the override would be registered twice",
            text.contains("rtlume-product.xml"),
        )
        assertFalse(
            "plugin.xml still registers ExternalProductResourceUrls: the override would be " +
                "registered by both the plugin and the product module",
            text.contains("ExternalProductResourceUrls"),
        )
        assertFalse(
            "plugin.xml still names $implementationClassName",
            text.contains(implementationClassName),
        )
        assertFalse(
            "plugin.xml references rtlume-customization.xml: the plugin must not xi:include the product's " +
                "registration file, or the override would be registered twice",
            text.contains("rtlume-customization.xml"),
        )
    }

    // Removes `//` line comments and `/* */` block comments so a commented-out call cannot satisfy a
    // contains() check. Single left-to-right scan: string literals are matched first and kept verbatim, so
    // a `//` or `/*` inside a string (or a `/*` inside a `//` comment) cannot start a bogus comment.
    // Known limitations: raw strings `"""..."""`, nested block comments and the char literal '"' are not handled.
    private fun stripKotlinComments(text: String): String =
        Regex("\"(?:\\\\.|[^\"\\\\\\n])*\"|/\\*[\\s\\S]*?\\*/|//[^\\n]*")
            .replace(text) { m -> if (m.value.startsWith("\"")) m.value else "" }

    private fun repoFile(base: File, relative: String): File {
        val file = File(base, relative)
        check(file.isFile) { "expected repo file not found (test working dir ${File(".").absolutePath}): ${file.path}" }
        return file
    }

    private fun parse(file: File): org.w3c.dom.Document =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)

    private fun org.w3c.dom.NodeList.asElementList(): List<org.w3c.dom.Element> =
        (0 until length).map { item(it) as org.w3c.dom.Element }
}
