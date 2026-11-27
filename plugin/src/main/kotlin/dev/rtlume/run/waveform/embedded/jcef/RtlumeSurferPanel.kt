package dev.rtlume.run.waveform.embedded.jcef

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.util.ui.components.BorderLayoutPanel
import dev.rtlume.run.waveform.embedded.RtlumeWcpBridgeService
import dev.rtlume.run.waveform.embedded.SurferDistLocator
import dev.rtlume.run.waveform.embedded.SurferRequestPolicy
import dev.rtlume.run.waveform.embedded.oneLineForLog
import dev.rtlume.run.waveform.embedded.redactPageText
import org.cef.CefSettings
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.network.CefRequest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hosts the Surfer page in a JBCefBrowser (PLAN.md §4 M32 D2). The page url and viewer token are never
 * logged or put in [toString]. CEF handlers run on CEF threads: they only call pure policy functions,
 * [BrowserUtil.browse] and the logger.
 */
class RtlumeSurferPanel(private val project: Project) : BorderLayoutPanel(), Disposable {

    private var vt: String? = null
    private val disposed = AtomicBoolean(false)
    private val blockedCount = AtomicInteger()
    private val consoleCount = AtomicInteger()

    init {
        if (SurferDistLocator.current() == null) {
            addToCenter(JBLabel(NO_DIST))
        } else {
            val page = RtlumeWcpBridgeService.getInstance(project).bridge.openViewer()
            if (page == null) {
                addToCenter(JBLabel(UNAVAILABLE))
            } else {
                vt = page.vt
                val origin = SurferRequestPolicy.originOf(page.url)
                if (origin == null) {
                    addToCenter(JBLabel(UNAVAILABLE))
                    closeViewerOnce()
                } else {
                    var browser: JBCefBrowser? = null
                    try {
                        val b = JBCefBrowser()
                        browser = b
                        Disposer.register(this, b)
                        installHandlers(b, origin)
                        b.loadURL(page.url)
                        addToCenter(b.component)
                    } catch (e: ProcessCanceledException) {
                        closeViewerOnce()
                        browser?.let { Disposer.dispose(it) }
                        throw e
                    } catch (e: Exception) {
                        closeViewerOnce()
                        browser?.let { Disposer.dispose(it) }
                        // No exception message (it can contain the url): class name and top frames only.
                        LOG.warn("Surfer panel could not create its browser: ${e.javaClass.name} at ${e.stackTrace.take(5)}")
                        removeAll()
                        addToCenter(JBLabel(BROWSER_FAILED))
                    }
                }
            }
        }
    }

    private fun installHandlers(browser: JBCefBrowser, origin: String) {
        val client = browser.jbCefClient
        val cef = browser.cefBrowser

        val resourceHandler = object : CefResourceRequestHandlerAdapter() {
            override fun onBeforeResourceLoad(browser: CefBrowser?, frame: CefFrame?, request: CefRequest): Boolean {
                val url = request.url
                if (!SurferRequestPolicy.cancelsResource(url, origin)) return false
                noteBlocked(url)
                return true
            }
        }
        client.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun onBeforeBrowse(
                browser: CefBrowser?, frame: CefFrame?, request: CefRequest, userGesture: Boolean, isRedirect: Boolean,
            ): Boolean {
                val url = request.url
                val nav = SurferRequestPolicy.navigation(url, origin, userGesture, isRedirect)
                if (!SurferRequestPolicy.cancelsNavigation(nav)) return false
                when (nav) {
                    SurferRequestPolicy.Navigation.OPEN_EXTERNALLY -> {
                        try {
                            BrowserUtil.browse(url)
                        } catch (e: ProcessCanceledException) {
                            throw e
                        } catch (e: Exception) {
                            LOG.warn("Surfer page: opening external link failed: " + redactPageText(url))
                        }
                    }
                    else -> noteBlocked(url)
                }
                return true
            }

            override fun getResourceRequestHandler(
                browser: CefBrowser?, frame: CefFrame?, request: CefRequest?, isNavigation: Boolean, isDownload: Boolean,
                requestInitiator: String?, disableDefaultHandling: BoolRef?,
            ): CefResourceRequestHandler = resourceHandler
        }, cef)

        // Scripts can open popups without a gesture, so none is handed to the external browser.
        client.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(browser: CefBrowser?, frame: CefFrame?, targetUrl: String?, targetFrameName: String?): Boolean {
                noteBlocked(targetUrl ?: "")
                return true
            }
        }, cef)

        client.addDisplayHandler(object : CefDisplayHandlerAdapter() {
            override fun onConsoleMessage(browser: CefBrowser?, level: CefSettings.LogSeverity?, message: String?, source: String?, line: Int): Boolean {
                val n = consoleCount.incrementAndGet()
                if (n <= MAX_LOGGED_CONSOLE) {
                    LOG.info("Surfer console [$level] ${oneLineForLog(message)} (${oneLineForLog(source)}:$line)")
                }
                return false
            }
        }, cef)
    }

    private fun noteBlocked(url: String) {
        val n = blockedCount.incrementAndGet()
        if (n <= MAX_LOGGED_BLOCKS) LOG.info("Surfer page request blocked: " + redactPageText(url))
    }

    private fun closeViewerOnce() {
        val token = vt ?: return
        vt = null
        project.getServiceIfCreated(RtlumeWcpBridgeService::class.java)?.bridge?.closeViewer(token)
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        closeViewerOnce()
        val n = blockedCount.get()
        if (n > 0) LOG.info("Surfer page: $n blocked request(s) in total")
        val c = consoleCount.get()
        if (c > MAX_LOGGED_CONSOLE) LOG.info("Surfer page: $c console message(s) in total, ${c - MAX_LOGGED_CONSOLE} not logged")
    }

    override fun toString(): String = "RtlumeSurferPanel"

    private companion object {
        val LOG = Logger.getInstance(RtlumeSurferPanel::class.java)
        const val MAX_LOGGED_BLOCKS = 50
        const val MAX_LOGGED_CONSOLE = 200
        const val UNAVAILABLE =
            "The embedded waveform viewer is unavailable: its local server couldn't start or too many viewers are open."
        const val BROWSER_FAILED = "The embedded browser could not be created. See idea.log."
        const val NO_DIST = "The embedded waveform viewer needs a Surfer build, which wasn't found."
    }
}
