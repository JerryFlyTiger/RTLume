package dev.rtlume.project

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import dev.rtlume.lsp.RtlumeLspNotifications
import java.nio.charset.StandardCharsets

private val GSON = GsonBuilder().setPrettyPrinting().create()

/**
 * Writes RTLume's personal defines into `.slang/local/server.json`'s `flags`
 * field (PLAN.md §4 M3a spec 3). Never touches `.slang/server.json` - that
 * file is team-shared config the user owns.
 *
 * Writes through the VFS (not `java.nio` directly) so the platform's own
 * `LspFileListener` sees the change and forwards it as
 * `workspace/didChangeWatchedFiles` the same way it would for any other
 * edit to a watched file - slang-server does not watch files itself (PLAN.md
 * §4 M3 開工前偵察: "server 自己不監看檔案").
 */
object RtlumePersonalDefinesWriter {

    const val RELATIVE_PATH = ".slang/local/server.json"

    /**
     * @return `true` if the write succeeded (including "nothing to write
     * changed"), `false` if it was skipped because the existing file's JSON
     * couldn't be parsed (PLAN.md §4 M3a spec 3: "JSON 解析失敗就不寫，跳錯誤通知")
     * or there is no project root to resolve `.slang/local/` against.
     */
    fun write(project: Project): Boolean {
        val root = RtlumeProjectPaths.projectRoot(project) ?: return false
        val settings = RtlumeProjectSettings.getInstance(project)

        return WriteAction.computeAndWait<Boolean, RuntimeException> {
            val localDir = VfsUtil.createDirectoryIfMissing(root, ".slang/local")
            val file = localDir.findChild("server.json") ?: localDir.createChildData(this, "server.json")

            val existingText = String(file.contentsToByteArray(), StandardCharsets.UTF_8)
            val obj: JsonObject = if (existingText.isBlank()) {
                JsonObject()
            } else {
                try {
                    JsonParser.parseString(existingText).asJsonObject
                } catch (e: Exception) {
                    RtlumeLspNotifications.notifyPersonalDefinesWriteFailed(project, e.message ?: e.toString())
                    return@computeAndWait false
                }
            }

            // "flags" being present but not a string (a number, an array,
            // ...) is just as much an unparseable file as invalid JSON
            // syntax (item 4): silently treating it as "" would blow away
            // whatever the user actually put there instead of leaving it
            // alone, so this takes the same not-write-plus-notify path as
            // the JSON parse failure above rather than defaulting to "".
            val flagsElement = obj.get("flags")
            val existingFlags = when {
                flagsElement == null -> ""
                flagsElement.isJsonPrimitive && flagsElement.asJsonPrimitive.isString -> flagsElement.asString
                else -> {
                    RtlumeLspNotifications.notifyPersonalDefinesWriteFailed(project, "\"flags\" is not a string")
                    return@computeAndWait false
                }
            }
            val newFlags = rewriteDefineFlags(existingFlags, settings.writtenDefineFlags, settings.defines)
            obj.add("flags", JsonPrimitive(newFlags))

            file.setBinaryContent(GSON.toJson(obj).toByteArray(StandardCharsets.UTF_8))
            settings.writtenDefineFlags = settings.defines.map(::defineToFlagToken)
            true
        }
    }
}
