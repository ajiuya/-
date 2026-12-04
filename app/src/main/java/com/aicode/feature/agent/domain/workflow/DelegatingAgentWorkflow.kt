package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.AgentTool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

class DelegatingAgentWorkflow(
    private val builtin: AgentWorkflow,
    private val registry: AgentWorkflowRegistry
) : AgentWorkflow {
    override fun executeEvents(userRequest: String, context: AgentContext, tools: List<AgentTool>): Flow<AgentEvent> = flow {
        context.turn?.requireCurrent()
        emitAll(registry.resolve(context.turn?.workflowId, builtin).executeEvents(userRequest, context, tools))
    }

    override suspend fun estimateContextUsage(context: AgentContext, tools: List<AgentTool>): ContextUsageEstimate? {
        context.turn?.requireCurrent()
        return registry.resolve(context.turn?.workflowId, builtin).estimateContextUsage(context, tools)
    }

    override fun discardCompactionCheckpoint(sessionId: String) = builtin.discardCompactionCheckpoint(sessionId)

    override suspend fun compactSession(sessionId: String, context: AgentContext, tools: List<AgentTool>, onEvent: suspend (AgentEvent) -> Unit): Boolean {
        context.turn?.requireCurrent()
        return registry.resolve(context.turn?.workflowId, builtin).compactSession(sessionId, context, tools, onEvent)
    }

    override suspend fun generateTitle(sessionId: String, request: String): String? = builtin.generateTitle(sessionId, request)

    override suspend fun generateTitle(context: AgentContext, request: String): String? {
        context.turn?.requireCurrent()
        return registry.resolve(context.turn?.workflowId, builtin).generateTitle(context, request)
    }

    override suspend fun generateCommitMessage(diff: String): String? = builtin.generateCommitMessage(diff)
}
