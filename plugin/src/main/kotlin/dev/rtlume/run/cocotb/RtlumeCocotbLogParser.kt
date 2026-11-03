package dev.rtlume.run.cocotb

/** What [RtlumeCocotbLogParser] reads out of a cocotb run's console output. */
sealed class RtlumeCocotbEvent {
    /** First test of [module] starts (module = Python module, may contain dots, e.g. `tests.test_dff`). */
    data class SuiteStarted(val module: String) : RtlumeCocotbEvent()

    /** [module] has no more tests in this run (another module started, or the output ended). */
    data class SuiteFinished(val module: String) : RtlumeCocotbEvent()

    data class TestStarted(val module: String, val name: String) : RtlumeCocotbEvent()

    /** Includes tests that failed as expected (`expect_fail` / `expect_error`). */
    data class TestPassed(val module: String, val name: String) : RtlumeCocotbEvent()

    /**
     * [message] is the `failed: msg` text, else the exception line of the traceback.
     * [details] is the traceback with the log prefix indentation removed.
     */
    data class TestFailed(
        val module: String,
        val name: String,
        val message: String,
        val details: String,
    ) : RtlumeCocotbEvent()

    data class TestSkipped(val module: String, val name: String, val reason: String) : RtlumeCocotbEvent()

    /** A line that is not a cocotb test result line, as it came in (ANSI codes kept, no line break). */
    data class Output(val text: String) : RtlumeCocotbEvent()
}

/**
 * Reads the console output of a cocotb 2.x regression line by line and reports
 * test events (PLAN.md M22). Platform independent: feed lines without line
 * break characters to [feed], call [finish] at the end of the output.
 *
 * Formats, from cocotb 2.1.0 (`cocotb/regression.py`, `cocotb/logging.py`).
 * Every one of them is logged by the logger `cocotb.regression`:
 * - start: `running <fullname> (i/N)` (`regression.py:662`, `_log_test_start`),
 *   optionally followed by a docstring continuation line (`regression.py:134`).
 * - passed: `<fullname> passed` (`regression.py:862`).
 * - expected failure that happened: `<fullname> passed: failed as expected (result was X)` or
 *   `<fullname> xfailed: ...` when the XFAIL_IN_RESULTS preview is on (`regression.py:807`);
 *   also `... passed: errored as expected`. Counted as passed. A traceback continuation may follow.
 * - failed: `<fullname> failed` and `<fullname> failed: <msg>` (`regression.py:920`; msg is one of
 *   `passed but we expected a failure`, `passed but we expected an error`,
 *   `failed but we expected an error`, `errored with unexpected type`,
 *   `errored but we expected a failure`; `regression.py:536-640`). With a traceback continuation.
 *   An expected failure that did not happen is therefore a failure.
 * - skipped: `skipping <fullname> (i/N)` (`regression.py:688`) is logged without a preceding `running`
 *   line. `skipping <fullname>: <msg>` (the test called `pytest.skip()`, `regression.py:522`) comes after
 *   `running <fullname>` and is that test's only end event; no TestFailed follows.
 * - initialization failed: `Failed to initialize <fullname>! (i/N)` (`regression.py:733`, level ERROR,
 *   with the exception as continuation). No `running` line before it.
 * - Tests not run because the simulator died are scored `failed` without a `running` line
 *   (`regression.py:403`); a start event is made up for them.
 * Everything else (`Running tests`, the summary table, other loggers, user prints) is [RtlumeCocotbEvent.Output].
 *
 * Line prefix (`logging.py:320-350`): `<time> <LEVEL> <logger> ` followed, when
 * `COCOTB_REDUCED_LOG_FMT=0`, by `<file>:<line> in <func> `. Both shapes are recognised: a
 * regression line is one that has the time (`123.45ns`), a level name and the logger
 * `cocotb.regression` in a row (the width is not assumed). Text in front of the time column is
 * user output without a line break (`print(".", end="")`) and becomes an [RtlumeCocotbEvent.Output]
 * of its own; the record is read from its time column on (padded to 11 characters). Glued text
 * that ends in a digit right before a time column of 11 characters or more (from about 100 us
 * of simulated time on) cannot be told apart from the time and is dropped; the digits are read
 * as part of the time. A custom `COCOTB_LOG_PREFIX` that moves or drops the level or logger is
 * not supported. ANSI colour codes (`COCOTB_ANSI_OUTPUT=1`) are removed for recognising lines
 * only; [RtlumeCocotbEvent.Output] keeps the line as it came in, and `details` and `message` are
 * without codes.
 *
 * Continuation lines (traceback) are indented by the width of the prefix of the record's first
 * line (`logging.py:395+`); a line is a continuation of a failed record when it starts with that
 * many spaces (blank lines inside count). The time column is not truncated, so from 1 ms of
 * simulated time on the first line is wider than the indent; the difference is subtracted. A user
 * line that is indented as far is taken as continuation too; this cannot be told apart.
 *
 * `message` of a failure without `failed: msg`: see [exceptionLine]. For an exception group (no
 * `Traceback` header, frame lines start with `|`) it is the group's own line, found by its place
 * after the last `+ Exception Group Traceback` header if there is one (any class name; a group that
 * was never raised has no header and its line is the first of all). When the group is the last link of a
 * chain (`During handling...`), the message is the exception line of the previous link.
 *
 * The fullname is split at its last `.` before the first `/` into module and test name
 * (parametrized tests are `<module>.<func>/<arg>=<repr>`, and the name may contain spaces).
 */
