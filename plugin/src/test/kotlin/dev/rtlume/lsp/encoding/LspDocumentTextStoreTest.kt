package dev.rtlume.lsp.encoding

import java.io.File
import java.nio.file.Files
import junit.framework.TestCase

/** [LspDocumentTextStore] URI normalisation and the guarded disk fallback; no server needed. */
class LspDocumentTextStoreTest : TestCase() {
    private lateinit var root: File

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("rtlume-store-").toFile()
    }

    override fun tearDown() {
        try {
            root.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun text(store: LspDocumentTextStore, uri: String) = store.textFor(uri, null)?.text

    fun testEncodedOpenIsFoundByDecodedCjkUri() {
        val store = LspDocumentTextStore()
        store.open("file:///Users/x/%E5%8F%B0%E5%A4%A7/a.sv", 1, "encoded-open")
        assertEquals("encoded-open", text(store, "file:///Users/x/台大/a.sv"))
    }

    fun testDecodedCjkOpenIsFoundByEncodedUri() {
        val store = LspDocumentTextStore()
        store.open("file:///Users/x/台大/a.sv", 1, "decoded-open")
        assertEquals("decoded-open", text(store, "file:///Users/x/%E5%8F%B0%E5%A4%A7/a.sv"))
    }

    fun testSpaceAndSlashAndLocalhostShapesAllMapToOneKey() {
        val store = LspDocumentTextStore()
        store.open("file:///Users/x/my dir/a.sv", 1, "shape")
        for (uri in listOf(
            "file:///Users/x/my%20dir/a.sv",
            "file:/Users/x/my dir/a.sv",
            "file:/Users/x/my%20dir/a.sv",
            "file://localhost/Users/x/my%20dir/a.sv",
            "FILE://LOCALHOST/Users/x/my dir/a.sv",
        )) {
            assertEquals("shape $uri must hit the same key", "shape", text(store, uri))
        }
    }

    fun testCloseWithOtherShapeRemovesDocument() {
        val store = LspDocumentTextStore()
        store.open("file:///nonexistent-rtlume/台大/a.sv", 1, "x")
        store.close("file:///nonexistent-rtlume/%E5%8F%B0%E5%A4%A7/a.sv")
        assertNull(text(store, "file:///nonexistent-rtlume/台大/a.sv"))
    }

    fun testRemoteAuthorityAndOtherSchemesAreNotLocalFiles() {
        val store = LspDocumentTextStore()
        val f = File(root, "r.sv").apply { writeText("remote") }
        assertNull(text(store, "file://otherhost" + f.path))
        assertNull(text(store, "untitled:" + f.path))
    }

    fun testInvalidPercentSequenceIsKeptLiterally() {
        val store = LspDocumentTextStore()
        val f = File(root, "100%zz and 50%.sv").apply { writeText("literal-percent") }
        assertEquals("literal-percent", text(store, "file://" + f.path))
        assertEquals("literal-percent", text(store, "file://" + root.path + "/100%zz%20and%2050%.sv"))
    }

    fun testUnopenedFileUnderCjkAndSpaceDirectoryIsReadFromDiskViaDecodedUri() {
        val dir = File(root, "台大 目錄").apply { mkdirs() }
        val f = File(dir, "a.sv").apply { writeText("溫度 disk", Charsets.UTF_8) }
        val store = LspDocumentTextStore()
        assertEquals("溫度 disk", text(store, "file://" + f.path))
        val encoded = "file://" + root.path + "/%E5%8F%B0%E5%A4%A7%20%E7%9B%AE%E9%8C%84/a.sv"
        assertEquals("溫度 disk", text(store, encoded))
    }

    fun testFileOverEightMiBIsNotReadAndYieldsNull() {
        val f = File(root, "big.sv")
        f.outputStream().use { out ->
            val chunk = ByteArray(1024 * 1024) { 'a'.code.toByte() }
            repeat(8) { out.write(chunk) }
            out.write('b'.code)
        }
        val store = LspDocumentTextStore()
        assertNull(text(store, "file://" + f.path))
    }

    fun testFileExactlyAtEightMiBIsStillRead() {
        val f = File(root, "edge.sv")
        f.outputStream().use { out ->
            val chunk = ByteArray(1024 * 1024) { 'a'.code.toByte() }
            repeat(8) { out.write(chunk) }
        }
        val store = LspDocumentTextStore()
        assertEquals(8 * 1024 * 1024, text(store, "file://" + f.path)?.length)
    }

    fun testInvalidUtf8FileYieldsNullInsteadOfReplacementCharacters() {
        val f = File(root, "latin1.sv").apply { writeBytes(byteArrayOf('a'.code.toByte(), 0xE9.toByte(), 'b'.code.toByte())) }
        val store = LspDocumentTextStore()
        assertNull(text(store, "file://" + f.path))
    }

    fun testEmojiDirectoryDecodedAndEncodedFormsShareOneKey() {
        val decoded = "file:///x/😀/a.sv"
        val encoded = "file:///x/%F0%9F%98%80/a.sv"
        val a = LspDocumentTextStore()
        a.open(decoded, 1, "via-decoded")
        assertEquals("via-decoded", text(a, encoded))
        val b = LspDocumentTextStore()
        b.open(encoded, 1, "via-encoded")
        assertEquals("via-encoded", text(b, decoded))
        // raw emoji next to a percent escape: percentDecode runs and must keep the surrogate pair intact
        val mixed = "file:///x/😀/a%2Esv"
        assertEquals("via-decoded", text(a, mixed))
        assertEquals("via-encoded", text(b, mixed))
        // surrogate pair at the very end of the URI
        b.open("file:///x/a.%F0%9F%98%80", 1, "tail-emoji")
        assertEquals("tail-emoji", text(b, "file:///x/a%2E😀"))
    }

    fun testTrailingPercentShapes() {
        val store = LspDocumentTextStore()
        for (tail in listOf("a%", "a%4")) {
            store.open("file:///x/$tail", 1, "t-$tail")
            assertEquals("t-$tail", text(store, "file:///x/$tail"))
        }
        // `%4` is not decoded into something else: it must not alias the plain name
        assertNull(text(store, "file:///x/a"))
        store.open("file:///x/a%41", 1, "decoded-A")
        assertEquals("decoded-A", text(store, "file:///x/aA"))
        assertEquals("decoded-A", text(store, "file:///x/a%41"))
    }
}
