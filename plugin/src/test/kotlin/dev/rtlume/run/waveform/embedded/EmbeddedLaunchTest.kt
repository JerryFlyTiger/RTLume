package dev.rtlume.run.waveform.embedded

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.GeneralCommandLine.ParentEnvironmentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ExtensionTestUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.run.waveform.RtlumeWaveformOpener
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

/**
 * M32 C1c: [EmbeddedLaunch]. Never creates the app-level service and never starts its HTTP server (that would trip
 * the platform's thread-leak check); calling `clearLaunch()` on an already existing service is a no-op. The launch comes from [EmbeddedLaunch.testLaunchSource].
 * The `withBridge` tests call the real `prepareLaunch()` on a bridge they build and dispose themselves.
 */
class EmbeddedLaunchTest : RtlumePlatformTestCase() {

    private class FakeHost : EmbeddedWaveformHost {
        override fun isSupported(): Boolean = true
        override fun show(project: Project) {}
    }

    private val token = "0123456789abcdef0123456789abcdef"
    private val launchCalls = AtomicInteger()
    private val shimCalls = AtomicInteger()

    private var savedHomeDir: String? = null
    private var savedMode: RtlumeWaveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
    private var savedTestOverride: Path? = null
    private var savedLaunchSource: ((Project) -> WcpBridge.Launch?)? = null
    private var savedShimSource: (() -> Path?)? = null
    private var savedBridgeSource: ((Project) -> WcpBridge?)? = null
    private var snapshotTaken = false
    private var distDir: Path? = null
    private var shimDir: Path? = null
    private var serviceCreatedBefore: Boolean? = null

    override fun setUp() {
        super.setUp()
        savedHomeDir = RtlumeWaveformOpener.homeDir
        savedMode = RtlumeSettings.getInstance().waveformViewerMode
        savedTestOverride = SurferDistLocator.testOverride
        savedLaunchSource = EmbeddedLaunch.testLaunchSource
        savedShimSource = EmbeddedLaunch.testShimDirSource
        savedBridgeSource = EmbeddedLaunch.testBridgeSource
        EmbeddedLaunch.testBridgeSource = null
        snapshotTaken = true
        RtlumeWaveformOpener.homeDir = null
        RtlumeSettings.getInstance().waveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
        val dist = Files.createTempDirectory("rtlume-c1c-dist")
        distDir = dist
        EmbeddedTestSupport.writeDist(dist)
        SurferDistLocator.testOverride = dist
        val shim = Files.createTempDirectory("rtlume-c1c-shim")
        shimDir = shim
        EmbeddedLaunch.testShimDirSource = { shimCalls.incrementAndGet(); shim }
        EmbeddedLaunch.testLaunchSource = { launchCalls.incrementAndGet(); WcpBridge.Launch("http://127.0.0.1:1/wcp/attach", token) }
        // The light project is shared across the whole test JVM, so another class (e.g. RtlumeWcpBridgeServiceTest)
        // may already have created the service. If this baseline is true, the tearDown assertion cannot discriminate;
        // run this class alone when mutation-testing it.
        serviceCreatedBefore = project.getServiceIfCreated(RtlumeWcpBridgeService::class.java) != null
    }

