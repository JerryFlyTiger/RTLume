package dev.rtlume.hierarchy

import com.intellij.util.messages.Topic

/**
 * PLAN.md §4 M6 spec 5: project-level message bus topic the RTLume Hierarchy
 * tool window subscribes to, published by [dev.rtlume.project.RtlumeCompilationSourceSync]
 * whenever it sends a new compilation source to a running slang-server
 * client (`serverInitialized` / project settings Apply / the M3a top-file
 * re-send after a `.slang/**/*.json` reload).
 */
fun interface RtlumeHierarchyRefreshListener {
    fun hierarchyMightHaveChanged()

    companion object {
        val TOPIC: Topic<RtlumeHierarchyRefreshListener> =
            Topic.create("RTLume hierarchy refresh", RtlumeHierarchyRefreshListener::class.java)
    }
}
