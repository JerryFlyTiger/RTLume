package dev.rtlume.lsp.encoding

import com.intellij.openapi.diagnostic.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Immutable document text with line lookup. Line breaks follow slang-server:
 * `\n`, `\r\n`, `\r` (and `\n\r`) each end one line
 * (`external/slang/source/text/SourceManager.cpp:991-996`, the line-offset scan).
 */
class LspDocumentText(val text: String) {
    private val starts: IntArray
    private val ends: IntArray

    init {
        val s = ArrayList<Int>()
        val e = ArrayList<Int>()
        s.add(0)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '\n' || c == '\r') {
                e.add(i)
                val o = if (i + 1 < n && (text[i + 1] == '\n' || text[i + 1] == '\r') && text[i + 1] != c) text[i + 1] else null
                i += if (o != null) 2 else 1
                s.add(i)
            } else {
                i++
            }
        }
        e.add(n)
        starts = s.toIntArray()
        ends = e.toIntArray()
    }

    val lineCount: Int get() = starts.size

    /** The line without terminator, or null when [line] is out of range. */
    fun lineAt(line: Int): String? =
        if (line < 0 || line >= starts.size) null else text.substring(starts[line], ends[line])
}

/**
 * Thread-safe record of document texts for the position transcoder (the two stream directions call
 * from different threads). Open documents keep their last [maxVersions] versions; unopened `file:`
 * URIs are read from disk and cached by path + mtime + size (LRU, [diskCacheSize] files). Disk files
 * larger than 8 MiB, or not strictly valid UTF-8, are not read: [textFor] returns null and the caller
 * leaves positions unconverted.
 */
class LspDocumentTextStore(
    private val maxVersions: Int = 4,
    private val diskCacheSize: Int = 64,
) {
    private class Versioned(val version: Int?, val doc: LspDocumentText)
    private class DiskEntry(val mtime: Long, val size: Long, val doc: LspDocumentText)

    private val lock = Any()
    private val open = HashMap<String, ArrayList<Versioned>>()
    private val disk = object : LinkedHashMap<String, DiskEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DiskEntry>?): Boolean =
            size > diskCacheSize
    }

    fun open(uri: String, version: Int?, text: String) {
        synchronized(lock) {
            open[key(uri)] = arrayListOf(Versioned(version, LspDocumentText(text)))
        }
    }

    /** Full-text replacement (or the result of applying incremental changes). */
    fun change(uri: String, version: Int?, text: String) {
        synchronized(lock) {
            val list = open.getOrPut(key(uri)) { ArrayList() }
            list.add(Versioned(version, LspDocumentText(text)))
            while (list.size > maxVersions) list.removeAt(0)
        }
    }

    fun close(uri: String) {
        synchronized(lock) { open.remove(key(uri)) }
    }

    /**
     * Text for [uri]: the open version equal to [version] when given and still kept, else the latest
     * open text, else the file on disk. Null when nothing is available (caller passes through).
     */
    fun textFor(uri: String, version: Int?): LspDocumentText? {
        val k = key(uri)
        synchronized(lock) {
            val list = open[k]
            if (list != null && list.isNotEmpty()) {
                if (version != null) list.lastOrNull { it.version == version }?.let { return it.doc }
                return list.last().doc
            }
        }
        return readDisk(uri, k)
    }

    private fun readDisk(uri: String, k: String): LspDocumentText? {
        val file = fileOf(uri) ?: return null
        try {
            if (!file.isFile) return null
            val mtime = file.lastModified()
            val size = file.length()
            if (size > MAX_DISK_BYTES) {
                LOG.debug("not converting positions for $file: $size bytes exceeds the $MAX_DISK_BYTES byte limit")
                return null
            }
            synchronized(lock) {
                val e = disk[k]
                if (e != null && e.mtime == mtime && e.size == size) return e.doc
            }
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(file.readBytes()))
                    .toString()
            } catch (e: CharacterCodingException) {
                LOG.debug("not converting positions for $file: not valid UTF-8", e)
                return null
            }
            val doc = LspDocumentText(text)
            synchronized(lock) { disk[k] = DiskEntry(mtime, size, doc) }
            return doc
        } catch (_: Exception) {
            return null
        }
    }

    private fun key(uri: String): String = pathOf(uri) ?: uri

    private fun fileOf(uri: String): File? = pathOf(uri)?.let { File(it) }

    private companion object {
        val LOG = Logger.getInstance(LspDocumentTextStore::class.java)
        const val MAX_DISK_BYTES = 8L * 1024 * 1024

        /**
         * Lenient `file:` URI to path (macOS / Linux). slang-server sends URIs in decoded form (raw
         * non-ASCII, raw spaces) while the IDE sends them percent-encoded, and `java.net.URI` rejects the
         * former, so both shapes are normalised here to the same path. Null for other schemes or a
         * non-local authority.
         */
        fun pathOf(uri: String): String? {
            if (!uri.regionMatches(0, "file:", 0, 5, ignoreCase = true)) return null
            var rest = uri.substring(5)
            if (rest.startsWith("//")) {
                val slash = rest.indexOf('/', 2).let { if (it < 0) rest.length else it }
                val authority = rest.substring(2, slash)
                if (authority.isNotEmpty() && !authority.equals("localhost", ignoreCase = true)) return null
                rest = rest.substring(slash)
            }
            return File(percentDecode(rest)).path
        }

        /** `%XX` as UTF-8 bytes; a `%` not followed by two hex digits stays as is. */
        fun percentDecode(s: String): String {
            if ('%' !in s) return s
            val out = ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                val hi = if (c == '%' && i + 2 < s.length) Character.digit(s[i + 1], 16) else -1
                val lo = if (hi >= 0) Character.digit(s[i + 2], 16) else -1
                if (hi >= 0 && lo >= 0) {
                    out.write(hi * 16 + lo)
                    i += 3
                } else {
                    val end = if (Character.isHighSurrogate(c) && i + 1 < s.length) i + 2 else i + 1
                    out.write(s.substring(i, end).toByteArray(Charsets.UTF_8))
                    i = end
                }
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
