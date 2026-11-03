package dev.rtlume.run.cocotb

import dev.rtlume.run.cocotb.RtlumeCocotbEvent.Output
import dev.rtlume.run.cocotb.RtlumeCocotbEvent.SuiteFinished
import dev.rtlume.run.cocotb.RtlumeCocotbEvent.SuiteStarted
import dev.rtlume.run.cocotb.RtlumeCocotbEvent.TestFailed
import dev.rtlume.run.cocotb.RtlumeCocotbEvent.TestPassed
import dev.rtlume.run.cocotb.RtlumeCocotbEvent.TestSkipped
import dev.rtlume.run.cocotb.RtlumeCocotbEvent.TestStarted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [RtlumeCocotbLogParser]. Fixtures under `resources/cocotb/` are
 * real cocotb 2.1.0 output (see CAPTURE.md); a few cases feed single lines.
 */
class RtlumeCocotbLogParserTest {

    private fun fixture(name: String): List<String> {
        val stream = javaClass.getResourceAsStream("/cocotb/$name.txt") ?: throw AssertionError("no fixture $name")
        return stream.use { String(it.readAllBytes(), Charsets.UTF_8) }.lines()
    }

    private fun parse(lines: List<String>): List<RtlumeCocotbEvent> {
        val parser = RtlumeCocotbLogParser()
        return lines.flatMap { parser.feed(it) } + parser.finish()
    }

    /** Events without [Output], so the sequence of suites and tests reads on its own. */
    private fun results(name: String) = parse(fixture(name)).filter { it !is Output }

    private fun failed(events: List<RtlumeCocotbEvent>, name: String) =
        events.filterIsInstance<TestFailed>().single { it.name == name }

    @Test
    fun passAndFail() {
        val events = results("pass-fail")
        assertEquals(
            listOf(SuiteStarted("test_dff"), TestStarted("test_dff", "passes"), TestPassed("test_dff", "passes"), TestStarted("test_dff", "fails")),
            events.take(4),
        )
        val fail = failed(events, "fails")
        assertEquals("AssertionError: q should be 1", fail.message.lines().first())
        assertTrue(fail.details, fail.details.startsWith("Traceback (most recent call last):"))
        assertTrue(fail.details, fail.details.contains("""line 17, in fails"""))
        assertTrue(fail.details, fail.details.contains("assert Logic('0') == 1"))
        assertEquals(SuiteFinished("test_dff"), events.last())
        assertEquals(6, events.size)
    }

    @Test
    fun failedWithoutMessageTakesLastTracebackLine() {
        val fail = failed(results("variants"), "errors")
        assertEquals("ValueError: boom", fail.message)
        assertTrue(fail.details.endsWith("ValueError: boom"))
        assertTrue(fail.details.lines().none { it.startsWith(" ".repeat(20)) && it.contains("Traceback") })
    }

    @Test
    fun allOutcomeVariants() {
        val events = results("variants")
        val outcomes = events.filter { it is TestPassed || it is TestFailed || it is TestSkipped }
            .map { e ->
                when (e) {
                    is TestPassed -> e.name to "passed"
                    is TestFailed -> e.name to "failed"
                    is TestSkipped -> e.name to "skipped"
                    else -> throw AssertionError()
                }
            }
        assertEquals(
            listOf(
                "passes" to "passed", "fails" to "failed", "skipped" to "skipped", "xfail_ok" to "passed",
                "xfail_bad" to "failed", "chatty" to "passed", "errors" to "failed",
            ),
            outcomes,
        )
        assertEquals("passed but we expected a failure", failed(events, "xfail_bad").message)
        assertEquals("", failed(events, "xfail_bad").details)
    }

    @Test
    fun skippedTestHasStartlessEvent() {
        val events = results("variants")
        val skipped = events.indexOf(TestSkipped("test_dff", "skipped", ""))
        assertTrue(skipped > 0)
        assertTrue(events.none { it is TestStarted && it.name == "skipped" })
    }

