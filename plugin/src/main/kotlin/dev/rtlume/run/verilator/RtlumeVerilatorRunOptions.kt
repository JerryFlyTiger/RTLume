package dev.rtlume.run.verilator

import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.util.xmlb.annotations.OptionTag
import com.intellij.util.xmlb.annotations.XCollection

/** Persisted state for [RtlumeVerilatorRunConfiguration] (PLAN.md M16 D2). */
open class RtlumeVerilatorRunOptions : LocatableRunConfigurationOptions() {

    /** Non-blank means ".f mode". Mutually exclusive with [sourceFiles]. */
    @get:OptionTag("FILELIST_PATH")
    open var filelistPath: String? by string()

    /** Non-empty means "source file mode". Mutually exclusive with [filelistPath]. */
    @get:OptionTag("SOURCE_FILES")
    @get:XCollection
    open var sourceFiles: MutableList<String> by list()

    /** Empty means no `--top-module` flag. */
    @get:OptionTag("TOP_MODULE")
    open var topModule: String? by string()

    /** Empty means the project base directory. */
    @get:OptionTag("WORKING_DIRECTORY")
    open var workingDirectory: String? by string()

    /** False (default) passes `-Wno-fatal`. */
    @get:OptionTag("WARNINGS_FATAL")
    open var warningsFatal: Boolean by property(false)

    /** True (default) passes `--trace` so `$dumpfile`/`$dumpvars` produce a VCD. */
    @get:OptionTag("TRACE_ENABLED")
    open var traceEnabled: Boolean by property(true)

    @get:OptionTag("EXTRA_VERILATOR_ARGS")
    open var extraVerilatorArgs: String? by string()

    @get:OptionTag("EXTRA_SIMULATION_ARGS")
    open var extraSimulationArgs: String? by string()
}
