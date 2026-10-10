package dev.rtlume.trace

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentPositionParams
import kotlin.coroutines.cancellation.CancellationException

private val GSON = GsonBuilder().create()

private const val TIMEOUT_MILLIS = 10_000

/** PLAN.md M15: at most this many hierarchical paths are sent to the cone command; the rest are dropped. */
internal const val MAX_TRACE_PATHS = 32

enum class RtlumeSignalTraceDirection(val command: String) {
    DRIVERS("slang.getDriversWithLocation"),
    LOADS("slang.getLoadsWithLocation"),
}

sealed interface RtlumeSignalTraceResult {
    /** No running slang-server client for this project. */
    data object NoServer : RtlumeSignalTraceResult

    /** `slang.getInstances` returned `null` or `[]`: nothing in the design is under the caret (or no design is loaded). */
    data object NoSignal : RtlumeSignalTraceResult

    /**
     * [paths] are the hierarchical paths found under the caret (all of them, even past the query cap),
     * [truncated] is true when only the first [MAX_TRACE_PATHS] were queried. [locations] empty means "nothing found".
     */
    data class Found(val paths: List<String>, val truncated: Boolean, val locations: List<Location>) : RtlumeSignalTraceResult
}

/**
 * PLAN.md M15: caret -> hierarchical path(s) via `slang.getInstances`, then one-hop drivers/loads cone per path via
 * `slang.getDriversWithLocation`/`slang.getLoadsWithLocation`, unioned and de-duplicated by `(uri, range)` and sorted by position.
 *
 * Both requests go through the LSP position transcoder: the `getInstances` parameter has `textDocument.uri`
 * (so the UTF-16 column becomes a byte column), and the cone response has `location.uri` + `range` (byte -> UTF-16).
 */
object RtlumeSignalTrace {

    /** The first Running RTLume client of [project], or null. A crashed or stopped client may still be listed but is skipped. */
    fun runningClient(project: Project): LspClient? =
        LspClientManager.getInstance(project)
            .getClients(RtlumeLspIntegrationProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running }

    @RequiresBackgroundThread
    fun trace(
        project: Project,
        file: VirtualFile,
        document: Document,
        offset: Int,
        direction: RtlumeSignalTraceDirection,
    ): RtlumeSignalTraceResult =
        runningClient(project)?.let { trace(it, file, document, offset, direction) } ?: RtlumeSignalTraceResult.NoServer

    /** Same as the [Project] overload but on a caller-chosen [client]; never returns [RtlumeSignalTraceResult.NoServer]. */
    @RequiresBackgroundThread
    fun trace(
        client: LspClient,
        file: VirtualFile,
        document: Document,
        offset: Int,
        direction: RtlumeSignalTraceDirection,
    ): RtlumeSignalTraceResult {
        val position = ReadAction.computeBlocking<Position, RuntimeException> { positionAtCaret(document, offset) }
        val params = TextDocumentPositionParams(TextDocumentIdentifier(client.descriptor.getFileUri(file)), position)

        return traceWith(params, direction) { command, arg ->
            sendOrNull(command) {
                client.sendRequestSync(TIMEOUT_MILLIS) { languageServer ->
                    languageServer.workspaceService.executeCommand(ExecuteCommandParams(command, listOf(arg)))
                }
            }
        }
    }

