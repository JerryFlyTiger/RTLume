package dev.rtlume.lang

import org.junit.Test
import kotlin.random.Random

/**
 * Fuzz-ish robustness test (PLAN.md §4 M1): lex a few thousand random short
 * strings drawn from a Verilog-ish alphabet and assert termination, no
 * exceptions, contiguous non-empty coverage, and correct restart.
 */
class RtlumeLexerFuzzTest {
    private val alphabet = (
        "abcxzXZ01289_$`'\"\\ \t\n(){}[]/*.,;:+-<>=!|&^~?@#%" +
            "logicwiremodulebeginendifelsecasedefault"
        ).toCharArray()

    @Test
    fun `random verilog-ish strings never crash and always terminate`() {
        val random = Random(42)
        repeat(3000) { i ->
            val length = random.nextInt(0, 40)
            val text = buildString {
                repeat(length) { append(alphabet[random.nextInt(alphabet.size)]) }
            }
            val defaultVersion = if (i % 2 == 0) RtlumeKeywords.SYSTEM_VERILOG_DEFAULT else RtlumeKeywords.VERILOG_DEFAULT
            try {
                assertContiguousNonEmptyTokens(RtlumeLexer(defaultVersion), text)
                assertRestartConsistency({ RtlumeLexer(defaultVersion) }, text)
            } catch (e: Throwable) {
                throw AssertionError("failed on input #$i: ${text.replace("\n", "\\n")}", e)
            }
        }
    }
}