class RtlumeCocotbLogParser {
    private var currentModule: String? = null
    private var openTest: Pair<String, String>? = null
    private var failing: Failing? = null

    private class Failing(
        val module: String,
        val name: String,
        val message: String?,
        val indent: Int,
    ) {
        val lines = mutableListOf<String>()
        var pendingBlank = 0
    }

    fun feed(rawLine: String): List<RtlumeCocotbEvent> {
        val line = ANSI.replace(rawLine, "")  // for recognising only; Output keeps rawLine
        val out = mutableListOf<RtlumeCocotbEvent>()

        failing?.let { f ->
            if (line.isBlank()) {
                f.pendingBlank++
                return out
            }
            if (line.startsWith(" ".repeat(f.indent))) {
                repeat(f.pendingBlank) { f.lines += "" }
                f.pendingBlank = 0
                f.lines += line.substring(f.indent)
                return out
            }
            flushFailing(out)
        }

        val match = PREFIX.find(line)
        if (match == null) {
            out += RtlumeCocotbEvent.Output(rawLine)
            return out
        }
        // The record starts at the time column, which is padded to TIME_WIDTH; anything in front of
        // that (user output without a line break) is not part of the record.
        val time = match.groups[1]!!
        val timeToken = time.value.length + "ns".length
        val recordStart = maxOf(0, time.range.first - maxOf(0, TIME_WIDTH - timeToken))
        if (recordStart > 0) {
            val glued = line.substring(0, recordStart)
            if (glued.isNotBlank()) out += RtlumeCocotbEvent.Output(rawLine.substring(0, rawOffset(rawLine, recordStart)))
        }
        val textStart = match.groups[2]!!.range.first
        // The time is not truncated, so a long simulation makes the first line wider than the
        // continuation indent (`logging.py:321`, indent computed once for an empty record).
        val indent = textStart - recordStart - maxOf(0, timeToken - TIME_WIDTH)
        handleMessage(match.groupValues[2], indent, rawLine.substring(rawOffset(rawLine, recordStart)), out)
        return out
    }

    /**
     * Index in [raw] of the character that is at [stripped] once the ANSI codes are removed. Codes
     * right at the join belong to the glued side (a user `print("\033[31mERR\033[0m", end="")`
     * has its reset there); at 0 nothing is in front, so the record keeps them.
     */
    private fun rawOffset(raw: String, stripped: Int): Int {
        if (stripped == 0) return 0
        var removed = 0
        for (m in ANSI.findAll(raw)) {
            if (m.range.first - removed > stripped) break
            removed += m.value.length
        }
        return stripped + removed
    }

    /** End of output: unfinished test becomes a failure, an open suite is closed. */
    fun finish(): List<RtlumeCocotbEvent> {
        val out = mutableListOf<RtlumeCocotbEvent>()
        flushFailing(out)
        openTest?.let { (module, name) ->
            out += RtlumeCocotbEvent.TestFailed(module, name, UNFINISHED, UNFINISHED)
            openTest = null
        }
        currentModule?.let { out += RtlumeCocotbEvent.SuiteFinished(it) }
        currentModule = null
        return out
    }

    private fun handleMessage(text: String, indent: Int, line: String, out: MutableList<RtlumeCocotbEvent>) {
        RUNNING.matchEntire(text)?.let {
            val (module, name) = split(it.groupValues[1])
            openTest?.let { (m, n) ->
                out += RtlumeCocotbEvent.TestFailed(m, n, UNFINISHED, UNFINISHED)
                openTest = null
            }
            enterModule(module, out)
            out += RtlumeCocotbEvent.TestStarted(module, name)
            openTest = module to name
            return
        }
        SKIPPING.matchEntire(text)?.let {
            val (module, name) = split(it.groupValues[1])
            if (openTest == module to name) {
                // skipped while running (`pytest.skip()` in the test): this is its end
                openTest = null
            } else {
                openTest?.let { (m, n) ->
                    out += RtlumeCocotbEvent.TestFailed(m, n, UNFINISHED, UNFINISHED)
                    openTest = null
                }
                enterModule(module, out)
            }
            out += RtlumeCocotbEvent.TestSkipped(module, name, it.groupValues[2])
            return
        }
        INIT_FAILED.matchEntire(text)?.let {
            val (module, name) = split(it.groupValues[1])
            begin(module, name, out)
            failing = Failing(module, name, null, indent)
            return
        }
        RESULT.matchEntire(text)?.let {
            val (module, name) = split(it.groupValues[1])
            val message = it.groupValues[3].ifEmpty { null }
            when (it.groupValues[2]) {
                "failed" -> {
                    begin(module, name, out)
                    failing = Failing(module, name, message, indent)
                }
                else -> {
                    begin(module, name, out)
                    out += RtlumeCocotbEvent.TestPassed(module, name)
                    openTest = null
                    // the traceback of an expected failure follows as plain output
                }
            }
            return
        }
        out += RtlumeCocotbEvent.Output(line)
    }

