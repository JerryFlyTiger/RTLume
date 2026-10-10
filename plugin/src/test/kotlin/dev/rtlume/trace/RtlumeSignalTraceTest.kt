package dev.rtlume.trace

import com.google.gson.JsonParser
import com.intellij.openapi.progress.ProcessCanceledException
import junit.framework.TestCase
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/** PLAN.md M15a: parsing, de-duplication and the path cap of [RtlumeSignalTrace], fed canned responses (no server). */
class RtlumeSignalTraceTest : TestCase() {

    private fun locJson(uri: String, line: Int, c1: Int, c2: Int, path: String = "p") =
        """{"path":"$path","location":{"uri":"$uri","range":{"start":{"line":$line,"character":$c1},"end":{"line":$line,"character":$c2}}}}"""

    private fun loc(uri: String, line: Int, c1: Int, c2: Int) = Location(uri, Range(Position(line, c1), Position(line, c2)))

    private fun json(s: String) = JsonParser.parseString(s)

    fun testParsesLocations() {
        val got = RtlumeSignalTrace.parseLocations(json("[" + locJson("file:///top.sv", 7, 32, 38) + "]"))
        assertEquals(listOf(loc("file:///top.sv", 7, 32, 38)), got)
    }

    fun testParsesLocationsFromGsonDoubles() {
        // sendRequestSync yields Maps with Double numbers; the production code round-trips them through toJsonTree.
        val raw = listOf(
            mapOf(
                "path" to "top.x",
                "location" to mapOf(
                    "uri" to "file:///a.sv",
                    "range" to mapOf("start" to mapOf("line" to 1.0, "character" to 2.0), "end" to mapOf("line" to 1.0, "character" to 5.0)),
                ),
            ),
        )
        val result = RtlumeSignalTrace.traceWith("pos", RtlumeSignalTraceDirection.LOADS) { cmd, _ ->
            if (cmd == "slang.getInstances") listOf("top.x") else raw
        }
        assertEquals(listOf(loc("file:///a.sv", 1, 2, 5)), (result as RtlumeSignalTraceResult.Found).locations)
    }

    fun testMalformedLocationResponses() {
        assertTrue(RtlumeSignalTrace.parseLocations(null).isEmpty())
        assertTrue(RtlumeSignalTrace.parseLocations(json("null")).isEmpty())
        assertTrue(RtlumeSignalTrace.parseLocations(json("{}")).isEmpty())
        assertTrue(RtlumeSignalTrace.parseLocations(json("[]")).isEmpty())
        assertTrue(RtlumeSignalTrace.parseLocations(json("""[{"path":"a"}]""")).isEmpty())
        assertTrue(RtlumeSignalTrace.parseLocations(json("""[{"location":{"uri":"file:///a.sv"}}]""")).isEmpty())
        assertTrue(RtlumeSignalTrace.parseLocations(json("""[{"location":{"range":{}}}]""")).isEmpty())
        assertTrue(RtlumeSignalTrace.parseLocations(json("[1,\"x\",null]")).isEmpty())
        // A bad entry is skipped, a good one next to it survives.
        val mixed = RtlumeSignalTrace.parseLocations(json("""[{"path":"a"},""" + locJson("file:///a.sv", 0, 1, 2) + "]"))
        assertEquals(listOf(loc("file:///a.sv", 0, 1, 2)), mixed)
    }

    fun testParsesPaths() {
        assertEquals(listOf("top.a", "top.b"), RtlumeSignalTrace.parsePaths(json("""["top.a","top.b"]""")))
        assertEquals(listOf("top.a"), RtlumeSignalTrace.parsePaths(json("""["top.a",1,null,"top.a"]""")))
        assertTrue(RtlumeSignalTrace.parsePaths(null).isEmpty())
        assertTrue(RtlumeSignalTrace.parsePaths(json("null")).isEmpty())
        assertTrue(RtlumeSignalTrace.parsePaths(json("""{"a":"b"}""")).isEmpty())
        assertTrue(RtlumeSignalTrace.parsePaths(json("[]")).isEmpty())
    }

    fun testNoSignalWhenGetInstancesIsNullOrEmpty() {
        for (response in listOf<Any?>(null, emptyList<String>())) {
            val sent = mutableListOf<String>()
            val result = RtlumeSignalTrace.traceWith("pos", RtlumeSignalTraceDirection.DRIVERS) { cmd, _ -> sent += cmd; response }
            assertSame(RtlumeSignalTraceResult.NoSignal, result)
            assertEquals(listOf("slang.getInstances"), sent)
        }
    }

