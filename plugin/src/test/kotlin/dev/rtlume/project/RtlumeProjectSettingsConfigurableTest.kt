package dev.rtlume.project

import com.intellij.openapi.options.Configurable
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.components.DslLabel
import com.intellij.ui.dsl.builder.components.DslLabelType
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

    /** PLAN.md §4 M19-B: a fixed 70-column comment forced horizontal scrolling at 900x700; every comment must word-wrap to the page width. */
    fun testEveryCommentWordWraps() {
        val configurable = RtlumeProjectSettingsConfigurable(project)
        try {
            val root = configurable.createComponent()
            val comments = ArrayList<DslLabel>()
            fun walk(c: java.awt.Component) {
                if (c is DslLabel && c.type == DslLabelType.COMMENT) comments.add(c)
                if (c is java.awt.Container) c.components.forEach(::walk)
            }
            walk(root)
            assertTrue("expected the page to contain comments", comments.isNotEmpty())
            for (c in comments) {
                assertEquals("comment must word-wrap: ${c.userText}", MAX_LINE_LENGTH_WORD_WRAP, c.maxLineLength)
            }
        } finally {
            configurable.disposeUIResources()
        }
    }
}
