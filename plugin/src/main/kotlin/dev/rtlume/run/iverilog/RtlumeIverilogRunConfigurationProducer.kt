package dev.rtlume.run.iverilog

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement
import dev.rtlume.lang.isRtlumeFile

/**
 * Right-click "Create Run Configuration..." (PLAN.md §4 M5b spec 4): a
 * `.f` file gets a filelist-mode configuration, an RTLume source file
 * (`.sv`/`.svh`/`.v`/`.vh`) gets a single-source-file-mode one. Follows
 * `plugins/sh`'s `ShRunConfigurationProducer` shape (PLAN.md §4 M5 開工前偵察
 * 1).
 */
class RtlumeIverilogRunConfigurationProducer : LazyRunConfigurationProducer<RtlumeIverilogRunConfiguration>() {

    override fun getConfigurationFactory(): ConfigurationFactory = RtlumeIverilogConfigurationType.getInstance()

    override fun setupConfigurationFromContext(
        configuration: RtlumeIverilogRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val virtualFile = context.location?.virtualFile ?: return false
        val workingDirectory = virtualFile.parent?.path ?: return false

        if (virtualFile.extension == "f") {
            configuration.filelistPath = virtualFile.path
            configuration.workingDirectory = workingDirectory
            configuration.name = virtualFile.name
            return true
        }

        if (isRtlumeFile(virtualFile)) {
            configuration.sourceFiles = mutableListOf(virtualFile.path)
            configuration.workingDirectory = workingDirectory
            configuration.name = virtualFile.name
            return true
        }

        return false
    }

    override fun isConfigurationFromContext(configuration: RtlumeIverilogRunConfiguration, context: ConfigurationContext): Boolean {
        val virtualFile = context.location?.virtualFile ?: return false
        if (virtualFile.extension == "f") {
            return configuration.filelistPath == virtualFile.path
        }
        if (isRtlumeFile(virtualFile)) {
            return configuration.sourceFiles == mutableListOf(virtualFile.path)
        }
        return false
    }
}
