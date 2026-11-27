package dev.rtlume.run.waveform.embedded.jcef

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.jcef.JBCefApp
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.run.waveform.embedded.RtlumeSurferHttpServer
import dev.rtlume.run.waveform.embedded.SurferDistLocator
import java.awt.Component
import java.awt.Container

/**
 * M32 D2 (J3): with no Surfer dist the panel shows the NO_DIST label and never opens a viewer channel.
 * Lives in the jcef package so it may import jcef types; the registration test may not.
 */
class RtlumeSurferPanelNoDistTest : RtlumePlatformTestCase() {

    private var savedOverride: java.nio.file.Path? = null
    private var savedProperty: String? = null

    override fun setUp() {
        savedOverride = SurferDistLocator.testOverride
        savedProperty = System.getProperty("rtlume.surfer.dist")
        super.setUp()
    }

    override fun tearDown() {
        try {
            SurferDistLocator.testOverride = savedOverride
            if (savedProperty == null) System.clearProperty("rtlume.surfer.dist") else System.setProperty("rtlume.surfer.dist", savedProperty!!)
        } finally {
            super.tearDown()
        }
    }

    fun testNoDistShowsLabelAndOpensNoChannel() {
        if (!JBCefApp.isSupported()) {
            println("SKIPPED: JCEF not supported")
            return
        }
        SurferDistLocator.testOverride = null
        System.clearProperty("rtlume.surfer.dist")
        assertNull("precondition: no dist is locatable in this environment", SurferDistLocator.current())

        val channels = ApplicationManager.getApplication().getService(RtlumeSurferHttpServer::class.java).channels
        val before = channels.size
        val panel = RtlumeSurferPanel(project)
        Disposer.register(testRootDisposable, panel)
        try {
            assertEquals("no viewer channel may be opened without a dist", before, channels.size)
            val labels = labelsIn(panel).map { it.text }
            assertTrue("expected the NO_DIST label, got $labels", labels.any { it.contains("needs a Surfer build") })
        } finally {
            Disposer.dispose(panel)
        }
    }

    private fun labelsIn(c: Component): List<JBLabel> =
        (if (c is JBLabel) listOf(c) else emptyList()) +
            ((c as? Container)?.components?.flatMap { labelsIn(it) } ?: emptyList())
}