    override fun tearDown() {
        // Read before super.tearDown(): UsefulTestCase nulls the fields there.
        val taken = snapshotTaken
        val dist = distDir
        val shim = shimDir
        val homeDirSaved = savedHomeDir
        val mode = savedMode
        val override = savedTestOverride
        val launchSrc = savedLaunchSource
        val shimSrc = savedShimSource
        val bridgeSrc = savedBridgeSource
        val createdBefore = serviceCreatedBefore
        try {
            try {
                if (taken) EmbeddedLaunch.testLaunchSource = launchSrc
            } finally {
                try {
                    if (taken) {
                        EmbeddedLaunch.testBridgeSource = bridgeSrc
                        EmbeddedLaunch.testShimDirSource = shimSrc
                    }
                } finally {
                    try {
                        if (taken) SurferDistLocator.testOverride = override
                    } finally {
                        try {
                            if (taken) RtlumeWaveformOpener.homeDir = homeDirSaved
                        } finally {
                            try {
                                if (taken) RtlumeSettings.getInstance().waveformViewerMode = mode
                            } finally {
                                try {
                                    if (dist != null) EmbeddedTestSupport.deleteAndAssertGone(dist)
                                } finally {
                                    if (shim != null) EmbeddedTestSupport.deleteAndAssertGone(shim)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            try {
                if (createdBefore != null) {
                    assertEquals(
                        "prepare must not create the bridge service",
                        createdBefore,
                        project.getServiceIfCreated(RtlumeWcpBridgeService::class.java) != null,
                    )
                }
            } finally {
                super.tearDown()
            }
        }
    }

    private fun registerFakeHost(parent: Disposable = testRootDisposable) {
        ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, listOf<EmbeddedWaveformHost>(FakeHost()), parent)
    }

    private fun noHost() {
        ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, emptyList<EmbeddedWaveformHost>(), testRootDisposable)
    }

    // A1
    fun testEligiblePreparesEnvAndCallsLaunchSourceOnce() {
        registerFakeHost()
        val env = EmbeddedLaunch.prepare(project, darkfield = false)!!
        assertEquals(shimDir.toString(), env.shimDir)
        assertEquals("http://127.0.0.1:1/wcp/attach", env.attachUrl)
        assertEquals(token, env.token)
        assertEquals(1, launchCalls.get())
        assertEquals(1, shimCalls.get())
    }

    // A2
    fun testNoHostReturnsNullAndCallsNoSource() {
        noHost()
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(0, launchCalls.get())
        assertEquals(0, shimCalls.get())
    }

    // A3
    fun testShimSourceNullReturnsNullWithoutLaunch() {
        registerFakeHost()
        EmbeddedLaunch.testShimDirSource = { shimCalls.incrementAndGet(); null }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(1, shimCalls.get())
        assertEquals(0, launchCalls.get())
    }

    // A4
    fun testLaunchSourceNullReturnsNull() {
        registerFakeHost()
        EmbeddedLaunch.testLaunchSource = { launchCalls.incrementAndGet(); null }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(1, launchCalls.get())
    }

    // A5
    fun testDarkfieldReturnsNullWithoutLaunch() {
        registerFakeHost()
        // T4 (K3): this path reaches clear(); tearDown asserts it did not create the app-level bridge service.
        assertNull(EmbeddedLaunch.prepare(project, darkfield = true))
        assertEquals(0, launchCalls.get())
    }

    // A6
    fun testLaunchSourceThrowingIsSwallowed() {
        registerFakeHost()
        EmbeddedLaunch.testLaunchSource = { launchCalls.incrementAndGet(); throw IllegalStateException("boom") }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(1, launchCalls.get())
    }

    // A7
    fun testApplyToPrependsShimAndSetsVariables() {
        val shim = "/shim/dir"
        val commandLine = GeneralCommandLine("slang-server")
        commandLine.environment["PATH"] = "/x" + File.pathSeparator + "/y"
        val env = EmbeddedLaunch.Env(shim, "http://127.0.0.1:1/wcp/attach", token)
        EmbeddedLaunch.applyTo(commandLine, env)
        assertEquals(shim + File.pathSeparator + "/x" + File.pathSeparator + "/y", commandLine.environment["PATH"])
        assertEquals("http://127.0.0.1:1/wcp/attach", commandLine.environment[EmbeddedLaunch.ENV_ATTACH_URL])
        assertEquals(token, commandLine.environment[EmbeddedLaunch.ENV_TOKEN])
        assertEquals(shim, commandLine.environment[EmbeddedLaunch.ENV_SHIM_DIR])
        assertFalse(env.toString().contains(token))
    }

    // A8a (ProcessCanceledException)
    fun testProcessCanceledExceptionIsRethrown() {
        registerFakeHost()
        val pce = ProcessCanceledException()
        EmbeddedLaunch.testLaunchSource = { launchCalls.incrementAndGet(); throw pce }
        val thrown = try {
            EmbeddedLaunch.prepare(project, darkfield = false)
            null
        } catch (e: ProcessCanceledException) {
            e
        }
        assertSame(pce, thrown)
    }

    // A8b (CancellationException)
    fun testCancellationExceptionIsRethrown() {
        registerFakeHost()
        val ce = CancellationException("cancelled")
        EmbeddedLaunch.testLaunchSource = { launchCalls.incrementAndGet(); throw ce }
        val thrown = try {
            EmbeddedLaunch.prepare(project, darkfield = false)
            null
        } catch (e: CancellationException) {
            e
        }
        assertSame(ce, thrown)
    }

    // A9
    fun testLinkageErrorIsSwallowed() {
        registerFakeHost()
        EmbeddedLaunch.testLaunchSource = { launchCalls.incrementAndGet(); throw NoClassDefFoundError("x/Missing") }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(1, launchCalls.get())
    }

    // A10
    fun testShimSourceThrowingIsSwallowedWithoutLaunch() {
        registerFakeHost()
        EmbeddedLaunch.testShimDirSource = { shimCalls.incrementAndGet(); throw IllegalStateException("boom") }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(1, shimCalls.get())
        assertEquals(0, launchCalls.get())
    }

    // T1 (K1): PATH handling in applyTo
    fun testApplyToNoParentEnvironmentAndNoPathUsesShimOnly() {
        val commandLine = GeneralCommandLine("slang-server").withParentEnvironmentType(ParentEnvironmentType.NONE)
        EmbeddedLaunch.applyTo(commandLine, EmbeddedLaunch.Env("/shim/dir", "http://127.0.0.1:1/wcp/attach", token))
        assertEquals("/shim/dir", commandLine.environment["PATH"])
    }

    fun testApplyToInheritedParentPathIsAppended() {
        val commandLine = GeneralCommandLine("slang-server")
        val parentPath = commandLine.effectiveEnvironment["PATH"]
        assertFalse("precondition: the parent environment has a PATH", parentPath.isNullOrEmpty())
        EmbeddedLaunch.applyTo(commandLine, EmbeddedLaunch.Env("/shim/dir", "http://127.0.0.1:1/wcp/attach", token))
        assertEquals("/shim/dir" + File.pathSeparator + parentPath, commandLine.environment["PATH"])
    }

    fun testApplyToEmptyPathUsesShimOnly() {
        val commandLine = GeneralCommandLine("slang-server")
        commandLine.environment["PATH"] = ""
        EmbeddedLaunch.applyTo(commandLine, EmbeddedLaunch.Env("/shim/dir", "http://127.0.0.1:1/wcp/attach", token))
        assertEquals("/shim/dir", commandLine.environment["PATH"])
    }

    // T3 (K2): step 0, project.isDisposed
    fun testDisposedProjectReturnsNullAndTouchesNothingElse() {
        val calls = CopyOnWriteArrayList<String>()
        val proxy = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { self, method, args ->
            when (method.name) {
                "isDisposed" -> true
                "toString" -> "DisposedProjectProxy"
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                else -> {
                    calls.add(method.name)
                    throw AssertionError("unexpected: ${method.name}")
                }
            }
        } as Project
        registerFakeHost()
        assertNull(EmbeddedLaunch.prepare(proxy, darkfield = false))
        assertEquals(emptyList<String>(), calls.toList())
        assertEquals(0, shimCalls.get())
        assertEquals(0, launchCalls.get())
    }

    // ---- T2 (K2): the clear call sites, with a real WcpBridge behind testBridgeSource ----

    /** Own [RtlumeSurferHttpServer] and [WcpBridge] (not the app-level service); everything is disposed and the threads are gone before super.tearDown(). */
    private fun withBridge(body: (WcpBridge) -> Unit) {
        val http = RtlumeSurferHttpServer()
        val bridge = WcpBridge(http)
        try {
            EmbeddedLaunch.testLaunchSource = null
            EmbeddedLaunch.testBridgeSource = { bridge }
            body(bridge)
        } finally {
            try {
                bridge.dispose()
            } finally {
                try {
                    http.dispose()
                } finally {
                    EmbeddedLaunch.testBridgeSource = null
                    assertNoBridgeThreads()
                }
            }
        }
    }

    private fun assertNoBridgeThreads() {
        val prefixes = listOf("RTLume WCP ", "RTLume Surfer HTTP")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var alive: List<String>
        while (true) {
            alive = Thread.getAllStackTraces().keys.filter { t -> t.isAlive && prefixes.any { t.name.startsWith(it) } }.map { it.name }
            if (alive.isEmpty() || System.nanoTime() >= deadline) break
            Thread.sleep(20)
        }
        assertTrue("leftover threads: $alive", alive.isEmpty())
    }

    /** Precondition shared by the T2 cases: a first prepare under eligible conditions leaves the bridge ELIGIBLE. */
    private fun prepareEligibleOnce(bridge: WcpBridge, hostParent: Disposable = testRootDisposable) {
        registerFakeHost(hostParent)
        val env = EmbeddedLaunch.prepare(project, darkfield = false)!!
        assertTrue(env.token.isNotEmpty())
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
    }

    fun testClearOnDarkfield() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        assertNull(EmbeddedLaunch.prepare(project, darkfield = true))
        assertEquals(BridgeState.NONE, bridge.state)
    }

    fun testClearOnExternalMode() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        RtlumeSettings.getInstance().waveformViewerMode = RtlumeWaveformViewerMode.EXTERNAL
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(BridgeState.NONE, bridge.state)
    }

    fun testClearOnShimDirNull() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        EmbeddedLaunch.testShimDirSource = { null }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(BridgeState.NONE, bridge.state)
    }

    fun testClearOnShimDirThrowing() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        EmbeddedLaunch.testShimDirSource = { throw IllegalStateException("boom") }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(BridgeState.NONE, bridge.state)
    }

