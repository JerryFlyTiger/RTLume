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
        /**
         * Installs [EmbeddedHostAdapter] as the bridge host on first use. Two threads may both install one;
         * the adapters are equivalent, so no lock.
         */
        fun getInstance(project: Project): RtlumeWcpBridgeService {
            val service = project.service<RtlumeWcpBridgeService>()
            if (service.bridge.host == null) service.bridge.host = EmbeddedHostAdapter(project)
            return service
        }
    }
}