    @Test
    fun xfailTracebackIsOutputNotDetails() {
        val events = parse(fixture("variants"))
        val passed = events.indexOf(TestPassed("test_dff", "xfail_ok"))
        val next = events[passed + 1]
        assertTrue(next.toString(), next is Output && next.text.endsWith("Traceback (most recent call last):"))
        assertTrue(events.filterIsInstance<TestFailed>().none { it.name == "xfail_ok" })
    }

    @Test
    fun userOutputBetweenStartAndResult() {
        val events = parse(fixture("variants"))
        val chatty = events.indexOf(TestStarted("test_dff", "chatty"))
        val done = events.indexOf(TestPassed("test_dff", "chatty"))
        val between = events.subList(chatty + 1, done)
        assertEquals(
            listOf("plain print line", "dut logger line", "another print after the clock"),
            between.map { (it as Output).text.let { t -> if (t.contains("dut logger line")) "dut logger line" else t } },
        )
    }

    @Test
    fun printAfterFailedRecordDoesNotJoinDetails() {
        val head = "   10.00ns WARNING  cocotb.regression                  "
        val pad = " ".repeat(head.length)
        val lines = listOf(
            "${head}t.m.x failed",
            "${pad}Traceback (most recent call last):",
            "${pad}AssertionError: nope",
            "print after the failure",
        )
        val p = RtlumeCocotbLogParser()
        val events = lines.flatMap { p.feed(it) }
        val fail = events.filterIsInstance<TestFailed>().single()
        assertEquals("t.m", fail.module)
        assertEquals("x", fail.name)
        assertEquals("Traceback (most recent call last):\nAssertionError: nope", fail.details)
        assertEquals(Output("print after the failure"), events.last())
    }

    @Test
    fun blankLineInsideDetailsStays() {
        val p = RtlumeCocotbLogParser()
        val head = "   10.00ns WARNING  cocotb.regression                  "
        val pad = " ".repeat(head.length)
        val events = listOf(
            "${head}a.b failed: msg",
            "${pad}line one",
            "",
            "${pad}line two",
        ).flatMap { p.feed(it) } + p.finish()
        assertEquals("line one\n\nline two", events.filterIsInstance<TestFailed>().single().details)
        assertEquals("msg", events.filterIsInstance<TestFailed>().single().message)
    }

    @Test
    fun twoModulesAndDottedModule() {
        val events = results("two-modules")
        val structure = events.filter { it is SuiteStarted || it is SuiteFinished }
        assertEquals(
            listOf(
                SuiteStarted("test_dff"), SuiteFinished("test_dff"),
                SuiteStarted("tests.test_sub"), SuiteFinished("tests.test_sub"),
            ),
            structure,
        )
        assertTrue(events.contains(TestPassed("tests.test_sub", "sub_pass")))
        assertEquals("sub failed", failed(events, "sub_fail").message.removePrefix("AssertionError: "))
        // the old suite closes before the new one opens, after the last test of the old one
        assertTrue(events.indexOf(SuiteFinished("test_dff")) < events.indexOf(TestStarted("tests.test_sub", "sub_pass")))
        assertTrue(events.indexOf(TestFailed("test_dff", "errors", "ValueError: boom", failed(events, "errors").details)) <
            events.indexOf(SuiteFinished("test_dff")))
    }

    @Test
    fun ansiOutputGivesSameEventsAsPlain() {
        assertEquals(results("variants").size, results("ansi").size)
        val plain = results("variants").filterIsInstance<TestFailed>().map { it.name to it.message }
        val ansi = results("ansi").filterIsInstance<TestFailed>().map { it.name to it.message }
        assertEquals(plain, ansi)
        assertTrue(fixture("ansi").any { it.contains('\u001B') })
        // Output keeps the line as it came in; only recognising works on the stripped text
        assertTrue(parse(fixture("ansi")).any { it is Output && it.text.contains('\u001B') })
    }

