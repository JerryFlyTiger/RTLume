package dev.rtlume.run.cocotb

import com.intellij.execution.process.AnsiEscapeDecoder
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.testframework.sm.runner.OutputToGeneralTestEventsConverter
import com.intellij.execution.testframework.sm.runner.events.TestFailedEvent
import com.intellij.execution.testframework.sm.runner.events.TestFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestIgnoredEvent
import com.intellij.execution.testframework.sm.runner.events.TestOutputEvent
import com.intellij.execution.testframework.sm.runner.events.TestStartedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteStartedEvent
import com.intellij.openapi.util.Key

/**
 * Feeds the console output of a `make` run of cocotb to [RtlumeCocotbLogParser] and turns its
 * events into SMTRunner events (PLAN.md M22).
 *
 * Hook: [process] (the platform's [OutputEventSplitter] is not used). The splitter is built with
 * "buffer until new line" taken from `TestConsoleProperties.isEditable()` and is meant for
 * TeamCity service messages (cocotb prints none); it may hand out several lines or half a line
 * per call. Lines are cut here, one buffer per output type (stdout and stderr are different
 * threads and different pipes, a half line of one must not be glued to the other). The end of the
 * process comes in [flushBufferOnProcessTermination]: half lines are fed as lines, then
 * [RtlumeCocotbLogParser.finish] is called exactly once, then the platform calls `finishTesting`
 * which sends `onFinishTesting`. `startTesting` of the platform sends `onStartTesting`.
 *
 * Every character of the process output reaches the console exactly once and in order, as long as
 * a processor is set (text that arrives before [setProcessor] or after `finishTesting` is dropped,
 * like the platform does; a half line that arrives after the flush is dropped too) and apart from
 * ANSI codes (below): text of
 * [RtlumeCocotbEvent.Output] as is, the part of a line the parser consumed as a result line
 * (`running`, `passed`, `failed`, traceback lines) is sent by this class. While a test is open the
 * text goes to that test ([onTestOutput]), else it is uncaptured output. The `running X` and
 * `X passed` lines belong to X.
 *
 * ANSI codes (`COCOTB_ANSI_OUTPUT=1`): uncaptured output is decoded into coloured text with
 * [AnsiEscapeDecoder]. Test output events cannot carry a colour, so the codes are removed there.
 * No ESC reaches the console for stdout and stderr keys. The decoder keeps its colour state per output type and sees only
 * uncaptured text: a colour that is not reset in an uncaptured line and is reset in a line of a
 * test is not seen as reset, and leaks into the next uncaptured line.
 *
 * Parser and event delivery are under one lock: stdout and stderr are read by two threads and the
 * parser is not thread safe.
 */
class RtlumeCocotbEventsConverter : OutputToGeneralTestEventsConverter("cocotb", false, false, true) {

    private val lock = Any()
    private val parser = RtlumeCocotbLogParser()
    private val buffers = LinkedHashMap<Key<*>, StringBuilder>()
    private val decoders = HashMap<Key<*>, AnsiEscapeDecoder>()
    private var openTest: String? = null
    private var finished = false

    private sealed class Item {
        class Text(val text: String) : Item()
        class Event(val event: RtlumeCocotbEvent) : Item()
        class EnsureStarted(val module: String, val name: String) : Item()
    }

    override fun process(text: String, outputType: Key<*>) {
        synchronized(lock) {
            val buffer = buffers.getOrPut(outputType) { StringBuilder() }
            buffer.append(text)
            while (true) {
                val newline = buffer.indexOf('\n')
                if (newline < 0) break
                val line = buffer.substring(0, newline)
                buffer.delete(0, newline + 1)
                handleLine(line, outputType, complete = true)
            }
        }
    }

    override fun flushBufferOnProcessTermination(exitCode: Int) {
        // `finished` is set even when a listener throws, so a later `process` or flush does not
        // feed the parser again or repeat events. The exception still propagates, and the platform
        // then skips finishTesting. super is always called.
        try {
            synchronized(lock) {
                if (!finished) {
                    try {
                        for ((key, buffer) in buffers) {
                            if (buffer.isNotEmpty()) handleLine(buffer.toString(), key, complete = false)
                            buffer.setLength(0)
                        }
                        parser.finish().forEach { dispatch(it) }
                    } finally {
                        finished = true
                    }
                }
            }
        } finally {
            super.flushBufferOnProcessTermination(exitCode)
        }
    }

