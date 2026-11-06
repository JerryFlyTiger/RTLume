package dev.rtlume.schematic.view

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.schematic.DotNodeInfo
import dev.rtlume.schematic.SchematicDot
import dev.rtlume.schematic.YosysSrc
import java.nio.charset.Charset
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Where a click on a diagram node goes. [line] and [column] are 0-based.
 * [column] is yosys's UTF-8 byte offset into the line, so it is not usable as an editor column: the caller converts
 * it to a character index with the text of that line, then opens `OpenFileDescriptor(project, file, offset)` at
 * line start + index. The `(line, column)` constructor takes a logical column, where a tab spans several columns.
 */
data class DiagramTarget(val path: Path, val line: Int, val column: Int)

/**
 * Source position of [info], or null when it has no parsable `src`. A relative path is resolved against
 * [workDirectory] (yosys ran there); of several `|`-joined positions the first parsable one is used.
 */
fun diagramTarget(info: DotNodeInfo, workDirectory: Path): DiagramTarget? {
    val loc = YosysSrc.parse(info.src ?: return null) ?: return null
    val path = try {
        workDirectory.resolve(Paths.get(loc.path)).normalize()
    } catch (e: InvalidPathException) {
        return null
    }
    return DiagramTarget(path, loc.startLine - 1, loc.startColumn - 1)
}

/**
 * Document offset of the 0-based [line] and byte offset [byteColumn] of [text] (what yosys's `src` means).
 * The column is counted in bytes of [charset] (UTF-8 for yosys), so it is walked character by character.
 * A column inside a multi-byte character lands before that character; one past the end of the line is cut to
 * the line end. A [line] past the last line (or negative) lands at the end of the text. Never throws.
 */
fun diagramOffset(text: CharSequence, line: Int, byteColumn: Int, charset: Charset = Charsets.UTF_8): Int {
    if (line < 0) return text.length
    var start = 0
    for (n in 0 until line) {
        val nl = indexOfNewline(text, start)
        if (nl < 0) return text.length
        start = if (text[nl] == '\r' && nl + 1 < text.length && text[nl + 1] == '\n') nl + 2 else nl + 1
    }
    val end = indexOfNewline(text, start).let { if (it < 0) text.length else it }
    var i = start
    var bytes = 0
    while (i < end && bytes < byteColumn) {
        val cp = Character.codePointAt(text, i)
        val chars = Character.charCount(cp)
        val len = byteLength(cp, charset)
        if (bytes + len > byteColumn) break
        bytes += len
        i += chars
    }
    return i
}

private fun indexOfNewline(text: CharSequence, from: Int): Int {
    for (i in from until text.length) if (text[i] == '\n' || text[i] == '\r') return i
    return -1
}

private fun byteLength(cp: Int, charset: Charset): Int = when {
    charset == Charsets.UTF_8 -> when {
        cp < 0x80 -> 1
        cp < 0x800 -> 2
        cp < 0x10000 -> 3
        else -> 4
    }
    else -> String(Character.toChars(cp)).toByteArray(charset).size
}

/**
 * Opens [target] in an editor. Safe from any thread: the file is looked up off the EDT, the navigation hops back.
 * A missing file or a directory raises a notification. The offset is computed from the document text, so a file in a non-UTF-8
 * charset is read through its own charset; a file with no document (binary) opens at offset 0.
 * The offset uses the in-memory Document, so unsaved edits shift the position; the diagram is a snapshot anyway.
 */
fun navigateToDiagramTarget(project: Project, target: DiagramTarget) {
    ApplicationManager.getApplication().executeOnPooledThread {
        if (project.isDisposed) return@executeOnPooledThread
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target.path)
        if (file == null || file.isDirectory) {
            ApplicationManager.getApplication().invokeLater({
                NotificationGroupManager.getInstance()
                    .getNotificationGroup(RtlumeLspNotifications.GROUP_ID)
                    .createNotification(
                        "Source file not found: ${StringUtil.escapeXmlEntities(target.path.toString())}",
                        NotificationType.WARNING,
                    )
                    .notify(project)
            }, { project.isDisposed })
            return@executeOnPooledThread
        }
        val offset = ReadAction.computeBlocking<Int, RuntimeException> {
            val doc = FileDocumentManager.getInstance().getDocument(file)
            if (doc == null) 0 else diagramOffset(doc.immutableCharSequence, target.line, target.column, file.charset)
        }
        ApplicationManager.getApplication().invokeLater({
            OpenFileDescriptor(project, file, offset).navigate(true)
        }, { project.isDisposed })
    }
}

/** Hover text: `name : type` for cells and instances, just the name otherwise. */
fun diagramTooltip(info: DotNodeInfo): String {
    val type = info.type ?: return info.name
    return "${info.name} : ${SchematicDot.prettyType(type)}"
}