    @Test
    fun fullLogFormatPrefix() {
        val full = results("full-format")
        val reduced = results("variants")
        assertEquals(reduced.size, full.size)
        assertEquals(
            reduced.filterIsInstance<TestFailed>().map { it.name to it.message },
            full.filterIsInstance<TestFailed>().map { it.name to it.message },
        )
        assertTrue(failed(full, "fails").details.startsWith("Traceback (most recent call last):"))
    }

    @Test
    fun simulatorExitsMidTest() {
        val events = results("sim-exit")
        assertEquals(
            listOf(
                SuiteStarted("test_exit"), TestStarted("test_exit", "before"), TestPassed("test_exit", "before"),
                TestStarted("test_exit", "dies"),
                TestFailed("test_exit", "dies", "simulator exited before the test finished", "simulator exited before the test finished"),
                SuiteFinished("test_exit"),
            ),
            events,
        )
    }

    @Test
    fun finishWithNothingOpenIsEmpty() {
        assertEquals(emptyList<RtlumeCocotbEvent>(), RtlumeCocotbLogParser().finish())
    }

    @Test
    fun otherLinesAreOutput() {
        val p = RtlumeCocotbLogParser()
        val line = "     0.00ns INFO     cocotb.regression                  Running tests"
        assertEquals(listOf(Output(line)), p.feed(line))
        val other = "     0.00ns INFO     cocotb.initialize                  running a.b (1/1)"
        assertEquals(listOf(Output(other)), p.feed(other))
    }

    @Test
    fun initializationFailure() {
        val p = RtlumeCocotbLogParser()
        val head = "     0.00ns ERROR    cocotb.regression                  "
        val pad = " ".repeat(head.length)
        val events = listOf(
            "${head}Failed to initialize m.t! (1/2)",
            "${pad}Traceback (most recent call last):",
            "${pad}TypeError: bad args",
        ).flatMap { p.feed(it) } + p.finish()
        assertEquals(
            listOf(
                SuiteStarted("m"), TestStarted("m", "t"),
                TestFailed("m", "t", "TypeError: bad args", "Traceback (most recent call last):\nTypeError: bad args"),
                SuiteFinished("m"),
            ),
            events,
        )
    }

    @Test
    fun skipWithReasonAndXfailedStatus() {
        val p = RtlumeCocotbLogParser()
        val events = listOf(
            "     0.00ns INFO     cocotb.regression                  skipping m.t: no reason today",
            "     0.00ns INFO     cocotb.regression                  m.u xfailed: failed as expected (result was AssertionError)",
        ).flatMap { p.feed(it) }
        assertTrue(events.contains(TestSkipped("m", "t", "no reason today")))
        assertTrue(events.contains(TestPassed("m", "u")))
    }

    @Test
    fun fullnameSplitsAtLastDot() {
        val p = RtlumeCocotbLogParser()
        val events = p.feed("     0.00ns INFO     cocotb.regression                  running a.b.c.d (1/1)")
        assertEquals(listOf(SuiteStarted("a.b.c"), TestStarted("a.b.c", "d")), events)
    }

    @Test
    fun skipAfterRunningHasSingleEndEvent() {
        val events = results("skip-midway")
        assertEquals(
            listOf(
                SuiteStarted("test_skip"),
                TestStarted("test_skip", "before"), TestPassed("test_skip", "before"),
                TestStarted("test_skip", "skips_midway"), TestSkipped("test_skip", "skips_midway", "not today"),
                TestStarted("test_skip", "after"), TestPassed("test_skip", "after"),
                SuiteFinished("test_skip"),
            ),
            events,
        )
    }

    @Test
    fun skipAfterRunningOfAnotherTestFailsTheOpenOne() {
        val p = RtlumeCocotbLogParser()
        val events = listOf(
            "     0.00ns INFO     cocotb.regression                  running m.a (1/2)",
            "     0.00ns INFO     cocotb.regression                  skipping m.b (2/2)",
        ).flatMap { p.feed(it) }
        assertEquals(
            listOf(
                SuiteStarted("m"), TestStarted("m", "a"),
                TestFailed("m", "a", RtlumeCocotbLogParser.UNFINISHED, RtlumeCocotbLogParser.UNFINISHED),
                TestSkipped("m", "b", ""),
            ),
            events,
        )
    }

