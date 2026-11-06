package dev.rtlume.settings

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.components.DslLabel
import com.intellij.ui.dsl.builder.components.DslLabelType
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.lsp.RtlumeLspNotificationState

/**
 * PLAN.md §4 M2 spec 1-2: Apply must restart clients in every open project
 * and make a previously-shown notification eligible to fire again.
 */
class RtlumeSettingsConfigurableTest : RtlumePlatformTestCase() {

    fun testApplyResetsNotificationStateSoAFixedProblemCanNotifyAgain() {
        RtlumeLspNotificationState.getInstance(project).shouldNotify("server-not-found") // consume it once, like a real notification would
        assertFalse(
            "sanity: reason should already be consumed before Apply",
            RtlumeLspNotificationState.getInstance(project).shouldNotify("server-not-found"),
        )

        val configurable = RtlumeSettingsConfigurable()
        configurable.createComponent()
        configurable.apply()

        assertTrue(
            "Apply must reset notification state so a fixed/changed setting can notify again",
            RtlumeLspNotificationState.getInstance(project).shouldNotify("server-not-found"),
        )
        configurable.disposeUIResources()
    }

    /** PLAN.md §4 M18 G3: the Bender/FuseSoC path fields round-trip through apply/reset. */
    fun testBenderAndFusesocPathsRoundTripThroughApplyAndReset() {
        val settings = RtlumeSettings.getInstance()
        val savedBender = settings.benderPath
        val savedFusesoc = settings.fusesocPath
        settings.benderPath = "/opt/b/bender"
        settings.fusesocPath = "/opt/f/fusesoc"
        val configurable = RtlumeSettingsConfigurable()
        try {
            configurable.createComponent()
            assertFalse("sanity: freshly created panel is unmodified", configurable.isModified)

            // reset() loads the stored values into the UI; apply() writes the UI back.
            settings.benderPath = "bender-changed"
            settings.fusesocPath = "fusesoc-changed"
            configurable.reset()
            assertFalse(configurable.isModified)
            assertEquals("bender-changed", configurable.benderPathTextForTest())
            assertEquals("fusesoc-changed", configurable.fusesocPathTextForTest())

            configurable.setBenderAndFusesocPathsForTest(bender = "/ui/bender", fusesoc = "/ui/fusesoc")
            assertTrue(configurable.isModified)
            configurable.apply()
            assertEquals("/ui/bender", settings.benderPath)
            assertEquals("/ui/fusesoc", settings.fusesocPath)
        } finally {
            configurable.disposeUIResources()
            settings.benderPath = savedBender
            settings.fusesocPath = savedFusesoc
        }
    }

    /**
     * Every path row must be bound to its own setting. Lists every `*Path` property of [RtlumeSettings]
     * in page row order; field i is expected to show property i. One of them, the Darkfield UVM source
     * directory, is not an executable. The count assertion only counts [TextFieldWithBrowseButton] rows,
     * so a new row built another way (e.g. `textField()`) is not counted.
     */
    fun testEveryPathRowIsBoundToItsOwnSetting() {
        val settings = RtlumeSettings.getInstance()
        val props: List<kotlin.reflect.KMutableProperty0<String>> = listOf(
            settings::slangServerPath,
            settings::veribleFormatPath,
            settings::veribleLintPath,
            settings::iverilogPath,
            settings::verilatorPath,
            settings::yosysPath,
            settings::dotPath,
            settings::makePath,
            settings::cocotbConfigPath,
            settings::benderPath,
            settings::fusesocPath,
            settings::vvpPath,
            settings::externalWaveformViewerPath,
            settings::darkfieldLspPath,
            settings::darkfieldUvmSrcPath, // a directory, not an executable
        )
        val saved = props.map { it.get() }
        val configurable = RtlumeSettingsConfigurable()
        try {
            val root = configurable.createComponent()
            val fields = ArrayList<TextFieldWithBrowseButton>()
            fun walk(c: java.awt.Component) {
                if (c is TextFieldWithBrowseButton) fields.add(c)
                if (c is java.awt.Container) c.components.forEach(::walk)
            }
            walk(root)
            assertEquals("one TextFieldWithBrowseButton per listed setting; update the list when adding a row", props.size, fields.size)

            // reset direction: field i shows setting i (row order).
            val resetValues = props.indices.map { "/reset/value-$it" }
            props.forEachIndexed { i, p -> p.set(resetValues[i]) }
            configurable.reset()
            fields.forEachIndexed { i, f -> assertEquals("field $i must show ${props[i].name}", resetValues[i], f.text) }

            // apply direction: edit field i, apply, expect setting i to get that value.
            val applyValues = props.indices.map { "/apply/value-$it" }
            fields.forEachIndexed { i, f -> f.text = applyValues[i] }
            configurable.apply()
            props.forEachIndexed { i, p -> assertEquals("${p.name} must get its own row's value", applyValues[i], p.get()) }
        } finally {
            configurable.disposeUIResources()
            props.forEachIndexed { i, p -> p.set(saved[i]) }
        }
    }

    /** PLAN.md §4 M18 runIde smoke: with NoScroll the page could not scroll and the fields below the fold were unreachable. */
    fun testPageIsNotNoScroll() {
        assertFalse("settings pages must scroll in a small window", Configurable.NoScroll::class.java.isAssignableFrom(RtlumeSettingsConfigurable::class.java))
    }

    /** PLAN.md §4 M19-B: a fixed 70-column comment forced horizontal scrolling at 900x700; every comment must word-wrap to the page width. */
    fun testEveryCommentWordWraps() {
        val configurable = RtlumeSettingsConfigurable()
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

    /** PLAN.md §4 M19-B: comments live in separate rows, so the fields must carry the comment text as accessibleDescription themselves. */
    fun testCommentOnlyFieldsHaveAccessibleDescription() {
        val configurable = RtlumeSettingsConfigurable()
        try {
            val root = configurable.createComponent()
            val descriptions = ArrayList<String>()
            fun walk(c: java.awt.Component) {
                if (c is com.intellij.openapi.ui.TextFieldWithBrowseButton) {
                    val d = c.accessibleContext.accessibleDescription
                    if (!d.isNullOrEmpty()) descriptions.add(d)
                }
                if (c is java.awt.Container) c.components.forEach(::walk)
            }
            walk(root)
            for (d in descriptions) assertFalse("accessibleDescription must be plain text: $d", d.contains('<'))
            for (expected in listOf("waveform viewer", "Leave empty to not use Darkfield", "uvm-core")) {
                assertTrue("a field must carry the accessibleDescription containing '$expected'; got $descriptions", descriptions.any { it.contains(expected) })
            }
        } finally {
            configurable.disposeUIResources()
        }
    }
}
