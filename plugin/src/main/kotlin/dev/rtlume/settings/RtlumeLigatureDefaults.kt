package dev.rtlume.settings

/**
 * Pure decision logic for whether RTLume should flip the editor font's
 * ligature default (the platform's own `AppEditorFontOptions` default is
 * `false`, see `PersistentFontPreferences.USE_LIGATURES`) on to `true`. Kept
 * separate from [RtlumeLigatureDefaultsInitializer] so the three-way
 * decision - "is this the RTLume product / is this a brand-new install / did
 * a previous session already do this" - is unit-testable without booting a
 * real `Application`.
 */
object RtlumeLigatureDefaults {

    /**
     * @param isRtlumeProduct true only when running as the RTLume IDE itself
     *   (platform prefix `"RTLume"`, see `RTLumeProperties.kt`). This plugin
     *   also installs into a user's own IntelliJ, where their font settings
     *   must never be touched.
     * @param isNewUserSession true only on a fresh IDE install with no
     *   imported config - see [RtlumeLigatureDefaultsInitializer.isNewUserSession]
     *   for how the real callsite computes this.
     * @param alreadyApplied true once this default has already been applied
     *   in some previous session, so a later session that still looks "new"
     *   by the platform's own bookkeeping (e.g. the user re-launched before
     *   finishing the first-run wizard) does not force ligatures back on
     *   after the user explicitly turned them off.
     * @return true iff RTLume should enable ligatures now.
     */
    fun shouldEnableLigatures(
        isRtlumeProduct: Boolean,
        isNewUserSession: Boolean,
        alreadyApplied: Boolean,
    ): Boolean = isRtlumeProduct && isNewUserSession && !alreadyApplied
}
