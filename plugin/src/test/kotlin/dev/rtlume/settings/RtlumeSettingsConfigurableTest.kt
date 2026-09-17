package dev.rtlume.settings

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
}