    fun testDedupeSameLocationFromTwoPaths() {
        val same = listOf(mapOf("path" to "x", "location" to mapOf("uri" to "file:///s.sv", "range" to
            mapOf("start" to mapOf("line" to 3.0, "character" to 4.0), "end" to mapOf("line" to 3.0, "character" to 5.0)))))
        val result = RtlumeSignalTrace.traceWith("pos", RtlumeSignalTraceDirection.DRIVERS) { cmd, _ ->
            if (cmd == "slang.getInstances") listOf("top.u1.r", "top.u2.r") else same
        } as RtlumeSignalTraceResult.Found
        assertEquals(listOf("top.u1.r", "top.u2.r"), result.paths)
        assertEquals(1, result.locations.size)
        assertFalse(result.truncated)
    }

    fun testDifferentLocationsSortedByUriLineCharacter() {
        val a = loc("file:///s.sv", 1, 0, 1)
        val a2 = loc("file:///s.sv", 1, 5, 6)
        val b = loc("file:///s.sv", 2, 0, 1)
        val c = loc("file:///t.sv", 1, 0, 1)
        // Server order is the reverse of the sorted order, with a duplicate across groups.
        assertEquals(listOf(a, a2, b, c), RtlumeSignalTrace.dedupe(listOf(listOf(c, b), listOf(b, a2, a))))
    }

    fun testSameStartSortedByEnd() {
        val longer = loc("file:///s.sv", 1, 0, 5)
        val shorter = loc("file:///s.sv", 1, 0, 3)
        assertEquals(listOf(shorter, longer), RtlumeSignalTrace.dedupe(listOf(listOf(longer, shorter))))
    }

    private fun effective(text: String, offset: Int) = RtlumeSignalTrace.effectiveOffset(text, offset)

    fun testEffectiveOffsetEdges() {
        assertEquals(0, effective("abc", 0))
        assertEquals(0, effective("", 0))
        assertEquals(2, effective("abc", 3)) // EOF just past identifier steps back
        assertEquals(2, effective("abc", 99)) // beyond EOF is clamped, then steps back
        assertEquals(4, effective("abc ", 99)) // clamped to EOF after whitespace: no step back
        assertEquals(0, effective("abc", -5))
        assertEquals(1, effective("abc", 1)) // inside identifier
    }

    fun testEffectiveOffsetIdentifierEnds() {
        assertEquals(2, effective("ab_ x", 3)) // past `_`
        assertEquals(2, effective("ab\$ x", 3)) // past `$`
        assertEquals(1, effective("r1 x", 2)) // past a digit
        assertEquals(0, effective("a+b", 1)) // before `+`: previous char `a` is an identifier, steps back onto it
        assertEquals(2, effective("a+b", 2)) // after `+`: on `b`
        assertEquals(2, effective("a + b", 2)) // on `+`, previous is a space: stays
        assertEquals(3, effective("a + b", 3)) // on a space, previous is `+`: stays
    }

    fun testEffectiveOffsetWhitespaceDoesNotStepBack() {
        assertEquals(2, effective("a  b", 2)) // on whitespace, previous is whitespace
        assertEquals(0, effective("a  b", 1)) // on whitespace, previous is `a`: steps back
    }

    fun testDriversCommandAndArgumentsSent() {
        val calls = mutableListOf<Pair<String, Any>>()
        RtlumeSignalTrace.traceWith("pos", RtlumeSignalTraceDirection.DRIVERS) { cmd, arg ->
            calls += cmd to arg
            if (cmd == "slang.getInstances") listOf("top.a") else null
        }
        assertEquals(listOf<Pair<String, Any>>("slang.getInstances" to "pos", "slang.getDriversWithLocation" to "top.a"), calls)
    }

    fun testCommandAndArgumentsSent() {
        val calls = mutableListOf<Pair<String, Any>>()
        RtlumeSignalTrace.traceWith("pos", RtlumeSignalTraceDirection.LOADS) { cmd, arg ->
            calls += cmd to arg
            if (cmd == "slang.getInstances") listOf("top.a") else null
        }
        assertEquals(listOf<Pair<String, Any>>("slang.getInstances" to "pos", "slang.getLoadsWithLocation" to "top.a"), calls)
    }

