package dev.rtlume.project

import com.intellij.openapi.options.Configurable
import com.intellij.util.xmlb.SkipDefaultsSerializationFilter
import com.intellij.util.xmlb.XmlSerializer
import dev.rtlume.RtlumePlatformTestCase

/** PLAN.md §4 M18 G3: the "Build file generator" group of the project settings page. */
class RtlumeProjectSettingsConfigurableTest : RtlumePlatformTestCase() {

    /** The light project is shared across tests; put the four generator fields back to their defaults. */
    override fun tearDown() {
        try {
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.filelistGenerator = RtlumeFilelistGenerator.NONE
            settings.benderTargets = emptyList()
            settings.fusesocCore = ""
            settings.fusesocTarget = ""
        } finally {
            super.tearDown()
        }
    }

    private fun withConfigurable(body: (RtlumeProjectSettingsConfigurable, RtlumeProjectSettings) -> Unit) {
        val settings = RtlumeProjectSettings.getInstance(project)
        val configurable = RtlumeProjectSettingsConfigurable(project)
        configurable.createComponent()
        try {
            body(configurable, settings)
        } finally {
            configurable.disposeUIResources()
        }
    }

    fun testBenderTargetsAreSplitKeptInOrderNotDeduplicatedAndShownJoined() = withConfigurable { configurable, settings ->
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER, benderTargets = "sim  rtl,fpga,,sim")
        assertTrue(configurable.isModified)
        configurable.apply()

        assertEquals(RtlumeFilelistGenerator.BENDER, settings.filelistGenerator)
        assertEquals(listOf("sim", "rtl", "fpga", "sim"), settings.benderTargets)
        assertFalse(configurable.isModified)

        configurable.reset()
        assertEquals("sim rtl fpga sim", configurable.benderTargetsTextForTest())
        assertFalse(configurable.isModified)
    }

    fun testEmptyAndBlankBenderTargetsGiveEmptyListAndSeparatorsOnlyAreDropped() = withConfigurable { configurable, settings ->
        for ((text, expected) in listOf("" to emptyList(), "   " to emptyList(), " ,sim, " to listOf("sim"))) {
            configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER, benderTargets = text)
            configurable.apply()
            assertEquals("targets text \"$text\"", expected, settings.benderTargets)
        }
    }

    fun testFullWidthCommaAndIdeographicSpaceSeparateBenderTargets() = withConfigurable { configurable, settings ->
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER, benderTargets = "sim\uFF0Crtl\u3000fpga")
        configurable.apply()
        assertEquals(listOf("sim", "rtl", "fpga"), settings.benderTargets)
    }

    fun testIdeographicCommaAndNoBreakSpaceSeparateBenderTargets() = withConfigurable { configurable, settings ->
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER, benderTargets = "sim\u3001rtl")
        configurable.apply()
        assertEquals(listOf("sim", "rtl"), settings.benderTargets)
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER, benderTargets = "sim\u00A0rtl")
        configurable.apply()
        assertEquals(listOf("sim", "rtl"), settings.benderTargets)
    }

    fun testFusesocCoreAndTargetAreTrimmed() = withConfigurable { configurable, settings ->
        configurable.setFilelistGeneratorForTest(
            RtlumeFilelistGenerator.FUSESOC,
            fusesocCore = "  ::probe:0.1 ",
            fusesocTarget = "\tsim  ",
        )
        configurable.apply()

        assertEquals(RtlumeFilelistGenerator.FUSESOC, settings.filelistGenerator)
        assertEquals("::probe:0.1", settings.fusesocCore)
        assertEquals("sim", settings.fusesocTarget)
        assertFalse(configurable.isModified)

        configurable.reset()
        assertEquals("::probe:0.1", configurable.fusesocCoreTextForTest())
        assertEquals("sim", configurable.fusesocTargetTextForTest())
        assertFalse(configurable.isModified)
    }

    fun testSwitchingToNoneAndBackKeepsBenderTargets() = withConfigurable { configurable, settings ->
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER, benderTargets = "sim rtl")
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.NONE)
        assertEquals("sim rtl", configurable.benderTargetsTextForTest())
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER)
        assertEquals("sim rtl", configurable.benderTargetsTextForTest())

        configurable.apply()
        assertEquals(listOf("sim", "rtl"), settings.benderTargets)
    }

    fun testPrefilledSettingsAreShownAndNotModified() {
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.filelistGenerator = RtlumeFilelistGenerator.FUSESOC
        settings.benderTargets = listOf("a", "b")
        settings.fusesocCore = "::core:1.0"
        settings.fusesocTarget = "synth"
        withConfigurable { configurable, _ ->
            assertFalse(configurable.isModified)
            assertEquals("a b", configurable.benderTargetsTextForTest())
            assertEquals("::core:1.0", configurable.fusesocCoreTextForTest())
            assertEquals("synth", configurable.fusesocTargetTextForTest())
            assertEquals(RtlumeFilelistGenerator.FUSESOC, configurable.selectedGeneratorForTest())
        }
    }

    fun testGeneratorSelectionEnablesMatchingFields() = withConfigurable { configurable, _ ->
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.NONE)
        assertEquals(Triple(false, false, false), configurable.generatorFieldsEnabledForTest())
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.BENDER)
        assertEquals(Triple(true, false, false), configurable.generatorFieldsEnabledForTest())
        configurable.setFilelistGeneratorForTest(RtlumeFilelistGenerator.FUSESOC)
        assertEquals(Triple(false, true, true), configurable.generatorFieldsEnabledForTest())
    }

    fun testGeneratorFieldsSurviveXmlSerializerRoundTrip() {
        val state = RtlumeProjectSettings.State().apply {
            filelistGenerator = RtlumeFilelistGenerator.BENDER
            benderTargets = mutableListOf("sim", "rtl", "sim")
            fusesocCore = "::core:1.0"
            fusesocTarget = "synth"
        }
        val loaded = XmlSerializer.deserialize(XmlSerializer.serialize(state, SkipDefaultsSerializationFilter()), RtlumeProjectSettings.State::class.java)
        assertEquals(RtlumeFilelistGenerator.BENDER, loaded.filelistGenerator)
        assertEquals(listOf("sim", "rtl", "sim"), loaded.benderTargets)
        assertEquals("::core:1.0", loaded.fusesocCore)
        assertEquals("synth", loaded.fusesocTarget)
    }

    /** PLAN.md §4 M18 runIde smoke: with NoScroll the page could not scroll and the Build file generator section was unreachable. */
    fun testPageIsNotNoScroll() {
        assertFalse("settings pages must scroll in a small window", Configurable.NoScroll::class.java.isAssignableFrom(RtlumeProjectSettingsConfigurable::class.java))
    }
}