    /**
     * Runs [block]; failures become null (logged) except cancellation: any [CancellationException]
     * ([ProcessCanceledException] is a subclass) is rethrown as is, and an [InterruptedException] anywhere in the cause
     * chain (the platform wraps it in `RuntimeException(e)`, `LspRequestExecutorBase.kt:180-182`; the thrown exception
     * and up to 7 causes are checked) restores the interrupt flag and becomes a [ProcessCanceledException].
     */
    internal fun <T> sendOrNull(command: String, block: () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generateSequence<Throwable>(e) { it.cause }.take(8).any { it is InterruptedException }) {
                Thread.currentThread().interrupt()
                throw ProcessCanceledException(e)
            }
            thisLogger().warn("RtlumeSignalTrace: $command failed", e)
            null
        }

    /** Must run under a read action. A caret just past an identifier counts as being on it. */
    private fun positionAtCaret(document: Document, offset: Int): Position =
        getLsp4jPosition(document, effectiveOffset(document.charsSequence, offset))

    /**
     * The offset actually queried: [offset] clamped into `0..text.length` (the document may have shrunk between the
     * EDT read and this background use), stepped back one char when the caret sits just past an identifier.
     */
    internal fun effectiveOffset(text: CharSequence, offset: Int): Int {
        val o = offset.coerceIn(0, text.length)
        val onIdentifier = o < text.length && isIdentifierChar(text[o])
        val atEnd = o > 0 && isIdentifierChar(text[o - 1])
        return if (!onIdentifier && atEnd) o - 1 else o
    }

    private fun isIdentifierChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    /** Core flow, free of IDE state so tests can feed canned responses. [send] returns the raw `executeCommand` result. */
    internal fun traceWith(
        positionParams: Any,
        direction: RtlumeSignalTraceDirection,
        send: (command: String, arg: Any) -> Any?,
    ): RtlumeSignalTraceResult {
        val allPaths = parsePaths(send("slang.getInstances", positionParams)?.let { GSON.toJsonTree(it) })
        if (allPaths.isEmpty()) return RtlumeSignalTraceResult.NoSignal
        val queried = allPaths.take(MAX_TRACE_PATHS)
        val perPath = queried.map { path -> parseLocations(send(direction.command, path)?.let { GSON.toJsonTree(it) }) }
        return RtlumeSignalTraceResult.Found(allPaths, allPaths.size > MAX_TRACE_PATHS, dedupe(perPath))
    }

    /** `slang.getInstances` result: a JSON array of strings. Anything else (null, object, non-string items) yields no paths. */
    internal fun parsePaths(json: JsonElement?): List<String> {
        if (json == null || !json.isJsonArray) return emptyList()
        return json.asJsonArray.mapNotNull { item ->
            item.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        }.distinct()
    }

    /**
     * Cone result: `[{"path":..., "location":{"uri":..., "range":{"start":{"line","character"},"end":{...}}}}]`.
     * Entries with a missing or malformed location are skipped. Gson numbers are doubles, hence [toInt] on the way.
     */
    internal fun parseLocations(json: JsonElement?): List<Location> {
        if (json == null || !json.isJsonArray) return emptyList()
        return json.asJsonArray.mapNotNull { item ->
            runCatching {
                val loc = item.asJsonObject.getAsJsonObject("location")
                val uri = loc.getAsJsonPrimitive("uri").asString
                val range = loc.getAsJsonObject("range")
                fun pos(name: String): Position {
                    val p = range.getAsJsonObject(name)
                    return Position(p.getAsJsonPrimitive("line").asDouble.toInt(), p.getAsJsonPrimitive("character").asDouble.toInt())
                }
                Location(uri, Range(pos("start"), pos("end")))
            }.getOrElse {
                thisLogger().debug("RtlumeSignalTrace.parseLocations: skipping malformed entry $item", it)
                null
            }
        }
    }

    /**
     * Union keyed on `(uri, range)`, sorted by `(uri, start, end)` so the order does not depend on the server's
     * pointer-ordered `std::set` iteration.
     */
    internal fun dedupe(groups: List<List<Location>>): List<Location> {
        val seen = HashSet<Location>()
        val out = ArrayList<Location>()
        for (group in groups) for (loc in group) if (seen.add(loc)) out += loc
        return out.sortedWith(
            compareBy(
                { it.uri },
                { it.range.start.line },
                { it.range.start.character },
                { it.range.end.line },
                { it.range.end.character },
            ),
        )
    }
}
