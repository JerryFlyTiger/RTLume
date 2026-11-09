package dev.rtlume.hierarchy

import com.google.gson.GsonBuilder
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.platform.lsp.api.LspClient
import org.eclipse.lsp4j.ExecuteCommandParams

private val GSON = GsonBuilder().create()

/** PLAN.md §4 M6「決定」: all LSP calls from the tool window use `sendRequestSync`, 10s timeout. */
private const val TIMEOUT_MILLIS = 10_000

/**
 * Wraps the `workspace/executeCommand` hierarchy commands the tool window
 * actually needs (PLAN.md §4 M6「決定」drops `searchHierarchy`,
 * `activateInstance`/`slang/activeInstanceChanged`, and `getScopes` reveal).
 *
 * `sendRequestSync` deserializes an untyped `Any` result through lsp4j's own
 * Gson-backed JSON-RPC handling (into `List`/`LinkedTreeMap`/primitives, not
 * a stable type this code can pattern-match on directly), so every call
 * round-trips the raw result back through [GSON] into a [com.google.gson.JsonElement]
 * tree first - that's what [RtlumeHierItem.parse] and the boolean/null checks
 * below actually read.
 */
object RtlumeHierarchyLspCommands {

    /**
     * `slang.getScope(hierPath)` (PLAN.md §4 M6 spec 3). Returns `null` on
     * timeout or a malformed response - the tool window shows this as the
     * refreshable error node (spec 2).
     */
    fun getScope(client: LspClient, hierPath: String): List<RtlumeHierItem>? = runCatching {
        val result = client.sendRequestSync(TIMEOUT_MILLIS) { languageServer ->
            languageServer.workspaceService.executeCommand(ExecuteCommandParams("slang.getScope", listOf(hierPath)))
        }
        if (result == null) {
            thisLogger().debug("RtlumeHierarchyLspCommands.getScope($hierPath): no result (timeout, server not ready, null result, or request error)")
            return@runCatching null
        }
        RtlumeHierItem.parseScope(GSON.toJsonTree(result))
    }.getOrElse {
        if (it is ProcessCanceledException) throw it
        thisLogger().warn("RtlumeHierarchyLspCommands.getScope($hierPath) failed", it)
        null
    }

    /** `slang.setActiveInstance(hierPath)` -> bool (PLAN.md §4 M6 spec 4). `null` on timeout/failure. */
    fun setActiveInstance(client: LspClient, hierPath: String): Boolean? = runCatching {
        val result = client.sendRequestSync(TIMEOUT_MILLIS) { languageServer ->
            languageServer.workspaceService.executeCommand(ExecuteCommandParams("slang.setActiveInstance", listOf(hierPath)))
        } ?: return@runCatching null
        result as? Boolean
    }.getOrElse {
        if (it is ProcessCanceledException) throw it
        thisLogger().warn("RtlumeHierarchyLspCommands.setActiveInstance($hierPath) failed", it)
        null
    }

    /** `slang.showHierLocation({hierPath, takeFocus})` (PLAN.md §4 M6 spec 4) - fire-and-forget, no useful response (`std::monostate`). */
    fun showHierLocation(client: LspClient, hierPath: String, takeFocus: Boolean) {
        runCatching {
            client.sendRequestSync(TIMEOUT_MILLIS) { languageServer ->
                languageServer.workspaceService.executeCommand(
                    ExecuteCommandParams("slang.showHierLocation", listOf(mapOf("hierPath" to hierPath, "takeFocus" to takeFocus))),
                )
            }
        }.onFailure {
            if (it is ProcessCanceledException) throw it
            thisLogger().warn("RtlumeHierarchyLspCommands.showHierLocation($hierPath) failed", it)
        }
    }
}