    @Test
    fun longSimTimeKeepsTraceback() {
        val fail = failed(results("long-sim-time"), "long_fail")
        assertEquals("AssertionError: late failure", fail.message)
        assertTrue(fail.details, fail.details.startsWith("Traceback (most recent call last):"))
        assertTrue(fail.details, fail.details.contains("assert False"))
    }

    @Test
    fun longSimTimeSyntheticTracebackWithoutMessage() {
        val p = RtlumeCocotbLogParser()
        val pad = " ".repeat(56)
        val events = listOf(
            "1000000.00ns WARNING  cocotb.regression                  m.t failed",
            "${pad}Traceback (most recent call last):",
            "${pad}ValueError: x",
        ).flatMap { p.feed(it) } + p.finish()
        val fail = events.filterIsInstance<TestFailed>().single()
        assertEquals("Traceback (most recent call last):\nValueError: x", fail.details)
    }

    @Test(timeout = 2000)
    fun longDigitRunBeforeTimeIsLinear() {
        val line = "9".repeat(50_000) + " tail"
        assertEquals(listOf(Output(line)), RtlumeCocotbLogParser().feed(line))
    }

    @Test
    fun glueEndingInDigitsBeforeWideTimeIsReadAsTime() {
        val head = "100000.00ns WARNING  cocotb.regression                  "
        val pad = " ".repeat(head.length)
        val p = RtlumeCocotbLogParser()
        val events = listOf(
            "7${head}m.t failed",
            "${pad}Traceback (most recent call last):",
            "${pad}ValueError: x",
        ).flatMap { p.feed(it) } + p.finish()
        assertEquals(listOf(SuiteStarted("m"), TestStarted("m", "t")), events.take(2))
        assertEquals("Traceback (most recent call last):\nValueError: x", events.filterIsInstance<TestFailed>().single().details)
        assertTrue(events.none { it is Output })
    }

    private fun line(text: String) = "     0.00ns INFO     cocotb.regression                  $text"

    private fun feedAll(vararg lines: String): List<RtlumeCocotbEvent> {
        val p = RtlumeCocotbLogParser()
        return lines.flatMap { p.feed(it) }
    }

    @Test
    fun namesWithSpacesInStartSkipAndInitFailedLines() {
        assertEquals(
            listOf(SuiteStarted("m"), TestStarted("m", "t/x=two words")),
            feedAll(line("running m.t/x=two words (1/1)")),
        )
        assertEquals(
            listOf(SuiteStarted("m"), TestSkipped("m", "t/x=two words", "")),
            feedAll(line("skipping m.t/x=two words (1/2)")),
        )
        assertEquals(
            listOf(SuiteStarted("m"), TestSkipped("m", "t/x=two words", "why")),
            feedAll(line("skipping m.t/x=two words: why")),
        )
        val init = feedAll(line("Failed to initialize m.t/x=two words! (1/2)"))
        assertEquals(listOf(SuiteStarted("m"), TestStarted("m", "t/x=two words")), init)
    }

    @Test
    fun skipAfterRunningOfAnotherModuleFailsTheOpenOneBeforeLeavingItsSuite() {
        val u = RtlumeCocotbLogParser.UNFINISHED
        assertEquals(
            listOf(
                SuiteStarted("a"), TestStarted("a", "x"), TestFailed("a", "x", u, u), SuiteFinished("a"),
                SuiteStarted("b"), TestSkipped("b", "y", ""),
            ),
            feedAll(line("running a.x (1/2)"), line("skipping b.y (2/2)")),
        )
    }

    @Test
    fun skipWithoutReasonLosesItsTrailingSpace() {
        assertEquals(
            listOf(SuiteStarted("m"), TestStarted("m", "t"), TestSkipped("m", "t", "")),
            feedAll(line("running m.t (1/1)"), line("skipping m.t:")),
        )
        assertEquals(listOf(SuiteStarted("m"), TestSkipped("m", "t", "")), feedAll(line("skipping m.t: ")))
    }

