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
        }

        val element = XmlSerializer.serialize(original)
        val restored = XmlSerializer.deserialize(element, RtlumeSettings.State::class.java)

        assertEquals("/opt/bin/make", restored.makePath)
        assertEquals("/opt/bin/cocotb-config", restored.cocotbConfigPath)
    }

    fun testEmptyPathsAreTheDefault() {
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(RtlumeSettings.State()), RtlumeSettings.State::class.java)

        assertEquals("", restored.makePath)
        assertEquals("", restored.cocotbConfigPath)
    }

    fun testOldSettingsFileWithoutTheNewKeysLoadsAsEmpty() {
        val restored = XmlSerializer.deserialize(Element("RtlumeSettings"), RtlumeSettings.State::class.java)

        assertEquals("", restored.makePath)
        assertEquals("", restored.cocotbConfigPath)
    }
}
