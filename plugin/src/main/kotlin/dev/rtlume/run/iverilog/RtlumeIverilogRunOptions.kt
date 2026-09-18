package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.util.xmlb.annotations.OptionTag
import com.intellij.util.xmlb.annotations.XCollection

/**
 * Persisted state for [RtlumeIverilogRunConfiguration] (PLAN.md §4 M5b spec
 * 2), delegated to `BaseState` properties rather than hand-written
 * `readExternal`/`writeExternal` (PLAN.md §4 M5 開工前偵察 1: `plugins/sh`'s
 * `ShRunConfiguration` still uses the old hand-written style; this plugin
 * uses the newer `RunConfigurationOptions` one instead, following
 * `JavaScratchConfigurationOptions`'s shape).
 */
open class RtlumeIverilogRunOptions : LocatableRunConfigurationOptions() {

    /** Non-blank means ".f mode": parse this filelist with [dev.rtlume.run.filelist.FilelistParser]. Mutually exclusive with [sourceFiles]. */
    @get:OptionTag("FILELIST_PATH")
    open var filelistPath: String? by string()

    /** Non-empty means "single/multi source file mode": these files are passed to iverilog directly. Mutually exclusive with [filelistPath]. */
    @get:OptionTag("SOURCE_FILES")
    @get:XCollection
    open var sourceFiles: MutableList<String> by list()

    /** Empty means no `-s` flag. */
    @get:OptionTag("TOP_MODULE")
    open var topModule: String? by string()

    /** Empty means the project base directory (resolved by [RtlumeIverilogRunConfiguration]). */
    @get:OptionTag("WORKING_DIRECTORY")
    open var workingDirectory: String? by string()

    @get:OptionTag("ENABLE_SV2012")
    open var enableSv2012: Boolean by property(true)

    @get:OptionTag("EXTRA_IVERILOG_ARGS")
    open var extraIverilogArgs: String? by string()

    @get:OptionTag("EXTRA_VVP_ARGS")
    open var extraVvpArgs: String? by string()
}