    @Test
    fun skipIsTheFirstEventOfItsModule() {
        assertEquals(listOf(SuiteStarted("m"), TestSkipped("m", "b", "")), feedAll(line("skipping m.b (1/1)")))
    }

    @Test
    fun runningWhileAnotherTestIsOpenFailsTheOpenOne() {
        val u = RtlumeCocotbLogParser.UNFINISHED
        assertEquals(
            listOf(SuiteStarted("m"), TestStarted("m", "a"), TestFailed("m", "a", u, u), TestStarted("m", "b")),
            feedAll(line("running m.a (1/2)"), line("running m.b (2/2)")),
        )
    }

    @Test
    fun resultOfAnotherTestFailsTheOpenOne() {
        val u = RtlumeCocotbLogParser.UNFINISHED
        assertEquals(
            listOf(
                SuiteStarted("m"), TestStarted("m", "a"), TestFailed("m", "a", u, u),
                TestStarted("m", "b"), TestPassed("m", "b"),
            ),
            feedAll(line("running m.a (1/2)"), line("m.b passed")),
        )
    }

    @Test
    fun failedWithoutAnyContinuationHasPlaceholderMessage() {
        val p = RtlumeCocotbLogParser()
        val events = p.feed(line("m.t failed")) + p.finish()
        assertEquals(
            listOf(SuiteStarted("m"), TestStarted("m", "t"), TestFailed("m", "t", "failed", ""), SuiteFinished("m")),
            events,
        )
    }

    @Test
    fun twoByteAnsiCodeIsRemoved() {
        assertEquals(
            listOf(SuiteStarted("m"), TestStarted("m", "t")),
            feedAll("\u001BM" + line("running m.t (1/1)")),
        )
    }

    @Test
    fun outputKeepsAnsiCodes() {
        val colored = "\u001B[31mred\u001B[0m text"
        assertEquals(listOf(Output(colored)), feedAll(colored))
        val record = "\u001B[32m" + line("hello") + "\u001B[0m"
        assertEquals(listOf(Output(record)), feedAll(record))
        val glued = "\u001B[33m..\u001B[0m" + line("running m.t (1/1)")
        assertEquals(
            // a code right at the join belongs to the glued side (its reset must not be lost)
            listOf(Output("\u001B[33m..\u001B[0m"), SuiteStarted("m"), TestStarted("m", "t")),
            feedAll(glued),
        )
        // several codes in front of the join, one of them two bytes, more at the join
        val many = "\u001B[1m\u001B[33m..\u001BM\u001B[0m" + line("running m.t (1/1)")
        assertEquals(
            listOf(Output("\u001B[1m\u001B[33m..\u001BM\u001B[0m"), SuiteStarted("m"), TestStarted("m", "t")),
            feedAll(many),
        )
        // the record side of an unrecognised record is the record only
        val other = "\u001B[33m..\u001B[0m" + line("Running tests")
        assertEquals(
            listOf(Output("\u001B[33m..\u001B[0m"), Output(line("Running tests"))),
            feedAll(other),
        )
    }

    /** Continuation line of a failed `line(...)` record. */
    private fun cont(text: String) = " ".repeat(line("").length) + text

    private fun failureOf(vararg continuation: String): TestFailed {
        val p = RtlumeCocotbLogParser()
        val events = p.feed(line("m.t failed")) + continuation.flatMap { p.feed(cont(it)) } + p.finish()
        return events.filterIsInstance<TestFailed>().single()
    }

    private val groupFrames = arrayOf(
        "  + Exception Group Traceback (most recent call last):",
        "  |   File \"t.py\", line 3, in t",
        "  |     raise G(\"x\", [A(), B()])",
    )

