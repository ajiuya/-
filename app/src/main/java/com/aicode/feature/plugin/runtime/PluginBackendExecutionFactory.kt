package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

@Singleton
class PluginBackendExecutionFactory @Inject constructor(
    private val backends: ExecutionBackendRegistry,
    private val gateway: Provider<PluginHostGateway>
) {
    suspend fun capture(ref: WorkspaceRef, workspacePath: String, runtimeOwner: RuntimeOwner? = null, checkSource: () -> Unit): ExecutionBackend {
        require(ref.backendKind == WorkspaceRef.BackendKind.PLUGIN)
        checkSource()
        val adapter = backends.findInstance(ref.backendInstanceId) as? PluginExecutionBackendAdapter
            ?: throw CancellationException("Plugin execution backend is unavailable")
        val publication = backends.publication(adapter.id)
            ?: throw CancellationException("Plugin execution backend publication is unavailable")
        if (publication.backend !== adapter) throw CancellationException("Plugin execution backend publication changed")
        fun verify() {
            checkSource()
            publication.checkCurrent()
            adapter.checkCurrent()
        }
        verify()
        val sessionId = runtimeOwner?.takeIf { it.kind == RuntimeOwnerKind.AGENT }?.scopeId
        val context = gateway.get().captureBackendContext(adapter.capture, ref, workspacePath, sessionId, ::verify)
        return try {
            verify()
            adapter.bind(context, ref).also {
                verify()
                context.checkIntegrity()
            }
        } catch (failure: Throwable) {
            context.close()
            throw failure
        }
    }
}
