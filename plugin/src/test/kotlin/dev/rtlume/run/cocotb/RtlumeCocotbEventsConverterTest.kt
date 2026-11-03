package dev.rtlume.run.cocotb

import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.testframework.sm.runner.GeneralTestEventsProcessor
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.TestProxyPrinterProvider
import com.intellij.execution.testframework.sm.runner.events.TestFailedEvent
import com.intellij.execution.testframework.sm.runner.events.TestFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestIgnoredEvent
import com.intellij.execution.testframework.sm.runner.events.TestOutputEvent
import com.intellij.execution.testframework.sm.runner.events.TestStartedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteStartedEvent
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import dev.rtlume.RtlumePlatformTestCase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/**
 * Tests for [RtlumeCocotbEventsConverter] (PLAN.md M22-B2b1). Fixtures are real cocotb 2.1.0
 * output. The converter gets them whole lines at a time and in slices of 7 characters; both must
 * give the same calls. A recording [GeneralTestEventsProcessor] takes the place of the platform's.
 */
class RtlumeCocotbEventsConverterTest : RtlumePlatformTestCase() {

    /** Calls as text, in order: `suite+ m`, `test+ n`, `out n: text`, `uncaptured: text`, `fail n: msg`... */
    private open class Recorder(project: Project) : GeneralTestEventsProcessor(project, "cocotb", SMTestProxy.SMRootTestProxy()) {
        val calls = mutableListOf<String>()
        /** Text and `Key` of every [onUncapturedOutput]; text and stdout flag of every [onTestOutput]. */
        val uncapturedKeys = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Key<*>>>())
        val outFlags = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val console = StringBuilder()

        @Synchronized private fun add(call: String) { calls += call }

        override fun onStartTesting() = add("start")
        override fun onTestsCountInSuite(count: Int) = add("count")
        override fun onTestStarted(event: TestStartedEvent) = add("test+ ${event.name} @${event.locationUrl}")
        override fun onTestFinished(event: TestFinishedEvent) = add("test- ${event.name}")
        override fun onTestFailure(event: TestFailedEvent) =
            add("fail ${event.name}: ${event.localizedFailureMessage} | ${event.stacktrace} | error=${event.isTestError}")
        override fun onTestIgnored(event: TestIgnoredEvent) = add("ignored ${event.name}: ${event.ignoreComment}")
        override fun onTestOutput(event: TestOutputEvent) {
            synchronized(this) { console.append(event.text) }
            outFlags += event.text to event.outputType.let { it === ProcessOutputTypes.STDOUT }
            add("out ${event.name}: ${event.text}")
        }
        override fun onSuiteStarted(event: TestSuiteStartedEvent) = add("suite+ ${event.name} @${event.locationUrl}")
        override fun onSuiteFinished(event: TestSuiteFinishedEvent) = add("suite- ${event.name}")
        override fun onUncapturedOutput(text: String, outputType: Key<*>) {
            synchronized(this) { console.append(text) }
            uncapturedKeys += text to outputType
            add("uncaptured: $text")
        }
        override fun onError(localizedMessage: String, stackTrace: String?, isCritical: Boolean) = add("error")
        override fun onTestsReporterAttached() = Unit
        override fun setPrinterProvider(printerProvider: TestProxyPrinterProvider) = Unit
        override fun onFinishTesting() = add("finish")

