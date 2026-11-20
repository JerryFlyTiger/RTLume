package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/** Project-level shell around [WcpBridge]. */
@Service(Service.Level.PROJECT)
class RtlumeWcpBridgeService : Disposable {

    val bridge = WcpBridge(service<RtlumeSurferHttpServer>())

    override fun dispose() = bridge.dispose()

    companion object {
        fun getInstance(project: Project): RtlumeWcpBridgeService = project.service()
    }
}
