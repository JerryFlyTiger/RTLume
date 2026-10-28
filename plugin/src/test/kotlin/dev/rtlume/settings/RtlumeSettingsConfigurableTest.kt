package dev.rtlume.settings

import com.intellij.openapi.options.Configurable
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

    /** PLAN.md §4 M18 runIde smoke: with NoScroll the page could not scroll and the fields below the fold were unreachable. */
    fun testPageIsNotNoScroll() {
        assertFalse("settings pages must scroll in a small window", Configurable.NoScroll::class.java.isAssignableFrom(RtlumeSettingsConfigurable::class.java))
    }
}