    /** [line] has no `\n`; [complete] = false for the last half line of a process that ended. */
    private fun handleLine(line: String, key: Key<*>, complete: Boolean) {
        val carriageReturn = complete && line.endsWith("\r")
        val content = if (carriageReturn) line.dropLast(1) else line
        val terminator = if (!complete) "" else if (carriageReturn) "\r\n" else "\n"
        val events = if (finished) emptyList() else parser.feed(content)

        // What the parser did not hand back as Output is a result line or a traceback line.
        // If its Output texts do not add up to the front of the line (a glued prefix that is only
        // white space, followed by a `cocotb.regression` record that is not a result line: the
        // parser hands back the record but not the prefix), the whole line is sent by this class
        // and the Output events are ignored.
        val outputs = events.filterIsInstance<RtlumeCocotbEvent.Output>()
        val joined = outputs.joinToString("") { it.text }
        val valid = content.startsWith(joined)
        val rest = if (valid) content.substring(joined.length) else content

        val items = mutableListOf<Item>()
        var restPlaced = rest.isEmpty()
        for (event in events) {
            when (event) {
                is RtlumeCocotbEvent.Output -> if (valid) items += Item.Text(event.text)
                // the line belongs to the test it ends: text first, then the end event
                is RtlumeCocotbEvent.TestPassed, is RtlumeCocotbEvent.TestSkipped -> {
                    if (event is RtlumeCocotbEvent.TestSkipped) items += Item.EnsureStarted(event.module, event.name)
                    if (!restPlaced) {
                        items += Item.Text(rest)
                        restPlaced = true
                    }
                    items += Item.Event(event)
                }
                else -> items += Item.Event(event)
            }
        }
        if (!restPlaced) items += Item.Text(rest)

        val lastText = items.indexOfLast { it is Item.Text }
        if (lastText >= 0) items[lastText] = Item.Text((items[lastText] as Item.Text).text + terminator)
        else if (terminator.isNotEmpty()) items += Item.Text(terminator)

        for (item in items) {
            when (item) {
                is Item.Text -> emit(item.text, key)
                is Item.Event -> dispatch(item.event)
                is Item.EnsureStarted -> ensureStarted(item.module, item.name)
            }
        }
    }

    private fun emit(text: String, key: Key<*>) {
        if (text.isEmpty()) return
        val processor = processor ?: return
        val test = openTest
        if (test != null) {
            val plain = ANSI.replace(text, "")
            if (plain.isNotEmpty()) processor.onTestOutput(TestOutputEvent(test, plain, !ProcessOutputType.isStderr(key)))
        } else {
            decoders.getOrPut(key) { AnsiEscapeDecoder() }.escapeText(text, key) { chunk, chunkKey ->
                if (chunk.isNotEmpty()) processor.onUncapturedOutput(chunk, chunkKey)
            }
        }
    }

    private fun ensureStarted(module: String, name: String) {
        if (openTest == name) return
        processor?.onTestStarted(TestStartedEvent(name, "cocotb://$module/$name"))
        openTest = name
    }

    private fun dispatch(event: RtlumeCocotbEvent) {
        val processor = processor
        when (event) {
            is RtlumeCocotbEvent.Output -> emit(event.text, ProcessOutputTypes.STDOUT)
            is RtlumeCocotbEvent.SuiteStarted ->
                processor?.onSuiteStarted(TestSuiteStartedEvent(event.module, "cocotb://${event.module}"))
            is RtlumeCocotbEvent.SuiteFinished -> processor?.onSuiteFinished(TestSuiteFinishedEvent(event.module))
            is RtlumeCocotbEvent.TestStarted -> ensureStarted(event.module, event.name)
            is RtlumeCocotbEvent.TestPassed -> finishTest(event.name)
            is RtlumeCocotbEvent.TestFailed -> {
                processor?.onTestFailure(TestFailedEvent(event.name, event.message, event.details, false, null, null))
                finishTest(event.name)
            }
            is RtlumeCocotbEvent.TestSkipped -> {
                processor?.onTestIgnored(TestIgnoredEvent(event.name, event.reason, null))
                finishTest(event.name)
            }
        }
    }

    private fun finishTest(name: String) {
        processor?.onTestFinished(TestFinishedEvent(name, null))
        openTest = null
    }

    private companion object {
        /** Same pattern as the parser's (`cocotb/logging.py`). */
        val ANSI = Regex("""\u001B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])""")
    }
}