    fun testClearOnLaunchNull() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        EmbeddedLaunch.testLaunchSource = { null }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(BridgeState.NONE, bridge.state)
    }

    fun testClearOnLaunchThrowing() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        EmbeddedLaunch.testLaunchSource = { throw IllegalStateException("boom") }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(BridgeState.NONE, bridge.state)
    }

    fun testClearOnLaunchLinkageError() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        EmbeddedLaunch.testLaunchSource = { throw NoClassDefFoundError("x/Missing") }
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(BridgeState.NONE, bridge.state)
    }

    fun testCancellationRethrownLeavesBridgeEligible_pce() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        val ex = ProcessCanceledException()
        EmbeddedLaunch.testLaunchSource = { throw ex }
        val thrown = try {
            EmbeddedLaunch.prepare(project, darkfield = false)
            null
        } catch (e: ProcessCanceledException) {
            e
        }
        assertSame(ex, thrown)
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
    }

    fun testCancellationRethrownLeavesBridgeEligible_cancellationException() = withBridge { bridge ->
        prepareEligibleOnce(bridge)
        val ex = CancellationException("x")
        EmbeddedLaunch.testLaunchSource = { throw ex }
        val thrown = try {
            EmbeddedLaunch.prepare(project, darkfield = false)
            null
        } catch (e: CancellationException) {
            e
        }
        assertSame(ex, thrown)
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
    }

    fun testNoHostDoesNotTouchTheBridge() = withBridge { bridge ->
        // While the EP is masked it is read-only and cannot be registered again: mask the fake host under its own
        // disposable, drop it (unmasks), then mask nothing.
        val hostScope = Disposer.newDisposable(testRootDisposable, "fake host")
        try {
            prepareEligibleOnce(bridge, hostScope)
        } finally {
            Disposer.dispose(hostScope)
        }
        noHost()
        assertNull(EmbeddedLaunch.prepare(project, darkfield = false))
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
    }
}
