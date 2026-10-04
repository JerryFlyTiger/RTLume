package dev.rtlume.lsp.encoding

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.Logger

/**
 * One transcoding session between the IDE (UTF-16 columns) and slang-server v0.3.0 (UTF-8 byte
 * columns, no `positionEncoding`). Feed each complete JSON-RPC body through [clientToServer] (IDE to
 * server) or [serverToClient]; the return value is what to forward (the SAME array when nothing changed).
 *
 * Until the initialize response arrives messages pass through. If that response carries
 * `capabilities.positionEncoding` with value `"utf-16"` the session disables itself for good (upstream
 * fixed it); an unsupported value (`"utf-32"`, a non-string) also disables it, with a warning, because
 * positions may then be wrong. `"utf-8"`, an absent field and a JSON `null` keep it enabled (positions
 * really are bytes). With `"utf-8"` the initialize response's `positionEncoding: "utf-8"` is forwarded to
 * the IDE as is; the platform does not read that field today, and if it ever converts by itself based on
 * it, positions would be converted twice. While enabled it rewrites `textDocumentSync` to Full so the
 * IDE only sends whole-document `didChange`s. An incremental (ranged) `didChange` while enabled is a contract violation: it throws
 * [IllegalStateException] and the owning process wrapper kills the server. Threads: the two methods may run on different threads.
 *
 * Objects owned by Darkfield (the `darkfield-lsp` proxy mixes them into slang-server's responses) are
 * skipped in both directions, together with everything under them: a diagnostic whose `source` is
 * `"darkfield"` and a completion item whose `data.darkfield` is JSON `true`. Their positions are already
 * UTF-16, so converting them would corrupt them.
 */
class LspPositionTranscoder(private val store: LspDocumentTextStore = LspDocumentTextStore()) {
    private enum class State { UNKNOWN, ENABLED, DISABLED }

    @Volatile private var state = State.UNKNOWN
    private val lock = Any()
    private var initializeId: String? = null
    private val clientRequests = boundedMap()
    private val serverRequests = boundedMap()
    @Volatile private var warnedParse = false

    /** True once the initialize response enabled conversion. */
    val isEnabled: Boolean get() = state == State.ENABLED
    val isDisabled: Boolean get() = state == State.DISABLED

    private class Ctx(val uri: String?, val version: Int?)

    fun clientToServer(body: ByteArray): ByteArray {
        if (state == State.DISABLED) return body
        val msg = parse(body) ?: return body
        val method = msg.stringField("method")
        val id = msg.get("id")?.takeIf { it.isJsonPrimitive }?.let { idKey(it.asJsonPrimitive) }
        if (state == State.UNKNOWN) {
            if (method == "initialize" && id != null) synchronized(lock) { initializeId = id }
            return body
        }
        var changed = false
        if (method != null) {
            val params = msg.get("params")
            val pObj = params?.takeIf { it.isJsonObject }?.asJsonObject
            when (method) {
                "textDocument/didOpen" -> {
                    val td = pObj?.objectField("textDocument")
                    val uri = td?.stringField("uri")
                    val text = td?.stringField("text")
                    if (uri != null && text != null) store.open(uri, td.intField("version"), text)
                }
                "textDocument/didChange" -> changed = handleDidChange(pObj)
                "textDocument/didClose" ->
                    pObj?.objectField("textDocument")?.stringField("uri")?.let { store.close(it) }
                "\$/cancelRequest" -> pObj?.get("id")?.takeIf { it.isJsonPrimitive }?.let {
                    synchronized(lock) { clientRequests.remove(idKey(it.asJsonPrimitive)) }
                }
                "initialize" -> {}
                else -> {
                    if (id != null) {
                        textDocUri(pObj)?.let { synchronized(lock) { clientRequests[id] = it } }
                    }
                    if (params != null) changed = convert(params, Ctx(null, null), true)
                }
            }
        } else if (id != null && msg.has("result")) {
            val uri = synchronized(lock) { serverRequests.remove(id) }
            changed = convert(msg.get("result"), Ctx(uri, null), true)
        }
        return if (changed) serialize(msg) else body
    }

