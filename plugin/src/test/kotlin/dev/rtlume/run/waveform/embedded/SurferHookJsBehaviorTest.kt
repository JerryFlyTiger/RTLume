package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Runs the page-side hook's front part (everything before the boot marker) together with
 * surfer-hook/harness.js in a real JS engine (node, else macOS jsc). One engine process per scenario name.
 */
class SurferHookJsBehaviorTest : TestCase() {

    private val jscPath = "/System/Library/Frameworks/JavaScriptCore.framework/Versions/Current/Helpers/jsc"
    private var tmp: Path? = null

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-hook-js")
    }

    override fun tearDown() {
        try {
            tmp?.let { EmbeddedTestSupport.deleteAndAssertGone(it) }
        } finally {
            super.tearDown()
        }
    }

    private fun resource(path: String): String =
        SurferHookJsBehaviorTest::class.java.getResourceAsStream(path)!!
            .use { String(it.readAllBytes(), Charsets.UTF_8) }

    private fun findEngine(): File {
        val dirs = (System.getenv("PATH") ?: "").split(File.pathSeparator).filter { it.isNotEmpty() }
        for (d in dirs) {
            val f = File(d, "node")
            if (f.isFile && f.canExecute()) return f
        }
        val jsc = File(jscPath)
        if (jsc.isFile && jsc.canExecute()) return jsc
        fail("No JS engine found: the hook behaviour tests need 'node' on PATH or macOS jsc at $jscPath")
        throw IllegalStateException("unreachable")
    }

    /** Runs one engine process in [dir]; returns its merged output and exit code. Always reaps the process. */
    private fun runEngine(label: String, dir: Path, vararg command: String): Pair<String, Int> {
        val proc = ProcessBuilder(*command).directory(dir.toFile()).redirectErrorStream(true).start()
        try {
            // Output is tiny; read it before waiting so a full pipe can't stall the engine.
            val buf = java.io.ByteArrayOutputStream()
            val t = Thread { proc.inputStream.copyTo(buf) }
            t.isDaemon = true
            t.start()
            if (!proc.waitFor(60, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(10, TimeUnit.SECONDS)
                fail("$label timed out; output so far:\n${buf.toString(Charsets.UTF_8)}")
            }
            t.join(10_000)
            return Pair(buf.toString(Charsets.UTF_8).trim(), proc.exitValue())
        } finally {
            if (proc.isAlive) {
                proc.destroyForcibly()
                proc.waitFor(10, TimeUnit.SECONDS)
            }
            assertFalse("engine process still alive for $label", proc.isAlive)
        }
    }

    private fun runScenarios(vararg names: String) {
        val engine = findEngine()
        val front = RtlumeSurferHttpServer.HOOK_JS.substringBefore("/*RTLUME_BOOT*/")
        val harness = resource("/surfer-hook/harness.js")
        for (name in names) {
            val script = tmp!!.resolve("scenario-${name.replace(':', '_')}.js")
            Files.writeString(script, front + "\n" + harness + "\nrunScenario(\"$name\");\n")
            val (out, exit) = runEngine("scenario $name", tmp!!, engine.path, script.toString())
            assertEquals("scenario $name (engine ${engine.name}) output:\n$out", "OK $name", out)
            assertEquals("scenario $name (engine ${engine.name}) exit code, output:\n$out", 0, exit)
        }
    }

    private val bootVt = "0123456789abcdef0123456789abcdef"

    /** Runs the WHOLE hook (front part, boot, everything) as an ES module with a fake surfer.js and fake globals. */
    private fun runBoot(hash: String): Triple<String, Int, String> {
        val engine = findEngine()
        val dir = Files.createTempDirectory(tmp!!, "boot")
        val out = "const OUT = typeof print === 'function' ? print : console.log;\n"
        Files.writeString(dir.resolve("package.json"), "{\"type\":\"module\"}\n")
        Files.writeString(
            dir.resolve("surfer.js"),
            out + "OUT('surfer loaded');\n" +
                "export function start_wcp() { OUT('start_wcp'); }\n" +
                "export function next_wcp_sc_message() { return null; }\n" +
                "export function handle_wcp_cs_message(s) {}\n",
        )
        val preamble = out +
            "globalThis.location = { hash: ${jsString(hash)} };\n" +
            "globalThis.fetch = (u, o) => { OUT('fetch ' + ((o && o.method) || 'GET') + ' ' + u); return new Promise(() => {}); };\n" +
            "globalThis.setTimeout = (cb, ms) => { OUT('setTimeout ' + ms); };\n"
        Files.writeString(dir.resolve("main.js"), preamble + RtlumeSurferHttpServer.HOOK_JS + "\nOUT('END');\n")
        val cmd = if (engine.name == "node") listOf(engine.path, "main.js") else listOf(engine.path, "--module-file=main.js")
        val (o, exit) = runEngine("boot hash=$hash", dir, *cmd.toTypedArray())
        return Triple(o, exit, engine.name)
    }

    private fun jsString(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    fun testBootWithVtRunsSurferAndBridge() {
        val (out, exit, eng) = runBoot("#vt=$bootVt")
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val msg = "engine $eng output:\n$out"
        assertEquals(msg, 0, exit)
        val wanted = listOf("surfer loaded", "start_wcp", "fetch POST /v/$bootVt/ready", "setTimeout 500", "END")
        for (want in wanted) {
            assertTrue("missing '$want'; $msg", lines.contains(want))
        }
        assertEquals("start_wcp count; $msg", 1, lines.count { it == "start_wcp" })
        assertEquals("surfer loaded count; $msg", 1, lines.count { it == "surfer loaded" })
        assertEquals("line set; $msg", wanted.toSet(), lines.toSet())
    }

    fun testBootWithoutVtDoesNothing() {
        val (out, exit, eng) = runBoot("")
        assertEquals("engine $eng output:\n$out", "END", out)
        assertEquals("engine $eng exit code, output:\n$out", 0, exit)
    }

    fun testS01StartupOrder() = runScenarios("s01")
    fun testS02MessagesInOrderAndAfterAdvances() = runScenarios("s02")
    fun testS03HandleThrowsContinues() = runScenarios("s03")
    fun testS04PollStopStatuses() = runScenarios("s04:409", "s04:404", "s04:400", "s04:403")
    fun testS06PollFetchRejectBackoff() = runScenarios("s06")
    fun testS07PollBadBodies() =
        runScenarios("s07:notjson", "s07:nonext", "s07:nextlow", "s07:msgsnotarray", "s07:nonstring",
            "s07:nextstr", "s07:nextfloat", "s07:nextneg")
    fun testS08Poll503Retries() = runScenarios("s08")
    fun testS09ReadyFailures() =
        runScenarios("s09:reject", "s09:s404", "s09:notjson", "s09:negative", "s09:string")
    fun testS10UpKeepsOrder() = runScenarios("s10")
    fun testS11EmptyScMessagesNotPosted() = runScenarios("s11:null", "s11:undef", "s11:empty")
    fun testS12ScThrows() = runScenarios("s12")
    fun testS13UpFetchRejectRetriesSameMessage() = runScenarios("s13")
    fun testS14UpThree500sDropsMessage() = runScenarios("s14")
    fun testS15Up4xxDropsMessage() = runScenarios("s15:413", "s15:400")
    fun testS16Up404StopsEverything() = runScenarios("s16:a", "s16:b")
    fun testS17UpLoopStartsBeforeReady() = runScenarios("s17")
    fun testS18StartWcpThrows() = runScenarios("s18")
    fun testS19Logging() = runScenarios("s19:long", "s19:rejectlog", "s19:many", "s19:vt")
    fun testS20VtFromHash() = runScenarios("s20")
    fun testS21StartWcpPendingBlocksEverything() = runScenarios("s21")
    fun testS22StartWcpRejects() = runScenarios("s22")
    fun testS23ReadyNon200() = runScenarios("s23:404", "s23:403", "s23:500")
    fun testS24StopBetweenMessagesSkipsRest() = runScenarios("s24")
    fun testS25UpSuccessResetsBackoff() = runScenarios("s25")
    fun testS26Up403Stops() = runScenarios("s26")
    fun testS28NonPrintableThrows() = runScenarios("s28:handle", "s28:sc")
    fun testS29SleepFailureStops() = runScenarios("s29:reject", "s29:throw")
    fun testS30TokenInLogIsRedacted() = runScenarios("s30")
    fun testS31StopLogSurvivesLogBudget() = runScenarios("s31")
}
