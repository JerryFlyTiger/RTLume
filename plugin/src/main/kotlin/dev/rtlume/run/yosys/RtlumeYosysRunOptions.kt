package dev.rtlume.run.yosys

import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.util.xmlb.annotations.OptionTag
import com.intellij.util.xmlb.annotations.XCollection

/** Persisted state for [RtlumeYosysRunConfiguration] (PLAN.md M20). */
open class RtlumeYosysRunOptions : LocatableRunConfigurationOptions() {

    /** Non-blank means ".f mode". Mutually exclusive with [sourceFiles]. */
    @get:OptionTag("FILELIST_PATH")
    open var filelistPath: String? by string()

    /** Non-empty means "source file mode". Mutually exclusive with [filelistPath]. */
    @get:OptionTag("SOURCE_FILES")
    @get:XCollection
    open var sourceFiles: MutableList<String> by list()

    /** Empty means `hierarchy -auto-top`. */
    @get:OptionTag("TOP_MODULE")
    open var topModule: String? by string()

    /** Empty means the project base directory. */
    @get:OptionTag("WORKING_DIRECTORY")
    open var workingDirectory: String? by string()
}