    fun serverToClient(body: ByteArray): ByteArray {
        if (state == State.DISABLED) return body
        val msg = parse(body) ?: return body
        val method = msg.stringField("method")
        val id = msg.get("id")?.takeIf { it.isJsonPrimitive }?.let { idKey(it.asJsonPrimitive) }
        if (state == State.UNKNOWN) {
            if (method == null && id != null && id == synchronized(lock) { initializeId }) {
                return handleInitializeResponse(msg, body)
            }
            return body
        }
        var changed = false
        if (method != null) {
            val params = msg.get("params")
            if (method == "\$/cancelRequest") {
                params?.takeIf { it.isJsonObject }?.asJsonObject?.get("id")?.takeIf { it.isJsonPrimitive }?.let {
                    synchronized(lock) { serverRequests.remove(idKey(it.asJsonPrimitive)) }
                }
            } else {
                if (id != null) {
                    textDocUri(params?.takeIf { it.isJsonObject }?.asJsonObject)?.let {
                        synchronized(lock) { serverRequests[id] = it }
                    }
                }
                if (params != null) changed = convert(params, Ctx(null, null), false)
            }
        } else if (id != null && (msg.has("result") || msg.has("error"))) {
            val uri = synchronized(lock) { clientRequests.remove(id) }
            if (msg.has("result")) changed = convert(msg.get("result"), Ctx(uri, null), false)
        }
        return if (changed) serialize(msg) else body
    }

    private fun handleInitializeResponse(msg: JsonObject, body: ByteArray): ByteArray {
        val caps = msg.get("result")?.takeIf { it.isJsonObject }?.asJsonObject?.get("capabilities")
            ?.takeIf { it.isJsonObject }?.asJsonObject
        if (caps == null) return body // error response or odd shape: keep waiting, pass through
        // JSON null counts as an absent field.
        val enc = caps.get("positionEncoding")?.takeIf { !it.isJsonNull }
        if (enc != null) {
            val value = enc.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (value != "utf-8") {
                state = State.DISABLED
                if (value == "utf-16") {
                    LOG.info("server declares positionEncoding utf-16; position transcoding disabled")
                } else {
                    LOG.warn("server declares unsupported positionEncoding $enc; position transcoding disabled, positions may be wrong")
                }
                return body
            }
        }
        state = State.ENABLED
        val info = msg.get("result").asJsonObject.objectField("serverInfo")
        val serverName = info?.stringField("name")?.trim()
        val serverVersion = info?.stringField("version")?.trim()
        LOG.info(
            "position transcoding enabled (UTF-16 <-> UTF-8 bytes)" +
                (if (serverName != null) " for $serverName" + (if (serverVersion != null) " $serverVersion" else "") else ""),
        )
        var changed = false
        val sync = caps.get("textDocumentSync")
        if (sync != null && sync.isJsonPrimitive && sync.asJsonPrimitive.isNumber && sync.asString == "2") {
            caps.add("textDocumentSync", JsonPrimitive(1))
            changed = true
        } else if (sync != null && sync.isJsonObject) {
            val change = sync.asJsonObject.get("change")
            if (change != null && change.isJsonPrimitive && change.asJsonPrimitive.isNumber && change.asString == "2") {
                sync.asJsonObject.add("change", JsonPrimitive(1))
                changed = true
            }
        }
        return if (changed) serialize(msg) else body
    }

    /**
     * Tracks full-text changes. The server was told Full sync (see [handleInitializeResponse]), so a
     * change carrying a `range` means that downgrade did not take effect; there is no safe way to
     * continue (the server's copy of the document and ours would drift), so this throws and the
     * caller ([LspTranscodingProcess]) logs and kills the server. Always returns false: nothing is edited.
     */
    private fun handleDidChange(params: JsonObject?): Boolean {
        val td = params?.objectField("textDocument") ?: return false
        val uri = td.stringField("uri") ?: return false
        val version = td.intField("version")
        val changes = params.get("contentChanges")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        var latest: String? = null
        for (ch in changes) {
            if (!ch.isJsonObject) continue
            val co = ch.asJsonObject
            if (co.get("range")?.takeIf { it.isJsonObject } != null) {
                throw IllegalStateException(
                    "server was switched to Full text sync but received an incremental didChange " +
                        "(contentChange with a range) for $uri",
                )
            }
            latest = co.stringField("text") ?: continue
        }
        if (latest != null) store.change(uri, version, latest)
        return false
    }

