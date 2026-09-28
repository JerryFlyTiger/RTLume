package dev.rtlume.settings

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.impl.AppEditorFontOptions
import com.intellij.openapi.editor.colors.impl.FontPreferencesImpl
import dev.rtlume.RtlumePlatformTestCase

// Not `PlatformUtils.PLATFORM_PREFIX_KEY` - see the production code's
// comment on why this plugin avoids referencing that `@ApiStatus.Internal`
// class at all, in tests as well as production code.
private const val PLATFORM_PREFIX_PROPERTY = "idea.platform.prefix"

/**
 * End-to-end through [RtlumeLigatureDefaultsInitializer.applyIfNeeded]
 * itself (not just the pure decision in [RtlumeLigatureDefaultsTest]):
 * drives the real system properties `isRtlumeProduct`/`isNewUserSession`
 * read at [RtlumeLigatureDefaultsInitializer.isRtlumeProduct]/
 * [RtlumeLigatureDefaultsInitializer.isNewUserSession] read directly, and
 * asserts the real [AppEditorFontOptions] application service ends up with
 * ligatures on.
 */
class RtlumeLigatureDefaultsInitializerTest : RtlumePlatformTestCase() {

    private var originalPlatformPrefix: String? = null
    private var originalFirstSession: String? = null
    private var originalConfigImported: String? = null
    private var originalAppliedFlag = false

    override fun setUp() {
        super.setUp()
        originalPlatformPrefix = System.getProperty(PLATFORM_PREFIX_PROPERTY)
        originalFirstSession = System.getProperty("intellij.first.ide.session")
        originalConfigImported = System.getProperty("intellij.config.imported.in.current.session")
        originalAppliedFlag = PropertiesComponent.getInstance().getBoolean("dev.rtlume.ligatures.defaultApplied", false)
        resetLigaturesToDefault()
    }

    override fun tearDown() {
        try {
            restoreProperty(PLATFORM_PREFIX_PROPERTY, originalPlatformPrefix)
            restoreProperty("intellij.first.ide.session", originalFirstSession)
            restoreProperty("intellij.config.imported.in.current.session", originalConfigImported)
            PropertiesComponent.getInstance().setValue("dev.rtlume.ligatures.defaultApplied", originalAppliedFlag)
            resetLigaturesToDefault()
        } finally {
            super.tearDown()
        }
    }

    private fun resetLigaturesToDefault() {
        val options = AppEditorFontOptions.getInstance()
        val defaults = FontPreferencesImpl()
        options.fontPreferences.copyTo(defaults)
        defaults.setUseLigatures(false)
        options.update(defaults)
    }

    private fun restoreProperty(key: String, value: String?) {
        if (value == null) {
            System.clearProperty(key)
        } else {
            System.setProperty(key, value)
        }
    }

    fun testEnablesLigaturesOnANewRtlumeInstall() {
        System.setProperty(PLATFORM_PREFIX_PROPERTY, "RTLume")
        System.setProperty("intellij.first.ide.session", "true")
        System.setProperty("intellij.config.imported.in.current.session", "false")
        PropertiesComponent.getInstance().unsetValue("dev.rtlume.ligatures.defaultApplied")

        assertFalse(
            "sanity: ligatures should be off before applyIfNeeded runs",
            AppEditorFontOptions.getInstance().fontPreferences.useLigatures(),
        )

        RtlumeLigatureDefaultsInitializer.applyIfNeeded()

        assertTrue(
            "applyIfNeeded must turn ligatures on for a new RTLume install",
            AppEditorFontOptions.getInstance().fontPreferences.useLigatures(),
        )
    }

    fun testDoesNotEnableLigaturesWhenNotTheRtlumeProduct() {
        System.setProperty(PLATFORM_PREFIX_PROPERTY, "Idea")
        System.setProperty("intellij.first.ide.session", "true")
        System.setProperty("intellij.config.imported.in.current.session", "false")
        PropertiesComponent.getInstance().unsetValue("dev.rtlume.ligatures.defaultApplied")

        RtlumeLigatureDefaultsInitializer.applyIfNeeded()

        assertFalse(
            "must never touch font settings outside the RTLume product",
            AppEditorFontOptions.getInstance().fontPreferences.useLigatures(),
        )
    }

    /**
     * Regression test for the persisted flag actually being written: without
     * it, [testEnablesLigaturesOnANewRtlumeInstall] alone cannot tell "the
     * flag got set" apart from "the flag was never checked at all", since
     * both look identical from a single call. Calling [applyIfNeeded] twice
     * and manually turning ligatures back off in between reproduces the
     * scenario the flag exists for: the user explicitly disabling ligatures
     * after RTLume's one-time default, which must stick even though the
     * platform's own `isNewUserSession` bookkeeping still says "new session".
     */
    fun testSecondApplyIfNeededDoesNotReenableLigaturesTheUserTurnedOff() {
        System.setProperty(PLATFORM_PREFIX_PROPERTY, "RTLume")
        System.setProperty("intellij.first.ide.session", "true")
        System.setProperty("intellij.config.imported.in.current.session", "false")
        PropertiesComponent.getInstance().unsetValue("dev.rtlume.ligatures.defaultApplied")

        RtlumeLigatureDefaultsInitializer.applyIfNeeded()
        assertTrue(
            "sanity: first applyIfNeeded call must have set the applied flag",
            PropertiesComponent.getInstance().getBoolean("dev.rtlume.ligatures.defaultApplied", false),
        )

        // Simulate the user explicitly turning ligatures back off.
        val options = AppEditorFontOptions.getInstance()
        val userOff = FontPreferencesImpl()
        options.fontPreferences.copyTo(userOff)
        userOff.setUseLigatures(false)
        options.update(userOff)

        RtlumeLigatureDefaultsInitializer.applyIfNeeded()

        assertFalse(
            "a second applyIfNeeded call must not re-enable ligatures the user turned off",
            AppEditorFontOptions.getInstance().fontPreferences.useLigatures(),
        )
    }

    /**
     * End-to-end through the `plugin.xml` `<applicationListeners>` wiring
     * itself, not just the plain method call [testEnablesLigaturesOnANewRtlumeInstall]
     * drives: publishes to the real `AppLifecycleListener.TOPIC` message bus
     * so that if the `<listener class="...">` in `plugin.xml` is ever
     * misspelled or points at the wrong class, this test fails even though
     * [RtlumeLigatureDefaultsInitializer.applyIfNeeded] itself still works
     * fine when called directly.
     */
    fun testPluginXmlListenerWiringFiresOnAppFrameCreated() {
        System.setProperty(PLATFORM_PREFIX_PROPERTY, "RTLume")
        System.setProperty("intellij.first.ide.session", "true")
        System.setProperty("intellij.config.imported.in.current.session", "false")
        PropertiesComponent.getInstance().unsetValue("dev.rtlume.ligatures.defaultApplied")

        assertFalse(
            "sanity: ligatures should be off before appFrameCreated is published",
            AppEditorFontOptions.getInstance().fontPreferences.useLigatures(),
        )

        ApplicationManager.getApplication().messageBus
            .syncPublisher(AppLifecycleListener.TOPIC)
            .appFrameCreated(mutableListOf())

        assertTrue(
            "plugin.xml's applicationListeners entry must wire appFrameCreated to " +
                "RtlumeLigatureDefaultsInitializer",
            AppEditorFontOptions.getInstance().fontPreferences.useLigatures(),
        )
    }
}
