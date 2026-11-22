package dev.rtlume.run.waveform.embedded

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import junit.framework.TestCase
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs the real shim resource under `/bin/sh` against a local HTTP stub, with a fake `surfer` on PATH.
 * Every child process has a hard deadline and an empty-based environment.
 */
class WcpShimScriptTest : TestCase() {

    private class Req(val method: String, val path: String, val rawQuery: String?, val token: String?, val hasOrigin: Boolean)

    /** Loopback HTTP stub. [block] makes the handler wait (released in [stop]). */
    private class Stub(val status: Int, val body: String, val block: CountDownLatch? = null) {
        val requests = CopyOnWriteArrayList<Req>()
        private val executor: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "wcp-shim-test-stub").also { it.isDaemon = true } }
        private val server: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0)
        val attachUrl: String get() = "http://127.0.0.1:${server.address.port}/wcp/attach"

        init {
            server.executor = executor
            server.createContext("/") { ex: HttpExchange ->
                try {
                    requests.add(
                        Req(
                            ex.requestMethod, ex.requestURI.path, ex.requestURI.rawQuery,
                            ex.requestHeaders.getFirst("X-Rtlume-Token"), ex.requestHeaders.containsKey("Origin"),
                        ),
                    )
                    block?.await(30, TimeUnit.SECONDS)
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                    if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
                } catch (_: java.io.IOException) {
                    // client gave up (curl --max-time)
                } finally {
                    ex.close()
                }
            }
            server.start()
        }

        fun stop() {
            block?.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private class Result(val exit: Int, val marker: List<String>?, val elapsedMillis: Long) {
        val argv: List<String> get() = marker!!.filter { it.startsWith("ARG:") }.map { it.removePrefix("ARG:") }
        val path: String get() = marker!!.first { it.startsWith("PATH:") }.removePrefix("PATH:")
    }

    private lateinit var tmp: Path
    private lateinit var shimDir: Path
    private lateinit var fakeDir: Path
    private lateinit var shim: Path
    private val stubs = ArrayList<Stub>()
    private var runCounter = 0

    private var http: RtlumeSurferHttpServer? = null
    private var bridge: WcpBridge? = null
    private val fakes = ArrayList<FakeSlangWcpServer>()

    private val rwx = PosixFilePermissions.fromString("rwxr-xr-x")
    private val sysPath = "/usr/bin:/bin"

    /** `/bin/sh` always; `/bin/dash` too when it exists (the CI runner's `/bin/sh` is dash). */
    private val shells: List<String> = listOf("/bin/sh") + listOf("/bin/dash").filter { File(it).canExecute() }

    override fun setUp() {
        // Before anything is created: a failing setUp does not get a tearDown.
        assertCurlPresent()
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-shim")
        try {
            // The directory name has a space on purpose: PATH and RTLUME_WCP_SHIM_DIR must cope with it.
            shimDir = tmp.resolve("wcp shim")
            fakeDir = tmp.resolve("fake")
            Files.createDirectories(shimDir)
            Files.createDirectories(fakeDir)
            shim = shimDir.resolve("surfer")
            val content = WcpShimScriptTest::class.java.getResourceAsStream(RtlumeWcpShimInstaller.RESOURCE)!!.use { it.readAllBytes() }
            Files.write(shim, content)
            Files.setPosixFilePermissions(shim, rwx)
            val fake = fakeDir.resolve("surfer")
            Files.writeString(
                fake,
                """
                #!/bin/sh
                {
                  for a in "${'$'}@"; do printf 'ARG:%s\n' "${'$'}a"; done
                  printf 'PATH:%s\n' "${'$'}PATH"
                  if [ -n "${'$'}{RTLUME_WCP_TOKEN+x}" ]; then echo TOKEN:set; else echo TOKEN:unset; fi
                  if [ -n "${'$'}{RTLUME_WCP_ATTACH_URL+x}" ]; then echo ATTACH:set; else echo ATTACH:unset; fi
                  echo "ACTIVE:${'$'}{RTLUME_WCP_SHIM_ACTIVE-}"
                } > "${'$'}FAKE_MARKER"
                exit 0
                """.trimIndent() + "\n",
            )
            Files.setPosixFilePermissions(fake, rwx)
            // macOS stalls the first exec of a freshly written executable: warm up the fake, the shim exec'd
            // directly, and the shim read by each shell (all bounded; the shim exits 127 because it is re-entered).
            val warm = runCmd(listOf(fake.toString()), mapOf("PATH" to sysPath), timeoutSec = 90)
            assertEquals(0, warm.exit)
            val warmExec = runCmd(listOf(shim.toString()), mapOf("PATH" to sysPath, "RTLUME_WCP_SHIM_ACTIVE" to "1"), timeoutSec = 90)
            assertEquals(127, warmExec.exit)
            for (sh in shells) {
                val warmShim = runCmd(listOf(sh, shim.toString()), mapOf("PATH" to sysPath, "RTLUME_WCP_SHIM_ACTIVE" to "1"), timeoutSec = 90)
                assertEquals(127, warmShim.exit)
            }
        } catch (t: Throwable) {
            try {
                EmbeddedTestSupport.deleteAndAssertGone(tmp)
            } catch (e: Throwable) {
                t.addSuppressed(e)
            }
            throw t
        }
    }

    override fun tearDown() {
        // Each cleanup step runs even when an earlier one throws.
        try {
            try {
                bridge?.dispose()
            } finally {
                http?.dispose()
            }
        } finally {
            try {
                var firstError: Throwable? = null
                for (f in fakes) {
                    try {
                        f.close()
                    } catch (e: Throwable) {
                        if (firstError == null) firstError = e else firstError.addSuppressed(e)
                    }
                }
                if (firstError != null) throw firstError
            } finally {
                try {
                    stubs.forEach { it.stop() }
                } finally {
                    try {
                        if (::tmp.isInitialized) EmbeddedTestSupport.deleteAndAssertGone(tmp)
                    } finally {
                        try {
                            if (bridge != null) assertNoLeftoverThreads()
                        } finally {
                            super.tearDown()
                        }
                    }
                }
            }
        }
    }

    private fun assertCurlPresent() {
        // Missing curl must fail the suite, not skip it.
        assertTrue("curl is required for these tests", File("/usr/bin/curl").canExecute() || File("/bin/curl").canExecute())
    }

    private fun assertNoLeftoverThreads() {
        val prefixes = listOf("RTLume WCP ", "RTLume Surfer HTTP", "fake-slang", "wcp-shim-test-stub")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var alive: List<String>
        while (true) {
            alive = Thread.getAllStackTraces().keys.filter { t -> t.isAlive && prefixes.any { t.name.startsWith(it) } }.map { it.name }
            if (alive.isEmpty() || System.nanoTime() >= deadline) break
            Thread.sleep(20)
        }
        assertTrue("leftover threads: $alive", alive.isEmpty())
    }

    private fun stub(status: Int = 200, body: String = "embedded", block: CountDownLatch? = null) =
        Stub(status, body, block).also { stubs.add(it) }

    private fun baseEnv(stub: Stub, marker: Path = tmp.resolve("marker")): MutableMap<String, String> = mutableMapOf(
        "PATH" to "$shimDir:$fakeDir:$sysPath",
        "RTLUME_WCP_ATTACH_URL" to stub.attachUrl,
        "RTLUME_WCP_TOKEN" to "tok123",
        "RTLUME_WCP_SHIM_DIR" to shimDir.toString(),
        "FAKE_MARKER" to marker.toString(),
    )

    /** Runs [cmd] with exactly [env]; a hung child is killed and fails the test. */
    private fun runCmd(cmd: List<String>, env: Map<String, String>, timeoutSec: Long = 30, cwd: Path? = null): Result {
        val marker = Path.of(env["FAKE_MARKER"] ?: tmp.resolve("marker-warm-${runCounter++}").toString())
        Files.deleteIfExists(marker)
        val pb = ProcessBuilder(cmd)
        if (cwd != null) pb.directory(cwd.toFile())
        pb.environment().clear()
        pb.environment().putAll(env)
        if ("FAKE_MARKER" !in env) pb.environment()["FAKE_MARKER"] = marker.toString()
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        val start = System.nanoTime()
        val p = pb.start()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            p.waitFor(5, TimeUnit.SECONDS)
            fail("process did not finish in ${timeoutSec}s: $cmd")
        }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val lines = if (Files.exists(marker)) Files.readAllLines(marker) else null
        Files.deleteIfExists(marker)
        return Result(p.exitValue(), lines, elapsed)
    }

    private fun runShim(env: Map<String, String>, vararg args: String, timeoutSec: Long = 30, shell: String = "/bin/sh"): Result =
        runCmd(listOf(shell, shim.toString()) + args, env, timeoutSec)

    private val initiate = arrayOf("--wcp-initiate", "45678")

    private fun assertFellThrough(r: Result) {
        assertEquals(0, r.exit)
        assertNotNull("fake surfer should have run", r.marker)
    }

    // 1
    fun testEmbeddedAnswerExitsWithoutRunningSurfer() {
        for (sh in shells) {
            val s = stub(200, "embedded")
            val r = runShim(baseEnv(s), *initiate, shell = sh)
            assertEquals(sh, 0, r.exit)
            assertNull(sh, r.marker)
            assertEquals(sh, 1, s.requests.size)
            val q = s.requests[0]
            assertEquals("POST", q.method)
            assertEquals("/wcp/attach", q.path)
            assertEquals("port=45678", q.rawQuery)
            assertEquals("tok123", q.token)
            assertFalse(q.hasOrigin)
        }
    }

    // 2
    fun testExternalAnswerExecsRealSurferWithoutShimDirOnPath() {
        for (sh in shells) {
            val s = stub(200, "external")
            val r = runShim(baseEnv(s), *initiate, shell = sh)
            assertEquals(sh, 0, r.exit)
            assertNotNull(sh, r.marker)
            assertEquals(listOf("--wcp-initiate", "45678"), r.argv)
            assertEquals("$fakeDir:$sysPath", r.path)
            assertTrue(r.marker!!.contains("TOKEN:unset"))
            assertTrue(r.marker.contains("ATTACH:unset"))
            assertTrue(r.marker.contains("ACTIVE:1"))
            assertEquals(sh, 1, s.requests.size)
        }
    }

    // 3
    fun testMissingAttachUrlFallsThroughWithoutRequest() {
        val s = stub()
        val env = baseEnv(s)
        env.remove("RTLUME_WCP_ATTACH_URL")
        assertFellThrough(runShim(env, *initiate))
        assertEquals(0, s.requests.size)
    }

    fun testMissingTokenFallsThroughWithoutRequest() {
        val s = stub()
        val env = baseEnv(s)
        env.remove("RTLUME_WCP_TOKEN")
        assertFellThrough(runShim(env, *initiate))
        assertEquals(0, s.requests.size)
    }

    // 4
    private fun assertArgvPassedThrough(vararg args: String) {
        val s = stub()
        val r = runShim(baseEnv(s), *args)
        assertFellThrough(r)
        assertEquals(args.toList(), r.argv)
        assertEquals(0, s.requests.size)
    }

    fun testWrongShapeNotInitiateFlag() = assertArgvPassedThrough("foo.vcd")

    fun testWrongShapeInitiateWithoutPort() = assertArgvPassedThrough("--wcp-initiate")

    fun testWrongShapeInitiateWithExtraArgument() = assertArgvPassedThrough("--wcp-initiate", "45678", "extra")

    // T3
    fun testWrongShapeOtherFlagWithPortPassedThrough() = assertArgvPassedThrough("--other", "45678")

    // T6: the port must be digits only (no curl globbing, no injection into the URL)
    fun testNonNumericPortGlobPassedThrough() = assertArgvPassedThrough("--wcp-initiate", "[1-3]")

    fun testNonNumericPortLettersPassedThrough() = assertArgvPassedThrough("--wcp-initiate", "12a")

    fun testNonNumericPortInMiddlePassedThrough() = assertArgvPassedThrough("--wcp-initiate", "4a5")

    fun testNonNumericPortLeadingMinusPassedThrough() = assertArgvPassedThrough("--wcp-initiate", "-1")

    fun testEmptyPortPassedThrough() = assertArgvPassedThrough("--wcp-initiate", "")

    // T7: the token travels on stdin, curl ignores .curlrc (-q first) and URL globbing
    fun testCurlInvocationHasNoTokenInArgvAndReadsConfigFromStdin() {
        val curlDir = tmp.resolve("fakecurl")
        Files.createDirectories(curlDir)
        val curl = curlDir.resolve("curl")
        Files.writeString(
            curl,
            """
            #!/bin/sh
            for a in "${'$'}@"; do printf '%s\n' "${'$'}a"; done > "${'$'}CURL_ARGV"
            cat > "${'$'}CURL_STDIN"
            echo embedded
            exit 0
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(curl, rwx)
        val argvFile = tmp.resolve("curl-argv")
        val stdinFile = tmp.resolve("curl-stdin")
        // Warm up the fake curl (bounded); it reads stdin from /dev/null here.
        val warm = runCmd(
            listOf(curl.toString()),
            mapOf("PATH" to sysPath, "CURL_ARGV" to argvFile.toString(), "CURL_STDIN" to stdinFile.toString()),
            timeoutSec = 90,
        )
        assertEquals(0, warm.exit)
        Files.deleteIfExists(argvFile)
        Files.deleteIfExists(stdinFile)
        val s = stub(200, "external")
        val env = baseEnv(s)
        env["PATH"] = "$shimDir:$curlDir:$fakeDir:$sysPath"
        env["CURL_ARGV"] = argvFile.toString()
        env["CURL_STDIN"] = stdinFile.toString()
        val r = runShim(env, *initiate)
        assertEquals(0, r.exit)
        assertNull("fake curl answered embedded", r.marker)
        assertEquals(0, s.requests.size)
        val argv = Files.readAllLines(argvFile)
        assertEquals(argv.toString(), "-q", argv.first())
        for (want in listOf("-g", "--noproxy", "*", "--max-time", "3", "-K", "-")) {
            assertTrue("curl argv lacks '$want': $argv", want in argv)
        }
        assertTrue("curl argv: $argv", argv.none { it.contains("tok123") })
        assertEquals(listOf("header = \"X-Rtlume-Token: tok123\""), Files.readAllLines(stdinFile))
    }

    // 5
    fun testProxyEnvironmentIsIgnored() {
        val s = stub(200, "embedded")
        val env = baseEnv(s)
        for (k in listOf("http_proxy", "HTTP_PROXY", "all_proxy", "ALL_PROXY")) env[k] = "http://127.0.0.1:1"
        val r = runShim(env, *initiate)
        assertEquals(0, r.exit)
        assertNull(r.marker)
        assertEquals(1, s.requests.size)
        assertEquals("port=45678", s.requests[0].rawQuery)
        assertEquals("tok123", s.requests[0].token)
    }

    // 6
    fun testNon2xxFallsThrough() {
        val s = stub(403, "")
        assertFellThrough(runShim(baseEnv(s), *initiate))
        assertEquals(1, s.requests.size)
    }

    fun testServerErrorWithEmbeddedBodyFallsThrough() {
        val s = stub(500, "embedded")
        assertFellThrough(runShim(baseEnv(s), *initiate))
        assertEquals(1, s.requests.size)
    }

    // 7
    fun testConnectionRefusedFallsThrough() {
        val s = stub()
        val port = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { it.localPort }
        val env = baseEnv(s)
        env["RTLUME_WCP_ATTACH_URL"] = "http://127.0.0.1:$port/wcp/attach"
        assertFellThrough(runShim(env, *initiate))
        assertEquals(0, s.requests.size)
    }

    // 8
    private fun assertBodyFallsThrough(body: String) {
        val s = stub(200, body)
        assertFellThrough(runShim(baseEnv(s), *initiate))
        assertEquals("body '$body'", 1, s.requests.size)
    }

    fun testBodyEmbedded2FallsThrough() = assertBodyFallsThrough("embedded2")

    fun testEmptyBodyFallsThrough() = assertBodyFallsThrough("")

    fun testUppercaseBodyFallsThrough() = assertBodyFallsThrough("EMBEDDED")

    fun testEmbeddedWithTrailingNewlineIsEmbedded() {
        val s = stub(200, "embedded\n")
        val r = runShim(baseEnv(s), *initiate)
        assertEquals(0, r.exit)
        assertNull(r.marker)
        assertEquals(1, s.requests.size)
    }

    // 9
    fun testNoCurlFallsThroughWithoutRequest() {
        val s = stub()
        val env = baseEnv(s)
        env["PATH"] = "$shimDir:$fakeDir"
        assertFellThrough(runShim(env, *initiate))
        assertEquals(0, s.requests.size)
    }

    // 10
    fun testRecursionGuardWhenShimDirUnknown() {
        val s = stub(200, "external")
        val env = baseEnv(s)
        env.remove("RTLUME_WCP_SHIM_DIR")
        env["PATH"] = "$shimDir:$sysPath"
        val r = runCmd(listOf("/bin/sh", "-c", "surfer --wcp-initiate 45678"), env)
        assertEquals(127, r.exit)
        assertNull(r.marker)
    }

    fun testRecursionGuardWhenAlreadyActive() {
        val s = stub(200, "embedded")
        val env = baseEnv(s)
        env["RTLUME_WCP_SHIM_ACTIVE"] = "1"
        val r = runShim(env, *initiate)
        assertEquals(127, r.exit)
        assertEquals(0, s.requests.size)
        assertNull(r.marker)
    }

    fun testNoOtherSurferOnPathFailsInsteadOfLooping() {
        for (sh in shells) {
            val s = stub(200, "external")
            val env = baseEnv(s)
            env["PATH"] = "$shimDir:$sysPath"
            val r = runShim(env, *initiate, shell = sh)
            assertTrue("$sh exit was ${r.exit}", r.exit != 0)
            assertNull(sh, r.marker)
        }
    }

    // T5: PATH loop, looked at through what the fake surfer sees (no attach URL, so no curl involved)
    private fun envNoAttach(path: String): MutableMap<String, String> = mutableMapOf(
        "PATH" to path,
        "RTLUME_WCP_TOKEN" to "tok123",
        "RTLUME_WCP_SHIM_DIR" to shimDir.toString(),
        "FAKE_MARKER" to tmp.resolve("marker").toString(),
    )

    fun testPathGlobCharactersAreNotExpanded() {
        val r = runShim(envNoAttach("$shimDir:$fakeDir:/usr/b?n:/bin"), *initiate)
        assertFellThrough(r)
        assertEquals("$fakeDir:/usr/b?n:/bin", r.path)
    }

    fun testShimDirTwiceOnPathIsRemovedEverywhere() {
        val r = runShim(envNoAttach("$shimDir:$fakeDir:$sysPath:$shimDir"), *initiate)
        assertFellThrough(r)
        assertEquals("$fakeDir:$sysPath", r.path)
    }

    fun testPathOfOnlyShimDirDoesNotRunSurferFromCwd() {
        for (sh in shells) {
            // cwd holds a fake surfer: an empty PATH must not make sh look there.
            val r = runCmd(listOf(sh, shim.toString()) + initiate, envNoAttach(shimDir.toString()), cwd = fakeDir)
            assertEquals(sh, 127, r.exit)
            assertNull(sh, r.marker)
        }
    }

    // 11
    fun testUnresponsiveServerTimesOutAndFallsThrough() {
        val s = stub(200, "embedded", CountDownLatch(1))
        val r = runShim(baseEnv(s), *initiate, timeoutSec = 15)
        assertFellThrough(r)
        assertTrue("elapsed ${r.elapsedMillis} ms", r.elapsedMillis >= 2_000)
        assertTrue("elapsed ${r.elapsedMillis} ms", r.elapsedMillis < 8_000)
        assertEquals(1, s.requests.size)
    }

    // 12
    fun testLaunchedThroughPathWithSpaceInDirectoryEmbedded() {
        val s = stub(200, "embedded")
        val r = runCmd(listOf("/bin/sh", "-c", "surfer --wcp-initiate 45678"), baseEnv(s))
        assertEquals(0, r.exit)
        assertNull(r.marker)
        assertEquals(1, s.requests.size)
    }

    fun testLaunchedThroughPathWithSpaceInDirectoryExternal() {
        val s = stub(200, "external")
        val r = runCmd(listOf("/bin/sh", "-c", "surfer --wcp-initiate 45678"), baseEnv(s))
        assertEquals(0, r.exit)
        assertNotNull(r.marker)
        assertEquals(listOf("--wcp-initiate", "45678"), r.argv)
        assertEquals("$fakeDir:$sysPath", r.path)
    }

    // 13
    fun testRealBridgeTokenIsOneShot() {
        val http = RtlumeSurferHttpServer().also { this.http = it }
        http.ensureStarted()!!
        val bridge = WcpBridge(
            http,
            WcpTcpSession.Timings(connectRetryMillis = 10, connectTimeoutMillis = 1_500, greetingTimeoutMillis = 3_000, writeGapMillis = 5),
        ).also { this.bridge = it }
        val fake = FakeSlangWcpServer.listening().also { fakes.add(it) }
        val launch = bridge.prepareLaunch()!!
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
        val env = mutableMapOf(
            "PATH" to "$shimDir:$fakeDir:$sysPath",
            "RTLUME_WCP_ATTACH_URL" to launch.attachUrl,
            "RTLUME_WCP_TOKEN" to launch.token,
            "RTLUME_WCP_SHIM_DIR" to shimDir.toString(),
            "FAKE_MARKER" to tmp.resolve("marker").toString(),
        )
        val first = runShim(env, "--wcp-initiate", fake.port.toString())
        assertEquals(0, first.exit)
        assertNull(first.marker)
        assertTrue("slang should have been connected", fake.awaitAccepted(10_000))
        assertTrue("state was ${bridge.state}", bridge.state == BridgeState.CONNECTING || bridge.state == BridgeState.LINKED)
        val second = runShim(env, "--wcp-initiate", fake.port.toString())
        assertFellThrough(second)
        assertEquals(listOf("--wcp-initiate", fake.port.toString()), second.argv)
    }
}
