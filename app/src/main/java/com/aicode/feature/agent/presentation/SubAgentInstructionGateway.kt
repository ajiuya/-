package com.aicode.feature.agent.presentation

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import javax.inject.Inject

class SubAgentInstructionGateway @Inject constructor(
    private val sessions: SessionUseCase,
    private val events: SubAgentEventBus
) {
    suspend fun send(
        parentId: String?,
        childId: String,
        text: String,
        cancellationDetail: String = "",
        enqueueUserRequest: (
            childId: String, body: String, workspacePath: String, instructionId: String, onAcceptance: (String?) -> Unit
        ) -> Unit
    ): SubAgentInstructionResult {
        coroutineContext.ensureActive()
        val body = text.trim()
        if (body.isEmpty()) return SubAgentInstructionResult(false, SubAgentInstructionFailure.EMPTY)
        if (parentId == null) return SubAgentInstructionResult(false, SubAgentInstructionFailure.SESSION_MISSING)
        return try {
            val child = sessions.getSessionById(childId)
                ?: return SubAgentInstructionResult(false, SubAgentInstructionFailure.SESSION_MISSING)
            val parent = sessions.getSessionById(parentId)
                ?: return SubAgentInstructionResult(false, SubAgentInstructionFailure.SESSION_MISSING)
            if (child.parentId != parentId || child.workspacePath != parent.workspacePath ||
                child.hasInvalidWorkspaceIdentity || parent.hasInvalidWorkspaceIdentity || child.workspaceRef != parent.workspaceRef) {
                return SubAgentInstructionResult(false, SubAgentInstructionFailure.NOT_OWNED)
            }
            coroutineContext.ensureActive()
            val accepted = withContext(NonCancellable) {
                val instruction = SubAgentEvent(
                    subSessionId = childId,
                    parentSessionId = parentId,
                    type = SubAgentEventType.MESSAGE_FROM_PARENT,
                    detail = body,
                    origin = "USER"
                )
                val entry = events.recordForDisplay(instruction)
                val decision = CompletableDeferred<String?>()
                try {
                    enqueueUserRequest(childId, body, child.workspacePath, instruction.eventId) { decision.complete(it) }
                } catch (failure: Exception) {
                    decision.completeExceptionally(failure)
                }
                var sent = false
                try {
                    sent = decision.await() == childId
                    sent
                } finally {
                    if (!sent) events.recordForDisplay(SubAgentEvent(
                        subSessionId = childId,
                        parentSessionId = parentId,
                        type = SubAgentEventType.INSTRUCTION_CANCELLED,
                        detail = cancellationDetail,
                        instructionId = instruction.eventId,
                        generation = entry?.generation,
                        parentGeneration = entry?.parentGeneration
                    ))
                }
            }
            coroutineContext.ensureActive()
            if (accepted) SubAgentInstructionResult(true)
            else SubAgentInstructionResult(false, SubAgentInstructionFailure.SEND_FAILED)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            FileLogger.e("SubAgentInstruction", "Could not accept user instruction: child=$childId", error)
            SubAgentInstructionResult(false, SubAgentInstructionFailure.SEND_FAILED)
        }
    }
}
