package com.aicode.feature.plugin.runtime

import android.os.SystemClock
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.provider.RetryErrorInfo
import com.aicode.feature.agent.domain.provider.RetryErrorKind
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.domain.workflow.AgentWorkflow
import com.aicode.feature.agent.domain.workflow.SessionRef
import com.aicode.feature.agent.domain.workflow.WorkflowTurnContext
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginJson
import com.aicode.feature.plugin.domain.PluginWorkflowDefinition
import java.util.UUID
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class PluginAgentWorkflowAdapter(
    private val capture: PluginCapture,
    val definition: PluginWorkflowDefinition,
    private val runtime: PluginRuntimeManager,
    private val events: PluginWorkflowEventBus,
    private val gateway: Provider<PluginHostGateway>,
    private val checkPublication: () -> Unit
) : AgentWorkflow {
    override fun executeEvents(userRequest: String, context: AgentContext, tools: List<AgentTool>): Flow<AgentEvent> = channelFlow {
        var lease: PluginWorkflowEventBus.Lease? = null
        var terminal = false
        try {
            val turn = requireTurn(context)
            val invocation = requireNotNull(turn.pluginContext)
            val currentLease = events.open(invocation, turn, definition.key)
            lease = currentLease
            val args = turnArguments(context, turn, buildJsonObject { put("userRequest", userRequest); put("recentMessages", history(context.history)) })
            val state = StreamState()
            val reader = launch {
                try {
                    try {
                        runtime.invokeStream(capture, definition.runtime, definition.handlers.startTurn, args,
                            invocation.runtimeContext(), { method, params -> hostCall(invocation, method, params) },
                            method = "workflow.invoke", timeoutMs = TURN_TIMEOUT_MS).collect { chunk ->
                            requireTurn(context)
                            val envelope = if (chunk.meta.containsKey("turnId")) chunk.meta else if (chunk.payload.isNotEmpty()) {
                                PluginConversationJson.objectValue(PluginJson.parse(PluginBinaryCodec.decodeUtf8(chunk.payload)), "workflow event")
                            } else null
                            if (envelope != null) events.accept(currentLease, envelope)
                        }
                        currentLease.events.close()
                    } catch (_: PluginRequestNotSentException) {
                        requireTurn(context)
                        val response = runtime.invoke(capture, definition.runtime, definition.handlers.startTurn, args,
                            invocation.runtimeContext(), { method, params -> hostCall(invocation, method, params) },
                            method = "workflow.invoke", timeoutMs = TURN_TIMEOUT_MS)
                        requireTurn(context)
                        val root = PluginConversationJson.objectValue(response, "workflow response")
                        if (root.containsKey("turnId")) events.accept(currentLease, root)
                        else if (PluginConversationJson.boolean(root, "accepted") != true) {
                            throw PluginHostException("PLUGIN_WORKFLOW_REJECTED", "Plugin did not accept the workflow turn")
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { currentLease.events.close(failure) }
            }
            try {
                withTimeout(TURN_TIMEOUT_MS) {
                    for (event in currentLease.events) {
                        requireTurn(context)
                        val mapped = mapEvent(event, state, turn)
                        if (mapped === AgentEvent.Completed && (state.text.isNotEmpty() || state.reasoning.isNotEmpty())) {
                            val messageId = "plugin-final-${UUID.randomUUID()}"
                            state.messages.add(messageId)
                            state.checkBudget()
                            send(AgentEvent.AssistantText(state.text.toString(), reasoning = state.reasoning.toString(), messageId = messageId))
                            state.resetAssistant()
                        }
                        if (mapped != null) {
                            send(mapped)
                            if (mapped is AgentEvent.ToolCallStarted) {
                                // These timestamps mark receipt of the plugin's report, not native execution.
                                send(AgentEvent.ToolExecutionStarted(mapped.id, System.currentTimeMillis(), SystemClock.elapsedRealtime()))
                            }
                        }
                        if (mapped === AgentEvent.Completed || mapped is AgentEvent.Failed) {
                            terminal = true
                            break
                        }
                    }
                }
                if (!terminal) send(AgentEvent.Failed("Plugin workflow ended without a terminal event", "PLUGIN_WORKFLOW_NO_TERMINAL"))
            } finally {
                reader.cancelAndJoin()
            }
        } catch (_: TimeoutCancellationException) {
            if (lease != null && !terminal) cancelTurn(context)
            send(AgentEvent.Failed("Plugin workflow timed out waiting for a terminal event", "PLUGIN_WORKFLOW_TIMEOUT"))
        } catch (cancelled: CancellationException) {
            val active = lease
            if (active != null && !terminal) cancelTurn(context)
            throw cancelled
        } catch (failure: Exception) {
            send(AgentEvent.Failed("Plugin workflow failed", (failure as? PluginHostException)?.code
                ?: (failure as? PluginProcessException)?.code ?: "PLUGIN_WORKFLOW_FAILED"))
        } finally {
            lease?.let(events::close)
        }
    }

    override suspend fun compactSession(sessionId: String, context: AgentContext, tools: List<AgentTool>, onEvent: suspend (AgentEvent) -> Unit): Boolean {
        val handler = definition.handlers.compact ?: return false
        if (!definition.capabilities.compaction) return false
        val turn = requireTurn(context)
        val attemptId = "plugin:${turn.runId}:compact"
        onEvent(AgentEvent.CompactionStarted(context.lastInputTokens, attemptId))
        return try {
            val result = control(context, handler, JsonObject(emptyMap()))
            val root = PluginConversationJson.objectValue(result, "compaction result")
            if (PluginConversationJson.boolean(root, "ok") != true) {
                onEvent(AgentEvent.CompactionFailed("Plugin compaction was not confirmed", attemptId))
                false
            } else {
                persistState(root, turn)
                onEvent(AgentEvent.CompactionFinished(attemptId))
                PluginConversationJson.boolean(root, "compacted") ?: true
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { onEvent(AgentEvent.CompactionFailed("Plugin compaction failed", attemptId)); false }
    }

    override suspend fun generateTitle(sessionId: String, request: String): String? = null

    override suspend fun generateTitle(context: AgentContext, request: String): String? {
        val handler = definition.handlers.generateTitle ?: return null
        if (!definition.capabilities.titleGeneration) return null
        val root = PluginConversationJson.objectValue(control(context, handler, buildJsonObject { put("userRequest", request) }), "title result")
        requireTurn(context)
        return PluginConversationJson.optionalString(root, "title", 200)?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun generateCommitMessage(diff: String): String? = null

    private suspend fun cancelTurn(context: AgentContext) {
        if (runCatching { requireTurn(context) }.isFailure) return
        withContext(NonCancellable) {
            withTimeoutOrNull(CANCEL_TIMEOUT_MS) {
                runCatching {
                    val turn = requireTurn(context)
                    val invocation = requireNotNull(turn.pluginContext)
                    runtime.invoke(capture, definition.runtime, definition.handlers.cancelTurn,
                        turnArguments(context, turn, buildJsonObject { put("reason", "cancelled") }),
                        invocation.runtimeContext(), { method, params -> hostCall(invocation, method, params) },
                        method = "workflow.invoke", timeoutMs = CANCEL_TIMEOUT_MS)
                }
            }
        }
    }

    private suspend fun control(context: AgentContext, handler: String, arguments: JsonObject): JsonElement {
        val turn = requireTurn(context)
        val invocation = requireNotNull(turn.pluginContext)
        return invocation.whileCurrent {
            runtime.invoke(capture, definition.runtime, handler, turnArguments(context, turn, arguments), invocation.runtimeContext(),
                { method, params -> hostCall(invocation, method, params) }, method = "workflow.invoke", timeoutMs = CANCEL_TIMEOUT_MS)
                .also { requireTurn(context) }
        }
    }

    private suspend fun hostCall(context: PluginInvocationContext, method: String, params: JsonObject): JsonElement =
        if (method == "host.workflow.emit") events.emit(context, params) else gateway.get().call(context, method, params)

    private fun requireTurn(context: AgentContext): WorkflowTurnContext {
        checkPublication()
        capture.checkActive()
        val turn = context.turn ?: throw PluginHostException("WORKFLOW_CONTEXT_REQUIRED", "Workflow requires a captured turn")
        turn.requireCurrent()
        val invocation = turn.pluginContext ?: throw PluginHostException("WORKFLOW_CONTEXT_REQUIRED", "Workflow plugin invocation is missing")
        invocation.checkIntegrity()
        if (turn.workflowId != definition.key || invocation.capture.id != capture.id ||
            invocation.capture.installRevision != capture.installRevision || invocation.capture.contentHash != capture.contentHash ||
            invocation.capture.activationEpoch != capture.activationEpoch || invocation.workspacePath != context.projectRoot ||
            context.sessionId != invocation.sessionId || turn.targetBackendCapture == null) {
            throw PluginHostException("WORKFLOW_CONTEXT_MISMATCH", "Workflow turn does not match this publication or source")
        }
        val ref = turn.sessionRef
        if (ref is SessionRef.External && (ref.owner.isBlank() || ref.sourceKey.isBlank())) {
            throw PluginHostException("WORKFLOW_CONTEXT_MISMATCH", "External session source is missing")
        }
        return turn
    }

    private fun turnArguments(context: AgentContext, turn: WorkflowTurnContext, extras: JsonObject): JsonObject = buildJsonObject {
        put("turnId", turn.runId); put("sessionId", turn.sessionRef.opaqueId)
        (turn.sessionRef as? SessionRef.External)?.let { put("sourceKey", it.sourceKey) }
        put("workflowId", definition.key); put("workspacePath", context.projectRoot)
        turn.providerId?.let { put("providerId", it) }; turn.model?.let { put("model", it) }
        context.reasoningEffort?.let { put("reasoningEffort", it) }
        turn.workflowState?.let { put("workflowState", stateElement(it)) }
        extras.forEach { (key, value) -> put(key, value) }
    }

    private suspend fun mapEvent(event: JsonObject, state: StreamState, turn: WorkflowTurnContext): AgentEvent? {
        turn.requireCurrent()
        fun text(key: String, max: Int = 128 * 1024) = PluginConversationJson.optionalString(event, key, max)
        fun count(key: String) = PluginConversationJson.int(event, key, 0, 0, Int.MAX_VALUE)
        return when (val type = PluginConversationJson.string(event, "type", 64)) {
            "assistant.delta" -> {
                val accumulated = text("accumulated")
                if (accumulated != null) { state.text.setLength(0); state.text.append(accumulated) }
                else state.text.append(text("text") ?: text("delta").orEmpty())
                state.checkBudget(); AgentEvent.AssistantDelta(state.text.toString())
            }
            "reasoning.delta" -> {
                val accumulated = text("accumulated")
                if (accumulated != null) { state.reasoning.setLength(0); state.reasoning.append(accumulated) }
                else state.reasoning.append(text("text") ?: text("delta").orEmpty())
                state.checkBudget(); AgentEvent.ReasoningDelta(state.reasoning.toString())
            }
            "assistant.message" -> {
                val id = PluginConversationJson.string(event, "messageId", 256)
                if (!state.messages.add(id)) throw PluginHostException("WORKFLOW_EVENT_STALE", "Assistant message was already committed")
                val result = AgentEvent.AssistantText(text("content") ?: state.text.toString(), parseToolCalls(event["toolCalls"]),
                    text("reasoning") ?: state.reasoning.toString(), signature = text("signature").orEmpty(),
                    inputTokens = count("inputTokens"), outputTokens = count("outputTokens"), cachedInputTokens = count("cachedInputTokens"),
                    thinkingBlocksJson = text("thinkingBlocksJson").orEmpty(), messageId = id)
                persistState(event, turn)
                state.resetAssistant()
                result
            }
            "tool.preparing" -> AgentEvent.ToolCallPreparing(PluginConversationJson.string(event, "toolName", 128))
            "tool.started" -> {
                val id = PluginConversationJson.string(event, "callId", 128)
                if (state.tools.containsKey(id) || state.finishedTools.contains(id) || state.tools.size >= 64) {
                    throw PluginHostException("WORKFLOW_EVENT_STALE", "Tool call is duplicated or exceeds the active limit")
                }
                val name = PluginConversationJson.string(event, "toolName", 128)
                state.tools[id] = ToolState(name)
                AgentEvent.ToolCallStarted(id, name, text("argsPreview") ?: payloadText(event["arguments"]).orEmpty(), text("actionTitle", 200))
            }
            "tool.progress" -> {
                val id = PluginConversationJson.string(event, "callId", 128)
                val tool = state.tools[id] ?: throw PluginHostException("WORKFLOW_EVENT_STALE", "Tool call is not active")
                val accumulated = text("accumulated")
                if (accumulated != null) { tool.output.setLength(0); tool.output.append(accumulated) }
                else tool.output.append(text("chunk") ?: text("text").orEmpty())
                state.checkBudget(); AgentEvent.ToolCallProgress(id, tool.name, tool.output.toString())
            }
            "tool.finished" -> {
                val id = PluginConversationJson.string(event, "callId", 128)
                val tool = state.tools.remove(id) ?: throw PluginHostException("WORKFLOW_EVENT_STALE", "Tool call is not active")
                state.finishedTools.add(id)
                AgentEvent.ToolCallFinished(id, tool.name, payloadText(event["result"]).orEmpty(),
                    PluginConversationJson.boolean(event, "isError") ?: (text("status", 32) == "error"), text("argsPreview"),
                    actionTitle = text("actionTitle", 200))
            }
            "retrying" -> {
                state.resetAssistant()
                AgentEvent.Retrying(count("attempt"), count("maxRetries"), RetryErrorInfo(RetryErrorKind.UNKNOWN))
            }
            "keySwitched" -> {
                state.resetAssistant()
                AgentEvent.KeySwitched(count("newIndex"), count("total"))
            }
            "contextUsage" -> AgentEvent.ContextUsage(count("inputTokens"), count("inputBudget"), PluginConversationJson.boolean(event, "estimated") ?: false)
            "compaction.started" -> AgentEvent.CompactionStarted(count("estimatedTokens"), compactionId(event, turn))
            "compaction.finished" -> { persistState(event, turn); AgentEvent.CompactionFinished(compactionId(event, turn)) }
            "compaction.failed" -> AgentEvent.CompactionFailed(text("message", 1000) ?: "Plugin compaction failed", compactionId(event, turn))
            "workflowState" -> { persistState(event, turn); null }
            "completed" -> {
                if (state.tools.isNotEmpty()) throw PluginHostException("PLUGIN_WORKFLOW_INCOMPLETE", "Workflow completed with unfinished tools")
                persistState(event, turn); AgentEvent.Completed
            }
            "failed" -> AgentEvent.Failed(text("message", 1000) ?: "Plugin workflow failed", text("reasonCode", 64))
            else -> throw PluginHostException("PARAM_INVALID", "Unsupported workflow event: $type")
        }
    }

    private fun compactionId(event: JsonObject, turn: WorkflowTurnContext): String =
        PluginConversationJson.optionalString(event, "attemptId", 128)?.let { "${turn.runId}:$it" } ?: "${turn.runId}:compact"

    private suspend fun persistState(event: JsonObject, turn: WorkflowTurnContext) {
        if (!event.containsKey("workflowState")) return
        turn.requireCurrent()
        val raw = event["workflowState"] ?: JsonNull
        val state = raw.takeUnless { it is JsonNull }?.toString()
        if (state != null && state.length > 32 * 1024) PluginConversationJson.invalid("Workflow state is too large")
        if (!isStateValue(raw)) PluginConversationJson.invalid("Workflow state must be valid JSON")
        turn.persistence.persistWorkflowState(state)
        turn.requireCurrent()
    }

    private fun parseToolCalls(raw: JsonElement?): List<ToolCall> {
        if (raw == null) return emptyList()
        val array = raw as? JsonArray ?: PluginConversationJson.invalid("toolCalls must be an array")
        if (array.size > 64) PluginConversationJson.invalid("Too many tool calls")
        val ids = mutableSetOf<String>()
        return array.map { element ->
            val obj = PluginConversationJson.objectValue(element, "tool call")
            val id = PluginConversationJson.string(obj, "id", 128)
            if (!ids.add(id)) PluginConversationJson.invalid("Duplicate tool call ID")
            ToolCall(id, PluginConversationJson.string(obj, "name", 128),
                obj["arguments"]?.let { PluginConversationJson.objectValue(it, "tool arguments") }.orEmpty())
        }
    }

    private fun history(messages: List<AgentMessage>): JsonArray = JsonArray(messages.takeLast(20).map { message ->
        buildJsonObject {
            when (message) {
                is AgentMessage.UserMessage -> { put("id", message.id); put("role", "user"); put("content", message.content.take(4000)) }
                is AgentMessage.AssistantMessage -> { put("id", message.id); put("role", "assistant"); put("content", message.content.take(4000)) }
                is AgentMessage.ToolResultMessage -> { put("id", message.id); put("role", "tool"); put("toolName", message.toolName); put("content", (message.modelResult ?: message.result).take(4000)) }
            }
        }
    })

    private fun stateElement(raw: String): JsonElement =
        runCatching { PluginJson.parse(raw) }.getOrNull()?.takeIf { isStateValue(it) } ?: JsonPrimitive(raw)

    private fun isStateValue(value: JsonElement, depth: Int = 0): Boolean = depth <= 24 && when (value) {
        is JsonObject -> value.values.all { isStateValue(it, depth + 1) }
        is JsonArray -> value.all { isStateValue(it, depth + 1) }
        is JsonPrimitive -> value.isString || value is JsonNull || value.content == "true" || value.content == "false" || JSON_NUMBER.matches(value.content)
    }

    private fun payloadText(raw: JsonElement?): String? = when (raw) {
        null, is JsonNull -> null
        is JsonPrimitive -> if (raw.isString) raw.content else raw.toString()
        else -> raw.toString()
    }?.also { if (it.length > 128 * 1024) PluginConversationJson.invalid("Workflow payload is too large") }

    private class ToolState(val name: String, val output: StringBuilder = StringBuilder())
    private class StreamState {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val tools = linkedMapOf<String, ToolState>()
        val messages = mutableSetOf<String>()
        val finishedTools = mutableSetOf<String>()
        fun resetAssistant() { text.setLength(0); reasoning.setLength(0) }
        fun checkBudget() {
            if (text.length + reasoning.length + tools.values.sumOf { it.output.length } > 512 * 1024 ||
                messages.size + finishedTools.size > 1000) throw PluginHostException("PLUGIN_OUTPUT_LIMIT", "Workflow output exceeded its limit")
        }
    }

    private companion object {
        const val TURN_TIMEOUT_MS = 120_000L
        const val CANCEL_TIMEOUT_MS = 5_000L
        val JSON_NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
    }
}
