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

    /** M32 S1. */
    fun testWaveformViewerModeRoundTripsThroughXml() {
        val original = RtlumeSettings.State().apply { waveformViewerMode = RtlumeWaveformViewerMode.EXTERNAL }

        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(original), RtlumeSettings.State::class.java)

        assertEquals(RtlumeWaveformViewerMode.EXTERNAL, restored.waveformViewerMode)
    }

    /** M32 S2. */
    fun testOldSettingsFileWithoutWaveformViewerModeLoadsAsEmbedded() {
        val restored = XmlSerializer.deserialize(Element("RtlumeSettings"), RtlumeSettings.State::class.java)

        assertEquals(RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE, restored.waveformViewerMode)
    }

    /**
     * M32 S3: an unrecognised enum string in the file loads as the default, without throwing.
     * The mechanism: XmlSerializer falls back to the enum's first constant, which is only the default
     * because the default is declared first; the next test pins that.
     */
    fun testUnknownWaveformViewerModeStringLoadsAsDefault() {
        val element = Element("RtlumeSettings").addContent(
            Element("option").setAttribute("name", "waveformViewerMode").setAttribute("value", "NOT_A_MODE"),
        )

        val restored = XmlSerializer.deserialize(element, RtlumeSettings.State::class.java)

        assertEquals(RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE, restored.waveformViewerMode)
    }

    /** H4: the fallback for an unknown string is the first constant, so the default must be the first constant. */
    fun testDefaultWaveformViewerModeIsTheFirstConstant() {
        assertEquals(RtlumeWaveformViewerMode.values().first(), RtlumeSettings.State().waveformViewerMode)
    }

    /**
     * Guards against the proxy reading or writing a neighbour's field. Both directions use the
     * non-default EXTERNAL on a fresh instance, so a getter or setter hard-wired to the default fails.
     * The instances are local; nothing global is touched.
     */
    fun testWaveformViewerModeAccessorUsesItsOwnStateField() {
        val writer = RtlumeSettings()
        writer.waveformViewerMode = RtlumeWaveformViewerMode.EXTERNAL
        assertEquals(RtlumeWaveformViewerMode.EXTERNAL, writer.state.waveformViewerMode)

        val reader = RtlumeSettings()
        reader.state.waveformViewerMode = RtlumeWaveformViewerMode.EXTERNAL
        assertEquals(RtlumeWaveformViewerMode.EXTERNAL, reader.waveformViewerMode)
    }
}
