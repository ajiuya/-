package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.workflow.SessionRef
import com.aicode.feature.agent.domain.workflow.WorkflowTurnContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Singleton
class PluginWorkflowEventBus @Inject constructor() {
    internal class Lease(
        val context: PluginInvocationContext,
        val turn: WorkflowTurnContext,
        val workflowId: String
    ) {
        val events = Channel<JsonObject>(64)
        var sequence = -1L
        var terminal = false
        var closed = false
    }

    private val lock = Any()
    private val turns = linkedMapOf<String, Lease>()

    internal fun open(context: PluginInvocationContext, turn: WorkflowTurnContext, workflowId: String): Lease = synchronized(lock) {
        context.checkIntegrity()
        turn.requireCurrent()
        if (turn.runId.isBlank() || turn.runId.length > 128 || turn.sessionRef.opaqueId.isBlank() || context.sessionId.isNullOrBlank()) {
            throw PluginHostException("WORKFLOW_CONTEXT_REQUIRED", "A bound workflow turn is required")
        }
        val ref = turn.sessionRef
        if (ref is SessionRef.Room && context.sessionId != ref.opaqueId ||
            ref is SessionRef.External && (ref.owner.isBlank() || ref.sourceKey.isBlank())) {
            throw PluginHostException("WORKFLOW_CONTEXT_MISMATCH", "Workflow session does not belong to this capture")
        }
        if (turns.containsKey(turn.runId) || turns.values.any {
                it.context.capture.id == context.capture.id && it.context.sourceIdentity == context.sourceIdentity &&
                    it.turn.sessionRef == ref
            }) throw PluginHostException("WORKFLOW_BUSY", "This workflow turn is already active")
        if (turns.size >= 32) throw PluginHostException("WORKFLOW_BUSY", "Too many active workflow turns")
        Lease(context, turn, workflowId).also { turns[turn.runId] = it }
    }

    suspend fun emit(context: PluginInvocationContext, params: JsonObject): JsonElement {
        PluginConversationJson.keys(params, setOf("turnId", "sessionId", "sourceKey", "sequence", "event"))
        val turnId = PluginConversationJson.string(params, "turnId", 128)
        synchronized(lock) {
            val lease = turns[turnId] ?: throw PluginHostException("WORKFLOW_TURN_NOT_FOUND", "Workflow turn is not active")
            if (lease.context.invocationId != context.invocationId || lease.context.sourceIdentity != context.sourceIdentity ||
                lease.context.capture.id != context.capture.id || lease.context.capture.installRevision != context.capture.installRevision ||
                lease.context.capture.contentHash != context.capture.contentHash || lease.context.capture.activationEpoch != context.capture.activationEpoch) {
                throw PluginHostException("WORKFLOW_FORBIDDEN", "Workflow event does not belong to this invocation")
            }
            context.checkIntegrity()
            acceptLocked(lease, params)
        }
        return buildJsonObject { put("ok", true) }
    }

    internal fun accept(lease: Lease, params: JsonObject) = synchronized(lock) { acceptLocked(lease, params) }

    private fun acceptLocked(lease: Lease, params: JsonObject) {
        lease.context.checkCurrent()
        lease.turn.requireCurrent()
        if (turns[lease.turn.runId] !== lease || lease.closed || lease.terminal) {
            throw PluginHostException("WORKFLOW_TURN_FINISHED", "Workflow turn has already ended")
        }
        if (params.toString().length > 256 * 1024) PluginConversationJson.invalid("Workflow event is too large")
        if (PluginConversationJson.string(params, "turnId", 128) != lease.turn.runId ||
            PluginConversationJson.string(params, "sessionId", 256) != lease.turn.sessionRef.opaqueId) {
            throw PluginHostException("WORKFLOW_FORBIDDEN", "Workflow event belongs to another turn or session")
        }
        val sourceKey = PluginConversationJson.optionalString(params, "sourceKey", 256)
        val expectedSource = (lease.turn.sessionRef as? SessionRef.External)?.sourceKey
        if (sourceKey != expectedSource) throw PluginHostException("WORKFLOW_FORBIDDEN", "Workflow event belongs to another source")
        val sequence = PluginConversationJson.long(params, "sequence") ?: PluginConversationJson.invalid("sequence is required")
        if (sequence < 0 || sequence <= lease.sequence) throw PluginHostException("WORKFLOW_EVENT_STALE", "Workflow event is stale or duplicated")
        val event = PluginConversationJson.objectValue(params["event"], "event")
        val type = PluginConversationJson.string(event, "type", 64)
        if (type !in EVENT_TYPES) PluginConversationJson.invalid("Unsupported workflow event")
        if (lease.events.trySend(event).isFailure) throw PluginHostException("WORKFLOW_EVENT_BUSY", "Workflow event consumers are busy")
        lease.sequence = sequence
        lease.terminal = type == "completed" || type == "failed"
    }

    internal fun close(lease: Lease) = synchronized(lock) {
        if (turns[lease.turn.runId] === lease) turns.remove(lease.turn.runId)
        lease.closed = true
        lease.events.close()
    }

    private companion object {
        val EVENT_TYPES = setOf("assistant.delta", "reasoning.delta", "assistant.message", "tool.preparing", "tool.started",
            "tool.progress", "tool.finished", "retrying", "keySwitched", "contextUsage", "compaction.started",
            "compaction.finished", "compaction.failed", "workflowState", "completed", "failed")
    }
}