    @Test
    fun groupMessageDoesNotDependOnTheClassName() {
        val tail = arrayOf("  +-+---------------- 1 ----------------", "    | TypeError: b")
        assertEquals(
            "exceptiongroup.ExceptionGroup: x (2 sub-exceptions)",
            failureOf(*groupFrames, "  | exceptiongroup.ExceptionGroup: x (2 sub-exceptions)", *tail).message,
        )
        assertEquals("MyGroup: c (1 sub-exception)", failureOf(*groupFrames, "  | MyGroup: c (1 sub-exception)", *tail).message)
        assertEquals(
            "BaseExceptionGroup: b (1 sub-exception)",
            failureOf(*groupFrames, "  | BaseExceptionGroup: b (1 sub-exception)", *tail).message,
        )
    }

    @Test
    fun nestedGroupsTakeTheOuterOne() {
        assertEquals(
            "ExceptionGroup: outer (1 sub-exception)",
            failureOf(
                *groupFrames,
                "  | ExceptionGroup: outer (1 sub-exception)",
                "  +-+---------------- 1 ----------------",
                "    | ExceptionGroup: inner (1 sub-exception)",
                "    +-+---------------- 1 ----------------",
                "      | ValueError: v",
            ).message,
        )
    }

    @Test
    fun chainedGroupsTakeTheLastOne() {
        assertEquals(
            "ExceptionGroup: second (1 sub-exception)",
            failureOf(
                *groupFrames,
                "  | ExceptionGroup: first (1 sub-exception)",
                "  +-+---------------- 1 ----------------",
                "    | KeyError: k",
                "    +------------------------------------",
                "",
                "During handling of the above exception, another exception occurred:",
                "",
                *groupFrames,
                "  | ExceptionGroup: second (1 sub-exception)",
            ).message,
        )
    }

    @Test
    fun groupWithoutHeaderIsFoundFromTheFirstLine() {
        // cocotb's own `Multiple exceptions in test` is never raised: no header
        assertEquals(
            "ExceptionGroup: Multiple exceptions in test (2 sub-exceptions)",
            failureOf(
                "  | ExceptionGroup: Multiple exceptions in test (2 sub-exceptions)",
                "  +-+---------------- 1 ----------------",
                "    | Traceback (most recent call last):",
                "    |   File \"t.py\", line 3, in a",
                "    | AssertionError: q should be 1",
                "    +---------------- 2 ----------------",
                "    | KeyError: 'bg'",
                "    +------------------------------------",
            ).message,
        )
    }

    @Test
    fun multiLineGroupMessageTakesItsFirstLine() {
        assertEquals(
            "ExceptionGroup: first line",
            failureOf(*groupFrames, "  | ExceptionGroup: first line", "  | second line (1 sub-exception)", "  +-+---- 1 ----", "    | KeyError: k").message,
        )
    }

    @Test
    fun groupAsLastLinkOfAChainKeepsThePreviousLinksLine() {
        // `TaskManager.__aexit__` shape; pinned, not necessarily what a user would pick
        assertEquals(
            "ValueError: body failed",
            failureOf(
                "Traceback (most recent call last):",
                "  File \"t.py\", line 3, in t",
                "ValueError: body failed",
                "",
                "During handling of the above exception, another exception occurred:",
                "",
                *groupFrames,
                "  | ExceptionGroup: g (1 sub-exception)",
            ).message,
        )
    }

    @Test
    fun withoutGroupOrHeaderTheLastTextLineWithoutBoxDrawingWins() {
        assertEquals("boom", failureOf("boom", "+------------------------------------").message)
        assertEquals("msg", failureOf("    | msg", "    +----").message)
        assertEquals("last", failureOf("first", "last", "+----").message)
        assertEquals("msg", failureOf("first", "+ msg").message)
    }

    @Test
    fun chainedTracebacksTakeTheLineOfTheLastHeader() {
        assertEquals(
            "ValueError: outer",
            failureOf(
                "Traceback (most recent call last):",
                "  File \"t.py\", line 1, in t",
                "KeyError: 'inner'",
                "",
                "The above exception was the direct cause of the following exception:",
                "",
                "Traceback (most recent call last):",
                "  File \"t.py\", line 2, in t",
                "ValueError: outer",
            ).message,
        )
    }