        /** Calls that are not console text. */
        fun structure() = calls.filterNot { it.startsWith("out ") || it.startsWith("uncaptured") }
    }

    private companion object {
        val ESC = Regex("""\u001B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])""")
    }

    private fun fixtureText(name: String): String {
        val stream = javaClass.getResourceAsStream("/cocotb/$name.txt") ?: throw AssertionError("no fixture $name")
        return stream.use { String(it.readAllBytes(), Charsets.UTF_8) }
    }

    private fun lineSlices(text: String) = text.split(Regex("(?<=\n)")).filter { it.isNotEmpty() }
    private fun charSlices(text: String, n: Int) = text.chunked(n)

    private fun run(chunks: List<String>, key: Key<*> = ProcessOutputTypes.STDOUT): Recorder {
        val recorder = Recorder(project)
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(recorder)
        converter.startTesting()
        for (chunk in chunks) converter.process(chunk, key)
        converter.flushBufferOnProcessTermination(0)
        converter.finishTesting()
        return recorder
    }

    private fun runFixture(name: String): Pair<Recorder, Recorder> {
        val text = fixtureText(name)
        return run(lineSlices(text)) to run(charSlices(text, 7))
    }

    fun testEveryFixtureReachesTheConsoleExactlyOnceWhateverTheSlicing() {
        for (name in listOf("pass-fail", "skip-midway", "parametrized", "two-modules", "glued-output", "sim-exit", "extra-failures", "ansi", "variants", "full-format", "long-sim-time")) {
            val expected = ESC.replace(fixtureText(name), "")
            val (byLine, bySlice) = runFixture(name)
            assertEquals("$name by line", expected, byLine.console.toString())
            assertEquals("$name by 7 characters", expected, bySlice.console.toString())
            assertEquals("$name: slicing changes the calls", byLine.calls, bySlice.calls)
            assertEquals("$name: start first", "start", byLine.calls.first())
            assertEquals("$name: finish last", "finish", byLine.calls.last())
            assertEquals("$name: finish once", 1, byLine.calls.count { it == "finish" })
        }
    }

    fun testPassAndFailTreeAndOwnership() {
        val (rec, _) = runFixture("pass-fail")
        val s = rec.structure()
        assertEquals(
            listOf("start", "suite+ test_dff @cocotb://test_dff", "test+ passes @cocotb://test_dff/passes", "test- passes", "test+ fails @cocotb://test_dff/fails"),
            s.take(5),
        )
        val failure = s.single { it.startsWith("fail ") }
        assertTrue(failure, failure.startsWith("fail fails: AssertionError: q should be 1 | Traceback (most recent call last):"))
        assertTrue(failure, failure.endsWith("error=false"))
        assertEquals(listOf("test- fails", "suite- test_dff", "finish"), s.takeLast(3))
        // the running line and the passed line belong to the test; the passed line is before test-
        val c = rec.calls
        val started = c.indexOfFirst { it.startsWith("test+ passes") }
        val runLine = c.indexOfFirst { it.startsWith("out passes:") && it.contains("running test_dff.passes") }
        val passedLine = c.indexOfFirst { it.startsWith("out passes:") && it.contains("test_dff.passes passed") }
        val finished = c.indexOf("test- passes")
        assertTrue("$started $runLine $passedLine $finished", started < runLine && runLine < passedLine && passedLine < finished)
        // the failed line and the traceback belong to the failing test, before the failure
        val failedLine = c.indexOfFirst { it.startsWith("out fails:") && it.contains("test_dff.fails failed") }
        val failIdx = c.indexOfFirst { it.startsWith("fail ") }
        assertTrue("$failedLine $failIdx", c.indexOf("test+ fails @cocotb://test_dff/fails") < failedLine && failedLine < failIdx)
        assertTrue(c.any { it.startsWith("out fails:") && it.contains("Traceback") })
        // the summary table and the make error come after the last test: not that test's output
        val lastFinished = c.indexOfLast { it.startsWith("test- ") }
        assertTrue(c.drop(lastFinished + 1).none { it.startsWith("out ") })
        assertTrue(c.any { it.startsWith("uncaptured:") && it.contains("TESTS=2 PASS=1 FAIL=1") })
        assertTrue(c.last { it.startsWith("uncaptured:") || it.startsWith("out ") }.startsWith("uncaptured: make: *** [results.xml] Error 1"))
        // preamble is before any test: uncaptured
        assertTrue(c.first { it.startsWith("uncaptured") || it.startsWith("out") }.startsWith("uncaptured: rm -f results.xml"))
    }

    fun testSkipMidwayIsIgnoredNotFailed() {
        val s = runFixture("skip-midway").first.structure()
        val i = s.indexOf("test+ skips_midway @cocotb://test_skip/skips_midway")
        assertEquals(listOf("ignored skips_midway: not today", "test- skips_midway"), s.subList(i + 1, i + 3))
        assertTrue(s.none { it.startsWith("fail ") })
    }

    fun testSkippedWithoutRunningLineGetsAStartAndItsLine() {
        val s = runFixture("two-modules").first
        val i = s.calls.indexOfFirst { it.startsWith("test+ skipped ") }
        assertTrue(i >= 0)
        assertTrue(s.calls[i + 1], s.calls[i + 1].startsWith("out skipped: ") && s.calls[i + 1].contains("skipping test_dff.skipped"))
        assertEquals("ignored skipped: ", s.calls[i + 2].substring(0, "ignored skipped: ".length))
        assertEquals("test- skipped", s.calls[i + 3])
    }

    fun testParametrizedNamesKeepTheSlash() {
        val s = runFixture("parametrized").first.structure()
        assertTrue(s.toString(), s.contains("suite+ test_param @cocotb://test_param"))
        assertTrue(s.toString(), s.contains("test+ test_p/rate=1.5/label=two words @cocotb://test_param/test_p/rate=1.5/label=two words"))
    }

    fun testTwoModulesTwoSuites() {
        val s = runFixture("two-modules").first.structure()
        val suites = s.filter { it.startsWith("suite") }
        assertEquals(4, suites.size)
        assertEquals(suites.size / 2, suites.count { it.startsWith("suite+") })
        // suite- of the first module is before suite+ of the second
        assertTrue(suites[1].startsWith("suite- ") && suites[2].startsWith("suite+ "))
    }

    fun testGluedOutputPrefixBelongsToThePreviousOpenTestAndLinesJoinUp() {
        val rec = runFixture("glued-output").first
        val expected = ESC.replace(fixtureText("glued-output"), "")
        assertEquals(expected, rec.console.toString())
        // "..." is glued in front of the passed line of dots: both belong to dots, in that order
        val c = rec.calls
        val glued = c.indexOfFirst { it.startsWith("out dots:") && it.contains("...") && !it.contains("regression") }
        val passed = c.indexOfFirst { it.startsWith("out dots:") && it.contains("test_glue.dots passed") }
        assertTrue("$glued $passed", glued in 0 until passed)
    }

    fun testSimulatorExitFailsTheOpenTestWithTheFixedMessage() {
        val s = runFixture("sim-exit").first.structure()
        val failure = s.single { it.startsWith("fail ") }
        assertTrue(failure, failure.startsWith("fail dies: ${RtlumeCocotbLogParser.UNFINISHED} |"))
        assertEquals("test- dies", s[s.indexOf(failure) + 1])
        assertEquals("finish", s.last())
    }

    fun testExtraFailuresFixture() {
        val s = runFixture("extra-failures").first.structure()
        assertEquals(5, s.count { it.startsWith("test+ ") })
        assertEquals(4, s.count { it.startsWith("fail ") })
        assertTrue(s.count { it.startsWith("test- ") } == 5)
    }

    fun testAnsiIsDecodedOrRemoved() {
        val text = "\u001B[31mred line\u001B[0m\n" +
            "  0.00ns INFO     cocotb.regression                  running m.t (1/1)\n" +
            "\u001B[32mgreen in test\u001B[0m\n" +
            "  1.00ns INFO     cocotb.regression                  m.t passed\n"
        val rec = run(lineSlices(text))
        assertFalse(rec.console.toString().contains('\u001B'))
        assertTrue(rec.calls.contains("out t: green in test\n"))
        assertTrue(rec.calls.toString(), rec.calls.contains("uncaptured: red line") || rec.calls.contains("uncaptured: red line\n"))
        assertEquals(ESC.replace(text, ""), rec.console.toString())
        // the colour is carried by the Key: not plain stdout, not stderr
        val redKey = rec.uncapturedKeys.first { it.first.startsWith("red line") }.second
        assertTrue("red line key: $redKey", redKey !== ProcessOutputTypes.STDOUT && redKey !== ProcessOutputTypes.STDERR)
    }

    fun testStderrTextStaysStderrInAndOutsideATest() {
        val running = "  0.00ns INFO     cocotb.regression                  running m.t (1/1)\n"
        val rec = Recorder(project)
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(rec)
        converter.process("err before\n", ProcessOutputTypes.STDERR)
        converter.process("out before\n", ProcessOutputTypes.STDOUT)
        converter.process(running, ProcessOutputTypes.STDOUT)
        converter.process("err in test\n", ProcessOutputTypes.STDERR)
        converter.process("out in test\n", ProcessOutputTypes.STDOUT)
        // A coloured stderr type (a stderr type with another name) is stderr too, not stdout.
        converter.process("red in test\n", ProcessOutputType("\u001B[31m", ProcessOutputTypes.STDERR as ProcessOutputType))
        converter.flushBufferOnProcessTermination(0)
        assertEquals(listOf("err before\n" to ProcessOutputTypes.STDERR, "out before\n" to ProcessOutputTypes.STDOUT), rec.uncapturedKeys.take(2))
        val flags = rec.outFlags.filter { it.first.endsWith("in test\n") }
        assertEquals(listOf("err in test\n" to false, "out in test\n" to true, "red in test\n" to false), flags)
    }

    fun testStdoutAndStderrKeepTheirOwnHalfLines() {
        val rec = Recorder(project)
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(rec)
        converter.process("out-1 ", ProcessOutputTypes.STDOUT)
        converter.process("err-1 ", ProcessOutputTypes.STDERR)
        converter.process("out-2\n", ProcessOutputTypes.STDOUT)
        converter.process("err-2\n", ProcessOutputTypes.STDERR)
        converter.flushBufferOnProcessTermination(0)
        assertEquals(listOf("out-1 out-2\n", "err-1 err-2\n"), rec.calls.map { it.removePrefix("uncaptured: ") })
    }

    fun testHalfLinesAtTheEndAreSentOnTermination() {
        val rec = run(listOf("make: *** No rule", " to make target 'x'.  Stop.", "\n", "tail without newline"))
        assertEquals("make: *** No rule to make target 'x'.  Stop.\ntail without newline", rec.console.toString())
    }

    fun testOnlyMakeErrorsStillFinish() {
        val text = "make: *** No rule to make target 'sim'.  Stop.\n"
        val rec = run(lineSlices(text), ProcessOutputTypes.STDERR)
        assertEquals(text, rec.console.toString())
        assertEquals(listOf("start", "finish"), rec.structure())
    }

    fun testCrLfLinesKeepTheirCarriageReturn() {
        val text = "plain\r\n  0.00ns INFO     cocotb.regression                  running m.t (1/1)\r\n  1.00ns INFO     cocotb.regression                  m.t passed\r\n"
        val rec = run(lineSlices(text))
        assertEquals(text, rec.console.toString())
        assertEquals(listOf("start", "suite+ m @cocotb://m", "test+ t @cocotb://m/t", "test- t", "suite- m", "finish"), rec.structure())
    }

    fun testFlushTwiceSendsTheEndOfTheRunOnce() {
        val rec = Recorder(project)
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(rec)
        converter.process("  0.00ns INFO     cocotb.regression                  running m.t (1/1)\n", ProcessOutputTypes.STDOUT)
        converter.flushBufferOnProcessTermination(1)
        converter.flushBufferOnProcessTermination(1)
        assertEquals(1, rec.calls.count { it.startsWith("fail ") })
        assertEquals(1, rec.calls.count { it == "suite- m" })
    }

    fun testTextAfterTheFlushIsOnlyTextNotTestEvents() {
        val running = "  0.00ns INFO     cocotb.regression                  running m.t (1/1)\n"
        val rec = Recorder(project)
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(rec)
        converter.process(running, ProcessOutputTypes.STDOUT)
        converter.flushBufferOnProcessTermination(0)
        val before = rec.structure()
        val late = "  5.00ns INFO     cocotb.regression                  running m.u (1/1)\n"
        converter.process(late, ProcessOutputTypes.STDOUT)
        converter.process("late half", ProcessOutputTypes.STDOUT)
        converter.flushBufferOnProcessTermination(0)
        assertEquals(before, rec.structure())
        // Pinned on purpose: the half line "late half" that arrives after the flush is dropped,
        // like all text after finishTesting (the platform does the same). It does not happen in practice.
        assertEquals(running + late, rec.console.toString())
        assertEquals(1, rec.calls.count { it.startsWith("test+ ") })
        assertEquals(late, rec.calls.last { it.startsWith("uncaptured") }.removePrefix("uncaptured: "))
    }

    /** A cocotb line at the end of the process without `\n`: its events come before the parser's `finish()`. */
    fun testCocotbHalfLineAtTheEndIsFedBeforeFinish() {
        val text = "  0.00ns INFO     cocotb.regression                  running m.t (1/1)\n" +
            "  1.00ns INFO     cocotb.regression                  m.t passed"
        val rec = run(listOf(text))
        assertEquals(listOf("start", "suite+ m @cocotb://m", "test+ t @cocotb://m/t", "test- t", "suite- m", "finish"), rec.structure())
        assertEquals(text, rec.console.toString())
    }

    /**
     * `finished` and `super` are in a `finally`: when a listener throws, the exception still
     * propagates (the platform then skips finishTesting), but a later flush or `process` does not
     * feed the parser again or repeat events.
     */
    fun testFlushIsDoneEvenWhenAListenerThrows() {
        val rec = object : Recorder(project) {
            override fun onTestFailure(event: TestFailedEvent) = throw IllegalStateException("listener")
        }
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(rec)
        converter.process("  0.00ns INFO     cocotb.regression                  running m.t (1/1)\n", ProcessOutputTypes.STDOUT)
        try {
            converter.flushBufferOnProcessTermination(1)
            fail("the exception of the listener is expected")
        } catch (e: IllegalStateException) {
            assertEquals("listener", e.message)
        }
        val before = rec.structure()
        converter.process("  5.00ns INFO     cocotb.regression                  running m.u (1/1)\n", ProcessOutputTypes.STDOUT)
        converter.flushBufferOnProcessTermination(1)
        assertEquals(before, rec.structure())
    }

    /** A glued prefix of white space and then a cocotb.regression record that is no result line. */
    fun testWhitespacePrefixBeforeAPlainRegressionRecordIsKept() {
        // the time column is 11 wide: "10.00ns" has 4 spaces in front of it
        val text = "  " + "    10.00ns INFO     cocotb.regression                  hello\n"
        val rec = run(listOf(text))
        assertEquals(text, rec.console.toString())
        val rec2 = run(charSlices(text, 5))
        assertEquals(text, rec2.console.toString())
    }

    /** The Xcode shim hint is sent while a half line of STDERR is buffered: it is glued to that half line. */
    fun testShimHintInTheMiddleOfAHalfLineLosesNothing() {
        val hint = RtlumeCocotbRunProfileState.SHIM_HINT + "\n"
        val rec = run(listOf("xcrun: err", hint, "or: invalid active developer path\n"), ProcessOutputTypes.STDERR)
        // Order as it comes out: the hint arrives first (nested), so the half line and the hint make
        // one line ("xcrun: err" + hint) and the rest of the message is the next line.
        assertEquals("xcrun: err$hint" + "or: invalid active developer path\n", rec.console.toString())
        assertEquals(listOf("start", "finish"), rec.structure())
    }

    fun testStdoutAndStderrFromTwoThreads() {
        val rec = Recorder(project)
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(rec)
        val text = fixtureText("two-modules")
        val lines = lineSlices(text)
        val errLines = (1..300).map { "stderr line $it\n" }
        val start = CountDownLatch(1)
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        fun worker(chunks: List<String>, key: Key<*>) = Thread {
            try {
                start.await()
                chunks.forEach { converter.process(it, key) }
            } catch (t: Throwable) {
                errors += t
            }
        }
        val out = worker(lines, ProcessOutputTypes.STDOUT)
        val err = worker(errLines, ProcessOutputTypes.STDERR)
        out.start(); err.start()
        start.countDown()
        out.join(60_000); err.join(60_000)
        assertFalse(out.isAlive || err.isAlive)
        assertEquals(errors.toString(), 0, errors.size)
        converter.flushBufferOnProcessTermination(0)
        // all events arrived: every test and suite once
        val s = rec.structure()
        assertEquals(9, s.count { it.startsWith("test+ ") })
        assertEquals(9, s.count { it.startsWith("test- ") })
        assertEquals(s.count { it.startsWith("suite+") }, s.count { it.startsWith("suite-") })
        // the text of each stream is in order and complete
        val console = rec.console.toString()
        assertEquals(errLines.joinToString(""), console.lines().filter { it.startsWith("stderr line") }.joinToString("") { it + "\n" })
        assertEquals(ESC.replace(text, ""), console.lines().filterNot { it.startsWith("stderr line") }.joinToString("\n").trimEnd('\n') + "\n")
    }

    /**
     * The lock: two threads must never be inside the processor at the same time. Both keys are
     * warmed up first (the decoder and the colour registry are created on the first call). The first
     * counted call of [onUncapturedOutput] stays inside until thread b is BLOCKED (on the lock) or
     * two threads are inside, at most 400 polls of 5 ms (about 2 s), so that b has the time to get in
     * if nothing keeps it out.
     */
    fun testTwoThreadsAreNeverInsideTheProcessorTogether() {
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
        val maxInFlight = java.util.concurrent.atomic.AtomicInteger()
        val entered = CountDownLatch(1)
        val never = CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(false)
        val bRef = java.util.concurrent.atomic.AtomicReference<Thread>()
        val rec = object : Recorder(project) {
            override fun onUncapturedOutput(text: String, outputType: Key<*>) {
                maxInFlight.accumulateAndGet(inFlight.incrementAndGet()) { a, b -> maxOf(a, b) }
                try {
                    if (first.getAndSet(false)) {
                        entered.countDown()
                        var polls = 0
                        while (polls++ < 400 && inFlight.get() < 2 && bRef.get()?.state != Thread.State.BLOCKED) {
                            never.await(5, TimeUnit.MILLISECONDS)
                        }
                    }
                    super.onUncapturedOutput(text, outputType)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        val converter = RtlumeCocotbEventsConverter()
        converter.setProcessor(rec)
        converter.process("warm a\n", ProcessOutputTypes.STDOUT)
        converter.process("warm b\n", ProcessOutputTypes.STDERR)
        val warmed = rec.uncapturedKeys.size
        maxInFlight.set(0)
        first.set(true)
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        fun worker(text: String, key: Key<*>, gate: CountDownLatch?) = Thread {
            try {
                gate?.await(5, TimeUnit.SECONDS)
                converter.process(text, key)
            } catch (t: Throwable) {
                errors += t
            }
        }.apply { isDaemon = true }
        val a = worker("from a\n", ProcessOutputTypes.STDOUT, null)
        val b = worker("from b\n", ProcessOutputTypes.STDERR, entered)
        bRef.set(b)
        try {
            a.start(); b.start()
            a.join(10_000); b.join(10_000)
            assertFalse(a.isAlive || b.isAlive)
        } finally {
            never.countDown()
            a.interrupt(); b.interrupt()
            a.join(5_000); b.join(5_000)
        }
        assertEquals(errors.toString(), 0, errors.size)
        assertEquals(1, maxInFlight.get())
        assertEquals(2, rec.uncapturedKeys.size - warmed)
    }
}
