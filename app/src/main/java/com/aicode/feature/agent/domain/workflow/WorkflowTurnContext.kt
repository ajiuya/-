package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext

sealed interface SessionRef {
    val opaqueId: String
    data class Room(override val opaqueId: String) : SessionRef
    data class External(val owner: String, override val opaqueId: String, val sourceKey: String) : SessionRef
}

interface TurnPersistence {
    suspend fun persistWorkflowState(state: String?)
}

data class WorkflowTurnContext(
    val runId: String,
    val sessionRef: SessionRef,
    val providerId: String?,
    val model: String?,
    val workflowState: String?,
    val persistence: TurnPersistence,
    val workflowId: String? = null,
    val pluginContext: PluginInvocationContext? = null,
    val targetBackendCapture: WorkspaceExecutionContext? = null,
    val checkCurrent: () -> Unit
) {
    fun requireCurrent() {
        checkCurrent()
        targetBackendCapture?.checkCurrent()
        pluginContext?.checkCurrent()
    }
}
