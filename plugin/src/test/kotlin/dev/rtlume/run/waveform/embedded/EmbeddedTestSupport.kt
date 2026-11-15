package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Temp-dir helpers for the pure JUnit tests in this package. */
object EmbeddedTestSupport {

    fun fixtureIndex(): String =
        EmbeddedTestSupport::class.java.getResourceAsStream("/surfer-fixture/index.html")!!
            .use { String(it.readAllBytes(), Charsets.UTF_8) }

    /** Writes a valid dist (fixture index plus tiny fake js and wasm) into [dir]. */
    fun writeDist(dir: Path, index: String = fixtureIndex()) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("index.html"), index)
        Files.write(dir.resolve("surfer.js"), "export default 1;".toByteArray())
        Files.write(dir.resolve("surfer_bg.wasm"), byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
    }

    /** Deletes [dir] recursively (symlinks are removed, not followed) and fails if it still exists. */
    fun deleteAndAssertGone(dir: Path) {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: Path, exc: java.io.IOException?): FileVisitResult {
                    Files.delete(d)
                    return FileVisitResult.CONTINUE
                }
            })
        }
        TestCase.assertFalse("temp dir still exists: $dir", Files.exists(dir, LinkOption.NOFOLLOW_LINKS))
    }
}
