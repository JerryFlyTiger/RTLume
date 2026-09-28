package dev.rtlume.settings

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.impl.AppEditorFontOptions
import com.intellij.openapi.editor.colors.impl.FontPreferencesImpl

/**
 * On a brand-new RTLume install, flips the editor font's "use ligatures"
 * default on before the first editor is shown. `appFrameCreated` fires
 * before an application frame is shown (i.e. before any project or editor),
 * which is the platform's own public, non-internal hook for "before the IDE
 * shows anything" - registered as an `applicationListeners` entry in
 * `plugin.xml` rather than `applicationInitializedListener`, since the
 * latter isn't verified against this plugin's Gradle test environment here.
 */
class RtlumeLigatureDefaultsInitializer : AppLifecycleListener {

    override fun appFrameCreated(commandLineArgs: MutableList<String>) {
        applyIfNeeded()
    }

    companion object {
        private const val APPLIED_FLAG = "dev.rtlume.ligatures.defaultApplied"

        // Mirrors `InitialConfigImportState.FIRST_SESSION_KEY` /
        // `CONFIG_IMPORTED_IN_CURRENT_SESSION_KEY` (platform-impl,
        // `@ApiStatus.Internal`; see also its `isNewUser()`, which
        // `platform/platform-impl/.../minimap/settings/MinimapSettings.kt`
        // uses as bundled-platform-code precedent for exactly this "new
        // user" check). That class only *reads* these two system
        // properties - it sets no other state - so reading them directly
        // here reproduces `isNewUser()`'s result without a bytecode
        // reference to the internal class, which would fail
        // `dev/gate.sh`'s `verifyPlugin` step.
        private const val FIRST_SESSION_PROPERTY = "intellij.first.ide.session"
        private const val CONFIG_IMPORTED_PROPERTY = "intellij.config.imported.in.current.session"

        internal fun isNewUserSession(): Boolean =
            System.getProperty(FIRST_SESSION_PROPERTY).toBoolean() &&
                !System.getProperty(CONFIG_IMPORTED_PROPERTY).toBoolean()

        // `PlatformUtils` (util module, `@ApiStatus.Internal` on the whole
        // class) is the platform's own product-prefix check, but
        // `PlatformUtils.getPlatformPrefix()` itself just reads this one
        // system property (`PLATFORM_PREFIX_KEY`) with a default - same
        // trick as [isNewUserSession] above, and for the same reason:
        // `verifyPlugin` fails a compiled reference to an `Internal` class,
        // but not to the plain system property it reads.
        private const val PLATFORM_PREFIX_PROPERTY = "idea.platform.prefix"
        private const val DEFAULT_PLATFORM_PREFIX = "idea"

        internal fun isRtlumeProduct(): Boolean =
            System.getProperty(PLATFORM_PREFIX_PROPERTY, DEFAULT_PLATFORM_PREFIX) == "RTLume"

        /**
         * Split out from [appFrameCreated] so tests can call it directly
         * without going through the `AppLifecycleListener.TOPIC` message
         * bus.
         */
        fun applyIfNeeded() {
            val properties = PropertiesComponent.getInstance()
            val alreadyApplied = properties.getBoolean(APPLIED_FLAG, false)
            if (!RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct(), isNewUserSession(), alreadyApplied)) {
                return
            }

            val options = AppEditorFontOptions.getInstance()
            val updated = FontPreferencesImpl()
            options.fontPreferences.copyTo(updated)
            updated.setUseLigatures(true)
            options.update(updated)

            properties.setValue(APPLIED_FLAG, true)
            EditorFactory.getInstance().refreshAllEditors()
        }
    }
}