    /** Make sure suite and test are started before a result for [module].[name]. */
    private fun begin(module: String, name: String, out: MutableList<RtlumeCocotbEvent>) {
        if (openTest == module to name) return
        openTest?.let { (m, n) ->
            out += RtlumeCocotbEvent.TestFailed(m, n, UNFINISHED, UNFINISHED)
        }
        enterModule(module, out)
        out += RtlumeCocotbEvent.TestStarted(module, name)
        openTest = module to name
    }

    private fun enterModule(module: String, out: MutableList<RtlumeCocotbEvent>) {
        if (currentModule == module) return
        currentModule?.let { out += RtlumeCocotbEvent.SuiteFinished(it) }
        out += RtlumeCocotbEvent.SuiteStarted(module)
        currentModule = module
    }

    private fun flushFailing(out: MutableList<RtlumeCocotbEvent>) {
        val f = failing ?: return
        failing = null
        val details = f.lines.joinToString("\n")
        val message = f.message ?: exceptionLine(f.lines) ?: "failed"
        out += RtlumeCocotbEvent.TestFailed(f.module, f.name, message, details)
        openTest = null
    }

    /**
     * The exception line of the last traceback: the first line after the last `Traceback` header that
     * is not indented (pytest-style assertion rewriting adds more lines below it that would be
     * wrong to pick). Without such a header: the group line when there is one (a group is printed
     * with `|` in front of its lines; its own line is the first `  | <text>` after the last
     * `+ Exception Group Traceback` header, nested groups are indented deeper and frames have three
     * spaces). A group that was never raised (cocotb's own `Multiple exceptions in test`) has no
     * header: the first such line of all lines is taken. Else the last line that is not blank and
     * not only box drawing (`+`, `-`, `|`), without leading box drawing.
     */
    private fun exceptionLine(lines: List<String>): String? {
        val header = lines.indexOfLast { it.startsWith("Traceback") }
        if (header >= 0) {
            lines.drop(header + 1).firstOrNull { it.isNotBlank() && !it[0].isWhitespace() }?.let { return it.trim() }
        }
        val group = lines.indexOfLast { GROUP_HEADER.containsMatchIn(it) }
        lines.drop(group + 1).firstNotNullOfOrNull { GROUP_LINE.find(it) }?.let { return it.groupValues[1].trim() }
        return lines.lastOrNull { it.isNotBlank() && !it.all { c -> c in " +-|" } }?.trimStart(' ', '+', '|')?.trim()
    }

    private fun split(fullname: String): Pair<String, String> {
        // parametrized tests are `<func>/<arg>=<repr>...`; the repr may contain dots (`1.5`)
        val slash = fullname.indexOf('/')
        val dot = fullname.lastIndexOf('.', if (slash < 0) fullname.length else slash - 1)
        return if (dot < 0) "" to fullname else fullname.substring(0, dot) to fullname.substring(dot + 1)
    }

    companion object {
        const val UNFINISHED = "simulator exited before the test finished"

        /** `logging.py` ANSI pattern (7-bit C1 and CSI). */
        private val ANSI = Regex("""\u001B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])""")

        /** Width of the time column (`logging.py:321`, `:>11`). */
        private const val TIME_WIDTH = 11

        /**
         * Searched anywhere in the line (user output may be glued in front). Group 1 = time without
         * its unit, group 2 = message text, starts at the prefix width.
         */
        private val PREFIX = Regex(
            """(?<!\d)(-\.--|\d+\.\d\d)ns\s+(?:DEBUG|INFO|WARNING|ERROR|CRITICAL)\s+cocotb\.regression\s+(?:\S+:\d+\s+in\s+\S+\s+)?(.*)$""",
        )

        // A name may contain spaces (`Param(name="two words")`), so the name is bounded by the
        // fixed text around it.
        private val RUNNING = Regex("""running (.+?) \(\d+/\d+\).*""")
        // `pytest.skip()` without a reason logs `skipping m.t: `; the trailing space may be trimmed
        private val SKIPPING = Regex("""skipping (.+?)(?: \(\d+/\d+\)|: (.*)|:)?""")
        private val GROUP_HEADER = Regex("""^\s*\+ Exception Group Traceback""")
        private val GROUP_LINE = Regex("""^ {2}\| (\S.*)$""")
        private val INIT_FAILED = Regex("""Failed to initialize (.+?)! \(\d+/\d+\).*""")
        private val RESULT = Regex("""(.+?) (passed|failed|xfailed)(?:: (.*?))?(?: \(result was \S+\))?""")
    }
}