    fun testPathCapQueriesOnly32AndMarksTruncated() {
        val paths = (1..40).map { "top.u$it.r" }
        val coneCalls = mutableListOf<Any>()
        val result = RtlumeSignalTrace.traceWith("pos", RtlumeSignalTraceDirection.DRIVERS) { cmd, arg ->
            if (cmd == "slang.getInstances") paths else { coneCalls += arg; null }
        } as RtlumeSignalTraceResult.Found
        assertEquals(32, coneCalls.size)
        assertEquals(paths.take(32), coneCalls)
        assertTrue(result.truncated)
        assertEquals(40, result.paths.size)
        assertTrue(result.locations.isEmpty())
    }

    fun testExactlyCapIsNotTruncated() {
        val paths = (1..32).map { "top.u$it.r" }
        val result = RtlumeSignalTrace.traceWith("pos", RtlumeSignalTraceDirection.DRIVERS) { cmd, _ ->
            if (cmd == "slang.getInstances") paths else null
        } as RtlumeSignalTraceResult.Found
        assertFalse(result.truncated)
    }

    fun testSendOrNullReturnsBlockValue() {
        assertEquals("v", RtlumeSignalTrace.sendOrNull("c") { "v" })
    }

    fun testSendOrNullSwallowsOrdinaryFailureAsNull() {
        assertNull(RtlumeSignalTrace.sendOrNull<String>("c") { throw RuntimeException("x") })
    }

    fun testSendOrNullWrappedInterruptBecomesCancellation() {
        val thrown = RuntimeException(InterruptedException())
        try {
            RtlumeSignalTrace.sendOrNull<String>("c") { throw thrown }
            fail("expected ProcessCanceledException")
        } catch (e: ProcessCanceledException) {
            assertSame(thrown, e.cause)
            assertTrue(Thread.interrupted())
        } finally {
            Thread.interrupted()
        }
    }

    fun testSendOrNullDoublyWrappedInterruptBecomesCancellation() {
        val thrown = RuntimeException(RuntimeException(InterruptedException()))
        try {
            RtlumeSignalTrace.sendOrNull<String>("c") { throw thrown }
            fail("expected ProcessCanceledException")
        } catch (e: ProcessCanceledException) {
            assertSame(thrown, e.cause)
            assertTrue(Thread.interrupted())
        } finally {
            Thread.interrupted()
        }
    }

    private fun wrapped(depth: Int): Throwable =
        (1..depth).fold<Int, Throwable>(InterruptedException()) { inner, _ -> RuntimeException(inner) }

    /** The cause chain walk covers the thrown exception plus 7 causes: an interrupt at depth 7 is found, at depth 8 it is not. */
    fun testSendOrNullFindsInterruptAtDepthSeven() {
        val thrown = wrapped(7)
        try {
            RtlumeSignalTrace.sendOrNull<String>("c") { throw thrown }
            fail("expected ProcessCanceledException")
        } catch (e: ProcessCanceledException) {
            assertSame(thrown, e.cause)
            assertTrue(Thread.interrupted())
        } finally {
            Thread.interrupted()
        }
    }

    fun testSendOrNullIgnoresInterruptAtDepthEight() {
        try {
            assertNull(RtlumeSignalTrace.sendOrNull<String>("c") { throw wrapped(8) })
            assertFalse(Thread.interrupted())
        } finally {
            Thread.interrupted()
        }
    }

    fun testSendOrNullBareInterruptBecomesCancellation() {
        val thrown = InterruptedException()
        try {
            RtlumeSignalTrace.sendOrNull<String>("c") { throw thrown }
            fail("expected ProcessCanceledException")
        } catch (e: ProcessCanceledException) {
            assertSame(thrown, e.cause)
            assertTrue(Thread.interrupted())
        } finally {
            Thread.interrupted()
        }
    }

    fun testSendOrNullRethrowsPlainCancellationExceptionAsIs() {
        val ce = java.util.concurrent.CancellationException()
        try {
            RtlumeSignalTrace.sendOrNull<String>("c") { throw ce }
            fail("expected CancellationException")
        } catch (e: java.util.concurrent.CancellationException) {
            assertSame(ce, e)
            assertFalse(Thread.interrupted())
        } finally {
            Thread.interrupted()
        }
    }

    fun testSendOrNullRethrowsCancellationAsIs() {
        val pce = ProcessCanceledException()
        try {
            RtlumeSignalTrace.sendOrNull<String>("c") { throw pce }
            fail("expected ProcessCanceledException")
        } catch (e: ProcessCanceledException) {
            assertSame(pce, e)
            assertFalse(Thread.interrupted())
        }
    }
}
