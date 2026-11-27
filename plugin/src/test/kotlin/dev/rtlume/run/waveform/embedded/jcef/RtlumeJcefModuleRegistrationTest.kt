package dev.rtlume.run.waveform.embedded.jcef

import com.intellij.openapi.wm.ToolWindowEP
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.run.waveform.embedded.EmbeddedWaveformHost

/**
 * M32 D2: the optional `com.intellij.modules.jcef` module (rtlume-jcef.xml) must be loaded in the test sandbox.
 * Strings and reflection only: no jcef/cef type and no class from this package is imported (the EP loads the
 * host class by name). If the optional module is not loaded (for example where JCEF is absent, J9, see CI), all
 * four tests go red. A red result here means the sandbox did not load the optional module.
 * The plain-XML check lives in RtlumePluginXmlDependenciesTest so platform start-up errors cannot hide it.
 */
class RtlumeJcefModuleRegistrationTest : RtlumePlatformTestCase() {

    fun testToolWindowIsRegistered() {
        val eps = ToolWindowEP.EP_NAME.extensionList
        assertTrue(
            "RTLume Waveform tool window not registered; ids=${eps.map { it.id }.filter { it.startsWith("RTLume") }}",
            eps.any {
                it.id == "RTLume Waveform" &&
                    it.factoryClass == "dev.rtlume.run.waveform.embedded.jcef.RtlumeWaveformToolWindowFactory"
            },
        )
    }

    fun testEmbeddedHostIsRegistered() {
        val impls = EmbeddedWaveformHost.EP_NAME.extensionList.map { it.javaClass.name }
        assertTrue(
            "JCEF host not registered; impls=$impls",
            "dev.rtlume.run.waveform.embedded.jcef.RtlumeJcefWaveformHost" in impls,
        )
    }

    fun testToolWindowIdConstantMatchesRegistration() {
        // const val in a companion object is a public static field on the outer class.
        val id = Class.forName("dev.rtlume.run.waveform.embedded.jcef.RtlumeWaveformToolWindowFactory")
            .getField("TOOL_WINDOW_ID").get(null) as String
        val matches = ToolWindowEP.EP_NAME.extensionList.filter { it.id == id }
        assertEquals("tool window with id '$id' registered", 1, matches.size)
        assertEquals("dev.rtlume.run.waveform.embedded.jcef.RtlumeWaveformToolWindowFactory", matches.single().factoryClass)
    }

    fun testToolWindowXmlAttributes() {
        val ep = ToolWindowEP.EP_NAME.extensionList.single { it.id == "RTLume Waveform" }
        assertEquals("bottom", ep.anchor)
        assertFalse("canCloseContents", ep.canCloseContents)
        assertTrue("doNotActivateOnStart", ep.isDoNotActivateOnStart)
    }
}