    @Test
    fun singleLineExceptionWithoutHeaderIsTheMessage() {
        assertEquals("AssertionError: nope", failureOf("AssertionError: nope").message)
    }

    @Test
    fun extraFailureShapesFromRealOutput() {
        val events = results("extra-failures")
        val chained = failed(events, "chained")
        assertEquals("ValueError: outer", chained.message)
        assertEquals(2, chained.details.lines().count { it.startsWith("Traceback (most recent call last):") })
        val group = failed(events, "group")
        assertEquals("ExceptionGroup: several (2 sub-exceptions)", group.message)
        assertTrue(group.details, group.details.contains("| TypeError: b"))
        val hang = failed(events, "hangs")
        assertEquals("cocotb.triggers.SimTimeoutError", hang.message)
        assertEquals("cocotb.triggers.SimTimeoutError", hang.details)
        val init = failed(events, "bad_init")
        assertEquals("TypeError: bad_init() takes 0 positional arguments but 1 was given", init.message)
        assertEquals(
            listOf(
                SuiteStarted("test_extra"),
                TestStarted("test_extra", "chained"), TestFailed("test_extra", "chained", chained.message, chained.details),
                TestStarted("test_extra", "group"), TestFailed("test_extra", "group", group.message, group.details),
                TestStarted("test_extra", "hangs"), TestFailed("test_extra", "hangs", hang.message, hang.details),
                TestStarted("test_extra", "bad_init"), TestFailed("test_extra", "bad_init", init.message, init.details),
                TestStarted("test_extra", "last_ok"), TestPassed("test_extra", "last_ok"),
                SuiteFinished("test_extra"),
            ),
            events,
        )
    }

    @Test
    fun parametrizedNamesWithDotsAndSpaces() {
        val events = results("parametrized")
        val tests = events.filterIsInstance<TestStarted>()
        assertEquals(4, tests.size)
        assertEquals(
            listOf(
                "test_p/rate=1/label=plain", "test_p/rate=1/label=two words",
                "test_p/rate=1.5/label=plain", "test_p/rate=1.5/label=two words",
            ),
            tests.map { it.name },
        )
        assertTrue(tests.all { it.module == "test_param" })
        assertEquals(1, events.filterIsInstance<SuiteStarted>().size)
        assertEquals(listOf("test_p/rate=1/label=plain"), events.filterIsInstance<TestPassed>().map { it.name })
        val fails = events.filterIsInstance<TestFailed>()
        assertEquals(3, fails.size)
        assertEquals("AssertionError: bad rate", failed(events, "test_p/rate=1.5/label=two words").message)
        assertEquals("AssertionError: bad label", failed(events, "test_p/rate=1/label=two words").message)
    }

    @Test
    fun parametrizedNameWithDotInValue() {
        val p = RtlumeCocotbLogParser()
        val events = listOf(
            "     0.00ns INFO     cocotb.regression                  running m.t/rate=1.5 (1/1)",
            "     1.00ns INFO     cocotb.regression                  m.t/rate=1.5 passed",
        ).flatMap { p.feed(it) }
        assertEquals(listOf(SuiteStarted("m"), TestStarted("m", "t/rate=1.5"), TestPassed("m", "t/rate=1.5")), events)
    }

    @Test
    fun gluedProgressDotsBeforeRecord() {
        val events = parse(fixture("glued-output"))
        assertEquals(
            listOf(
                SuiteStarted("test_glue"),
                TestStarted("test_glue", "dots"), TestPassed("test_glue", "dots"),
                TestStarted("test_glue", "dots_fail"),
            ),
            events.filter { it !is Output }.take(4),
        )
        assertEquals("...", events.filterIsInstance<Output>().map { it.text }.first { it.startsWith(".") })
        val fail = failed(events, "dots_fail")
        assertEquals("AssertionError: dots fail", fail.message)
        assertTrue(fail.details, fail.details.startsWith("Traceback (most recent call last):"))
        assertTrue(events.filterIsInstance<Output>().any { it.text == ".." })
        assertEquals(1, events.filterIsInstance<TestFailed>().size)
    }
}
