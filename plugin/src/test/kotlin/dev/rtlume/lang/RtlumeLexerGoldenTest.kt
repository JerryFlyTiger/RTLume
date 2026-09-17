package dev.rtlume.lang

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Golden-file token dumps for representative `.sv`/`.v` inputs
 * (PLAN.md §4 M1). A missing `.txt` baseline is a test failure by default --
 * NOT silently bootstrapped -- so an accidentally-untracked or deleted
 * golden file doesn't quietly start passing again with whatever the current
 * (possibly buggy) lexer output happens to be (review item 7).
 *
 * To add a new golden file or intentionally re-pin one after a reviewed
 * lexer change, regenerate explicitly with:
 *   RTLUME_UPDATE_GOLDEN=true ./gradlew :plugin:test --tests '*RtlumeLexerGoldenTest*'
 * and then inspect the resulting `.txt` diff by hand before committing it.
 *
 * Only the env var is supported (not a -D system property): Gradle's test
 * JVM is forked, and a system property set on the Gradle invocation isn't
 * automatically forwarded into that fork, while environment variables are
 * inherited by default.
 */
class RtlumeLexerGoldenTest {
    private val testDataDir = File("src/test/testData/lexer")
    private val updateGolden = System.getenv("RTLUME_UPDATE_GOLDEN") == "true"

    private fun lexerFor(file: File) = if (file.extension == "sv" || file.extension == "svh") {
        RtlumeLexer(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT)
    } else {
        RtlumeLexer(RtlumeKeywords.VERILOG_DEFAULT)
    }

    @Test
    fun `golden token dumps`() {
        val sources = testDataDir.listFiles { f -> f.extension == "sv" || f.extension == "v" }
            ?.sortedBy { it.name } ?: emptyList()
        check(sources.isNotEmpty()) { "no testData found under $testDataDir" }

        for (source in sources) {
            val text = source.readText()
            val actual = dumpTokens(lexerFor(source), text)
            val goldenFile = File(source.parentFile, "${source.name}.txt")
            if (updateGolden) {
                goldenFile.writeText(actual)
            } else {
                check(goldenFile.exists()) {
                    "missing golden baseline ${goldenFile.path} for ${source.name}; rerun with " +
                        "RTLUME_UPDATE_GOLDEN=true to generate it, then inspect the diff by hand before committing"
                }
            }
            assertEquals("golden mismatch for ${source.name}", goldenFile.readText(), actual)

            // Every golden input is also a restart-consistency and
            // contiguous-coverage fixture "for free".
            assertContiguousNonEmptyTokens(lexerFor(source), text)
            assertRestartConsistency({ lexerFor(source) }, text)

            // define_and_strings.sv ends inside a deliberately unterminated
            // block comment that runs to EOF -- excluded from the
            // state-returns-to-0 check by assertFinalLexicalStateIsZeroForPlainNewlineEnding
            // itself (see its doc comment), no special-casing needed here.
            assertFinalLexicalStateIsZeroForPlainNewlineEnding({ lexerFor(source) }, text)
        }
    }
}