    /**
     * Converts every `{line, character}` under [el], except inside Darkfield-owned objects (see [isDarkfieldOwned]), which are left as is. Returns true if any value changed.
     * [toByte] true: UTF-16 to byte (client to server); false: byte to UTF-16.
     */
    private fun walk(el: JsonElement?, ctx: Ctx, toByte: Boolean, depth: Int, skipped: MutableSet<String>): Boolean {
        if (el == null || depth > MAX_DEPTH) return false
        if (el.isJsonArray) {
            var changed = false
            for (x in el.asJsonArray) if (walk(x, ctx, toByte, depth + 1, skipped)) changed = true
            return changed
        }
        if (!el.isJsonObject) return false
        val obj = el.asJsonObject
        if (isDarkfieldOwned(obj)) return false
        var changed = false

        var own = ctx
        val uri = obj.stringField("uri")
        if (uri != null) {
            own = Ctx(uri, obj.intField("version") ?: if (uri == ctx.uri) ctx.version else null)
        } else {
            val td = obj.get("textDocument")?.takeIf { it.isJsonObject }?.asJsonObject
            val tdUri = td?.stringField("uri")
            if (tdUri != null) own = Ctx(tdUri, td.intField("version"))
        }

        val line = obj.intField("line")
        val character = obj.intField("character")
        if (line != null && character != null && own.uri != null) {
            val text = store.textFor(own.uri, own.version)
            val lineText = text?.lineAt(line)
            if (lineText == null) {
                skipped.add(if (text == null) "no document text: ${own.uri}" else "line $line out of range: ${own.uri}")
            } else {
                val conv = if (toByte) LspColumns.utf16ToUtf8Col(lineText, character)
                else LspColumns.utf8ToUtf16Col(lineText, character)
                if (conv != character) {
                    obj.add("character", JsonPrimitive(conv))
                    changed = true
                }
            }
        }

        if (line != null && character != null && own.uri == null) skipped.add("no URI context")

        val targetUri = obj.stringField("targetUri")
        for ((k, v) in obj.entrySet().toList()) {
            val childCtx = when {
                targetUri != null && (k == "targetRange" || k == "targetSelectionRange") -> Ctx(targetUri, null)
                k == "changes" && v.isJsonObject -> {
                    // WorkspaceEdit.changes: map key is the URI
                    for ((u, edits) in v.asJsonObject.entrySet()) {
                        if (walk(edits, Ctx(u, null), toByte, depth + 2, skipped)) changed = true
                    }
                    continue
                }
                else -> own
            }
            if (walk(v, childCtx, toByte, depth + 1, skipped)) changed = true
        }
        return changed
    }

    /** True for a Darkfield diagnostic (`source` is `"darkfield"`) or completion item (`data.darkfield` is JSON `true`). */
    private fun isDarkfieldOwned(obj: JsonObject): Boolean {
        if (obj.stringField("source") == DARKFIELD) return true
        val flag = obj.objectField("data")?.get(DARKFIELD)
        return flag != null && flag.isJsonPrimitive && flag.asJsonPrimitive.isBoolean && flag.asBoolean
    }

    /** Walks [el] and logs once (debug) when positions were skipped (no document text, line out of range, or no URI context). */
    private fun convert(el: JsonElement?, ctx: Ctx, toByte: Boolean): Boolean {
        val skipped = LinkedHashSet<String>()
        val changed = walk(el, ctx, toByte, 0, skipped)
        if (skipped.isNotEmpty()) LOG.debug("positions left unconverted: $skipped")
        return changed
    }

    private fun parse(body: ByteArray): JsonObject? {
        try {
            val el = JsonParser.parseString(String(body, Charsets.UTF_8))
            if (el.isJsonObject) return el.asJsonObject
        } catch (_: Exception) {
        }
        if (!warnedParse) {
            warnedParse = true
            LOG.warn("LSP message is not a JSON object; forwarded unchanged (logged once)")
        }
        return null
    }

    private fun serialize(msg: JsonObject): ByteArray = GSON.toJson(msg).toByteArray(Charsets.UTF_8)

    private fun textDocUri(params: JsonObject?): String? =
        params?.get("textDocument")?.takeIf { it.isJsonObject }?.asJsonObject?.stringField("uri")

    private fun idKey(p: JsonPrimitive): String = (if (p.isString) "s:" else "n:") + p.asString

    private fun JsonObject.objectField(name: String): JsonObject? =
        get(name)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.stringField(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.intField(name: String): Int? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()

    private fun boundedMap(): LinkedHashMap<String, String> = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_PENDING
    }

    companion object {
        private val LOG = Logger.getInstance(LspPositionTranscoder::class.java)
        private val GSON: Gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
        private const val MAX_PENDING = 1024
        private const val MAX_DEPTH = 64
        private const val DARKFIELD = "darkfield"
    }
}
