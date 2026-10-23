package dev.rtlume.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.platform.lsp.api.Lsp4jClient
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.psi.PsiManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Makes slang-server's `workspace/codeLens/refresh` actually refresh the displayed lenses (F9, PLAN.md M17 D3).
 *
 * The platform's handler only invalidates CodeVision, but its code lens cache re-requests only when
 * `PsiModificationTracker.modificationCount` changes, so after a quickPick choice the editor kept the old title.
 * `Lsp4jClient.refreshCodeLenses` is `final`, hence the handler is wrapped at [RtlumeLspClientDescriptor.createLsp4jClient].
 * `PsiManager.dropPsiCaches` is the public way to advance the count; it must come before the original
 * handler's invalidation, which is why both run in one EDT block.
 * It is expensive (drops the whole project's PSI caches, updates the Project View from its root, and the write action
 * cancels background reads), so refreshes that arrive while one is already queued are coalesced into it.
 * The constructor parameter `dropCaches` is a test seam; production code uses the default.
 */
internal class RtlumeLsp4jClient(
    project: Project,
    handler: LspServerNotificationsHandler,
    dropCaches: (Project) -> Unit = { PsiManager.getInstance(it).dropPsiCaches() },
) : Lsp4jClient(refreshingHandler(project, handler, dropCaches)) {

    private companion object {
        fun refreshingHandler(
            project: Project,
            handler: LspServerNotificationsHandler,
            dropCaches: (Project) -> Unit,
        ): LspServerNotificationsHandler {
            val pending = AtomicBoolean(false)
            return object : LspServerNotificationsHandler by handler {
                override fun refreshCodeLenses(): CompletableFuture<Void> {
                    if (pending.compareAndSet(false, true)) {
                        ApplicationManager.getApplication().invokeLater {
                            // Cleared first so a refresh arriving while this block runs queues another one.
                            pending.set(false)
                            if (project.isDisposed) return@invokeLater
                            try {
                                dropCaches(project)
                            } finally {
                                // The platform's own invalidation must still happen if the drop fails.
                                handler.refreshCodeLenses()
                            }
                        }
                    }
                    return CompletableFuture.completedFuture(null)
                }
            }
        }
    }
}
