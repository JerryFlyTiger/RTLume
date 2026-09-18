package dev.rtlume.run.waveform

import com.google.gson.JsonParser

/**
 * Pure computation of slang-server's effective `wcpCommand` (PLAN.md §4 M5c
 * spec 1), mirroring slang-server v0.3.0's own three-layer config merge
 * (`Config::fromFiles`, `~/Developer/slang-server` `src/Config.cpp:21-90`):
 * workspace (`.slang/server.json`) is loaded first, then user
 * (`~/.slang/server.json`), then local (`.slang/local/server.json`) - each
 * layered object's scalar fields overwrite whatever came before, so for a
 * scalar like `wcpCommand` the *last* file that sets it wins (local beats
 * user beats workspace).
 *
 * Deliberately takes raw, nullable file *text* rather than paths or a
 * [java.io.File]/[com.intellij.openapi.project.Project] - a pure function
 * that can be unit-tested with injected file contents (and, by the caller,
 * an injected home directory) without touching the real filesystem.
 */
object RtlumeWcpCommandResolver {

    /** slang-server's own default (`SlangServer.cpp:614-615`) when no layer sets `wcpCommand`. */
    const val DEFAULT_WCP_COMMAND = "surfer --wcp-initiate {}"

    /**
     * @param wcpCommand the merged `wcpCommand`, meaningful only when
     *   [unreadableConfigFile] is `null` - PLAN.md §4 M5c 第 1 輪冷讀 item 2's
     *   fail-safe: a layer that *exists but doesn't parse* means the true
     *   merged value is unknown (some later, unparseable layer could have
     *   overridden it), not "same as the previous layer".
     * @param unreadableConfigFile which of `.slang/server.json`,
     *   `~/.slang/server.json`, `.slang/local/server.json` slang-server's own
     *   yyjson parser (`ALLOW_COMMENTS | ALLOW_TRAILING_COMMAS`,
     *   `src/Config.cpp:16`) would likely still accept but Gson rejected -
     *   `null` if every present layer parsed.
     */
    data class Resolution(val wcpCommand: String, val unreadableConfigFile: String?)

    private const val WORKSPACE_CONFIG_PATH = ".slang/server.json"
    private const val USER_CONFIG_PATH = "~/.slang/server.json"
    private const val LOCAL_CONFIG_PATH = ".slang/local/server.json"

    private sealed class LayerResult {
        object NotSet : LayerResult()
        object Unreadable : LayerResult()
        data class Set(val value: String) : LayerResult()
    }

    /**
     * @param workspaceConfText contents of `.slang/server.json`, or `null` if it doesn't exist.
     * @param userConfText contents of `~/.slang/server.json`, or `null` if it doesn't exist.
     * @param localConfText contents of `.slang/local/server.json`, or `null` if it doesn't exist.
     */
    fun resolve(workspaceConfText: String?, userConfText: String?, localConfText: String?): Resolution {
        var command = DEFAULT_WCP_COMMAND
        val layers = listOf(
            WORKSPACE_CONFIG_PATH to workspaceConfText,
            USER_CONFIG_PATH to userConfText,
            LOCAL_CONFIG_PATH to localConfText,
        )
        for ((path, text) in layers) {
            when (val result = extractWcpCommand(text)) {
                is LayerResult.Set -> command = result.value
                LayerResult.Unreadable -> return Resolution(command, path)
                LayerResult.NotSet -> Unit
            }
        }
        return Resolution(command, null)
    }

    /**
     * [LayerResult.NotSet] for a missing/blank file, a missing `wcpCommand`
     * key, or a `wcpCommand` value that isn't a JSON string - all of which
     * mean "this layer doesn't override `wcpCommand`", matching
     * slang-server's own behavior of skipping a config file it can't read
     * (`Config.cpp:28-31`: logs and continues rather than failing the merge).
     *
     * [LayerResult.Unreadable] specifically for JSON that fails to *parse* -
     * e.g. a trailing comma, which Gson rejects but slang-server's yyjson
     * (`ALLOW_TRAILING_COMMAS`) would accept and read a real `wcpCommand`
     * from. Unlike a missing key or wrong-typed value (both of which
     * slang-server would also see as "not set"), a parse failure here means
     * we can't tell what slang-server actually read from this file, so the
     * merge can't safely continue past it.
     */
    private fun extractWcpCommand(text: String?): LayerResult {
        if (text.isNullOrBlank()) return LayerResult.NotSet
        val obj = try {
            JsonParser.parseString(text).asJsonObject
        } catch (e: Exception) {
            return LayerResult.Unreadable
        }
        val element = obj.get("wcpCommand") ?: return LayerResult.NotSet
        return if (element.isJsonPrimitive && element.asJsonPrimitive.isString) {
            LayerResult.Set(element.asString)
        } else {
            LayerResult.NotSet
        }
    }
}
