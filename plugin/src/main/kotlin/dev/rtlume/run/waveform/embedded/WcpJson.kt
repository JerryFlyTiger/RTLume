package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Pure Gson helpers for the WCP bridge: classify a message, read and rewrite
 * the `source` of `load` / `waveforms_loaded`. Shapes are from
 * survey-slang-wcp.md sections 3-5 and 8a.
 */
object WcpJson {

    /** slang -> viewer. */
    sealed class SlangMessage {
        data class Greeting(val version: String, val commands: List<String>) : SlangMessage()
        data class Command(val name: String) : SlangMessage()
        object Malformed : SlangMessage()
    }

    /** viewer -> slang. */
    sealed class ViewerMessage {
        object Greeting : ViewerMessage()
        object Response : ViewerMessage()
        object Error : ViewerMessage()
        data class Event(val name: String) : ViewerMessage()
        object Malformed : ViewerMessage()
    }

    /** The 16 commands Surfer's wasm build advertises (M31 measurement). */
    val SYNTHETIC_COMMANDS: List<String> = listOf(
        "add_variables", "set_viewport_to", "cursor_set", "reload", "add_scope", "add_items",
        "get_item_list", "set_item_color", "get_item_info", "clear_item", "focus_item", "clear",
        "load", "zoom_to_fit", "add_markers", "set_viewport_range_to",
    )

    /** The five commands slang-server's greeting check requires (`WcpClient.cpp:187-197`). */
    val REQUIRED_BY_SLANG: Set<String> = setOf("add_items", "get_item_list", "get_item_info", "focus_item", "load")

    val SYNTHETIC_GREETING: String = JsonObject().apply {
        addProperty("type", "greeting")
        addProperty("version", "0")
        add("commands", JsonArray().also { arr -> SYNTHETIC_COMMANDS.forEach { arr.add(it) } })
    }.toString()

    private fun parseObject(json: String): JsonObject? = try {
        val el = JsonParser.parseString(json)
        if (el.isJsonObject) el.asJsonObject else null
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.stringField(name: String): String? {
        val el: JsonElement = get(name) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }

    /** Never throws: any unexpected failure while reading the message is [SlangMessage.Malformed]. */
    fun classifySlang(json: String): SlangMessage = try {
        classifySlangUnguarded(json)
    } catch (e: Exception) {
        SlangMessage.Malformed
    }

    private fun classifySlangUnguarded(json: String): SlangMessage {
        val obj = parseObject(json) ?: return SlangMessage.Malformed
        return when (obj.stringField("type")) {
            "greeting" -> {
                val version = obj.stringField("version") ?: return SlangMessage.Malformed
                val cmds = obj.get("commands")
                if (cmds == null || !cmds.isJsonArray) return SlangMessage.Malformed
                val names = cmds.asJsonArray.mapNotNull {
                    if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else null
                }
                SlangMessage.Greeting(version, names)
            }
            "command" -> obj.stringField("command")?.let { SlangMessage.Command(it) } ?: SlangMessage.Malformed
            else -> SlangMessage.Malformed
        }
    }

    /** Never throws: any unexpected failure while reading the message is [ViewerMessage.Malformed]. */
    fun classifyViewer(json: String): ViewerMessage = try {
        classifyViewerUnguarded(json)
    } catch (e: Exception) {
        ViewerMessage.Malformed
    }

    private fun classifyViewerUnguarded(json: String): ViewerMessage {
        val obj = parseObject(json) ?: return ViewerMessage.Malformed
        return when (obj.stringField("type")) {
            "greeting" -> ViewerMessage.Greeting
            "response" -> ViewerMessage.Response
            "error" -> ViewerMessage.Error
            "event" -> obj.stringField("event")?.let { ViewerMessage.Event(it) } ?: ViewerMessage.Malformed
            else -> ViewerMessage.Malformed
        }
    }

    /** `source` of a `load` command, or null if [json] is not a `load` with a string `source`. */
    fun loadSource(json: String): String? = try {
        val obj = parseObject(json)
        if (obj == null || obj.stringField("type") != "command" || obj.stringField("command") != "load") null
        else obj.stringField("source")
    } catch (e: Exception) {
        null
    }

    /** `source` of a `waveforms_loaded` event, or null if [json] is not one with a string `source`. */
    fun waveformsLoadedSource(json: String): String? = try {
        val obj = parseObject(json)
        if (obj == null || obj.stringField("type") != "event" || obj.stringField("event") != "waveforms_loaded") null
        else obj.stringField("source")
    } catch (e: Exception) {
        null
    }

    /** [json] with only `source` replaced; null if [json] is not a `load` with a string `source`. */
    fun rewriteLoadSource(json: String, newSource: String): String? = try {
        if (loadSource(json) == null) null else replaceSource(json, newSource)
    } catch (e: Exception) {
        null
    }

    /** [json] with only `source` replaced; null if [json] is not a `waveforms_loaded` with a string `source`. */
    fun rewriteWaveformsLoadedSource(json: String, newSource: String): String? = try {
        if (waveformsLoadedSource(json) == null) null else replaceSource(json, newSource)
    } catch (e: Exception) {
        null
    }

    private fun replaceSource(json: String, newSource: String): String? {
        val obj = parseObject(json) ?: return null
        obj.addProperty("source", newSource)
        return obj.toString()
    }
}
