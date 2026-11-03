package dev.rtlume.run.cocotb

import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.util.xmlb.annotations.OptionTag
import com.intellij.util.xmlb.annotations.XMap

/** Persisted state for [RtlumeCocotbRunConfiguration] (PLAN.md M22). */
open class RtlumeCocotbRunOptions : LocatableRunConfigurationOptions() {

    /** The directory holding the Makefile. Required. */
    @get:OptionTag("WORKING_DIRECTORY")
    open var workingDirectory: String? by string()

    /** Empty means make's default target. */
    @get:OptionTag("MAKE_TARGET")
    open var makeTarget: String? by string()

    /** Extra make arguments as one string, split with `ParametersListUtil.parse`. */
    @get:OptionTag("MAKE_ARGS")
    open var makeArgs: String? by string()

    /** Value of `COCOTB_TEST_FILTER`. Empty means not set. */
    @get:OptionTag("TEST_FILTER")
    open var testFilter: String? by string()

    @get:OptionTag("ENV_VARS")
    @get:XMap(entryTagName = "env", keyAttributeName = "name", valueAttributeName = "value")
    open var envs: MutableMap<String, String> by map()

    @get:OptionTag("PASS_PARENT_ENVS")
    open var passParentEnvs: Boolean by property(true)
}
