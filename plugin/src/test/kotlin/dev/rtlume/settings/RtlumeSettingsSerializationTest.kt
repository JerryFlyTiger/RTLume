package dev.rtlume.settings

import com.intellij.util.xmlb.XmlSerializer
import org.jdom.Element
import dev.rtlume.RtlumePlatformTestCase

/** M22: the cocotb tool paths must survive the `rtlume.xml` round trip. */
class RtlumeSettingsSerializationTest : RtlumePlatformTestCase() {

    fun testMakeAndCocotbConfigPathsRoundTripThroughXml() {
        val original = RtlumeSettings.State().apply {
            makePath = "/opt/bin/make"
            cocotbConfigPath = "/opt/bin/cocotb-config"
            dotPath = "/opt/bin/dot"
        }

        val element = XmlSerializer.serialize(original)
        val restored = XmlSerializer.deserialize(element, RtlumeSettings.State::class.java)

        assertEquals("/opt/bin/make", restored.makePath)
        assertEquals("/opt/bin/cocotb-config", restored.cocotbConfigPath)
        assertEquals("/opt/bin/dot", restored.dotPath)
    }

    /** M23: the `dotPath` accessor must read and write its own state field, not a neighbour's. */
    fun testDotPathAccessorUsesItsOwnStateField() {
        val settings = RtlumeSettings()
        settings.dotPath = "/opt/bin/dot"

        assertEquals("/opt/bin/dot", settings.state.dotPath)
        assertEquals("", settings.state.yosysPath)
        settings.state.dotPath = "/other/dot"
        assertEquals("/other/dot", settings.dotPath)
    }

    fun testEmptyPathsAreTheDefault() {
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(RtlumeSettings.State()), RtlumeSettings.State::class.java)

        assertEquals("", restored.makePath)
        assertEquals("", restored.cocotbConfigPath)
        assertEquals("", restored.dotPath)
    }

    fun testOldSettingsFileWithoutTheNewKeysLoadsAsEmpty() {
        val restored = XmlSerializer.deserialize(Element("RtlumeSettings"), RtlumeSettings.State::class.java)

        assertEquals("", restored.makePath)
        assertEquals("", restored.cocotbConfigPath)
        assertEquals("", restored.dotPath)
    }
}
