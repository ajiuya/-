package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.domain.workflow.WorkflowNotFoundException
import com.aicode.feature.agent.domain.workflow.WorkflowTurnContext
import com.aicode.feature.agent.domain.workflow.SessionRef
import com.aicode.feature.agent.domain.workflow.TurnPersistence
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.session.pluginSessionToolMessageId
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.agent.presentation.RetryState
import com.aicode.feature.agent.presentation.RunningToolOutput
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class PluginRemoteRunState(
    val running: Boolean = false,
    val assistant: AgentUIMessage? = null,
    val settled: List<AgentUIMessage> = emptyList(),
    val tools: Map<String, RunningToolOutput> = emptyMap(),
    val retry: RetryState? = null,
    val error: String? = null,
    val renderedIds: Set<String> = emptySet()
)

@Singleton
class PluginRemoteRunManager @Inject constructor(
    private val providers: AIProviderRepository,
    private val factory: ProviderInstanceFactory,
    private val registry: PluginSessionRegistry,
    private val gateway: Provider<PluginHostGateway>,
    private val plugins: PluginManager,
    private val workflows: AgentWorkflowRegistry
) : AutoCloseable {
    private class Run(val owner: PluginRuntimeOwner, val token: String, var touchedAt: Long) { var job: Job? = null }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val owners = linkedMapOf<String, Run>()
    private val hasOwners = MutableStateFlow(false)
    private val mutableStates = MutableStateFlow<Map<String, PluginRemoteRunState>>(emptyMap())
    internal val states: StateFlow<Map<String, PluginRemoteRunState>> = mutableStates.asStateFlow()

    init {
        scope.launch {
            hasOwners.collectLatest { active ->
                if (!active) return@collectLatest
                while (isActive) {
                    delay(1_000)
                    synchronized(lock) {
                        owners.filterValues { runCatching { it.owner.checkCurrent() }.isFailure ||
                            System.currentTimeMillis() - it.touchedAt > 5 * 60_000 }.keys.toList().forEach { id ->
                            owners.remove(id)?.job?.cancel()
                            mutableStates.value -= id
                        }
                        hasOwners.value = owners.isNotEmpty()
                    }
                }
            }
        }
    }

    suspend fun start(context: PluginInvocationContext, session: PluginSessionSummary, prompt: String?, onFinished: suspend () -> Unit = {}) {
        context.checkIntegrity()
        val registered = registry.requireSession(context, session.sourceKey, session.sessionId)
        if (registered != session) throw PluginHostException("CONTEXT_CHANGED", "External session projection changed")
        if (prompt != null && (prompt.isBlank() || prompt.length > 32_000)) PluginConversationJson.invalid("Remote prompt is empty or too long")
        if (!session.workflowId.isNullOrBlank() || context.capture.content.externalSessions.any { it.key == session.sourceKey }) {
            if (prompt == null) return
            startWorkflow(context, session, prompt, onFinished)
            return
        }
        val local = session.providerId ?: throw PluginHostException("REMOTE_PROVIDER_REQUIRED", "External session has no provider")
        val providerId = if (PluginProviderIds.isPluginId(local)) {
            if (PluginProviderIds.pluginIdOf(local) != context.capture.id) throw PluginHostException("PROVIDER_NOT_FOUND", "External provider is not owned by this plugin")
            local
        } else PluginProviderIds.idOf(context.capture.id, local)
        if (context.capture.content.providers.none { it.localId == PluginProviderIds.localIdOf(providerId) }) {
            throw PluginHostException("PROVIDER_NOT_FOUND", "External provider is not declared")
        }
        val config = providers.getProviderById(providerId)?.takeIf { it.isEnabled && it.hasUsableApiKey }
            ?: throw PluginHostException("PROVIDER_NOT_FOUND", "External provider is not available")
        val model = session.model?.takeIf { it.isNotBlank() } ?: config.effectiveModel
        val args = buildJsonObject { put("sourceKey", session.sourceKey); put("sessionId", session.sessionId); put("providerId", providerId)
            put("model", model); put("subscribeOnly", prompt == null); prompt?.let { put("text", it) } }
        val providerIdentity = com.aicode.feature.plugin.data.PluginFiles.sha256(
            com.google.gson.Gson().toJson(config).toByteArray(Charsets.UTF_8))
        gateway.get().authorizeWithSessionIdentity(context, "sessionSource.remoteRun", args, PluginApprovalOperation.EXECUTE_TOOL,
            "Connect to external provider\n$args", JsonPrimitive(providerIdentity))
        registry.requireSession(context, session.sourceKey, session.sessionId)
        if (providers.getProviderById(providerId) != config) throw PluginHostException("CONTEXT_CHANGED", "External provider changed during approval")
        val provider = factory.create(config.copy(selectedModel = model), session.id)
        provider.customHeaders = provider.customHeaders + mapOf(
            "X-AiCode-Session-Id" to session.id,
            "X-AiCode-Operation-Id" to UUID.randomUUID().toString(),
            "X-AiCode-Subscribe-Only" to (prompt == null).toString()
        )
        provider.useResponseApi = false
        val run = Run(PluginRuntimeOwner(context), UUID.randomUUID().toString(), System.currentTimeMillis())
        synchronized(lock) {
            context.checkCurrent()
            if (owners[session.id]?.job?.isActive == true) throw PluginHostException("REMOTE_RUN_BUSY", "External session is already running")
            if (owners.size >= 32 && session.id !in owners) throw PluginHostException("REMOTE_RUN_LIMIT", "Too many external runs")
            owners[session.id] = run
            hasOwners.value = true
            mutableStates.value += session.id to PluginRemoteRunState(running = true)
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    context.whileCurrent {
                        var final = false
                        provider.completeStream("", prompt?.let { listOf(AgentMessage.UserMessage(content = it)) }.orEmpty(), emptyList())
                            .takeWhile { chunk ->
                                run.owner.checkCurrent()
                                when (chunk) {
                                    is AIStreamChunk.TextDelta -> append(session.id, run, chunk.text, false)
                                    is AIStreamChunk.ReasoningDelta -> append(session.id, run, chunk.text, true)
                                    is AIStreamChunk.Retrying -> update(session.id, run) { it.copy(assistant = null, retry = RetryState(chunk.attempt, chunk.maxRetries, chunk.error)) }
                                    is AIStreamChunk.Final -> {
                                        if (chunk.response.isAborted) throw PluginHostException("REMOTE_TERMINAL_ERROR", "External run terminated")
                                        final = true
                                        if (chunk.response.toolCalls.isNotEmpty()) throw PluginHostException("REMOTE_TOOL_CALLS_NOT_SUPPORTED", "External run cannot execute local tools")
                                    }
                                    is AIStreamChunk.ToolCallDeclared, is AIStreamChunk.ToolCallArgumentsDelta -> throw PluginHostException("REMOTE_TOOL_CALLS_NOT_SUPPORTED", "External run cannot execute local tools")
                                    is AIStreamChunk.KeySwitched, is AIStreamChunk.RequestQueued, AIStreamChunk.RequestStarted -> Unit
                                }
                                chunk !is AIStreamChunk.Final
                            }.collect { }
                        if (!final) throw PluginHostException("REMOTE_INCOMPLETE", "External stream ended without a final response")
                        settle(session.id, run)
                        run.owner.checkCurrent()
                        onFinished()
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { update(session.id, run) { it.copy(error = (error as? PluginHostException)?.code ?: "REMOTE_RUN_FAILED") } }
                finally {
                    synchronized(lock) { if (owners[session.id] === run) run.job = null }
                    update(session.id, run) { it.copy(running = false, retry = null, tools = emptyMap()) }
                }
            }
            run.job = job
            job.start()
        }
    }

    private suspend fun startWorkflow(context: PluginInvocationContext, session: PluginSessionSummary, prompt: String,
        onFinished: suspend () -> Unit) {
        val workflowId = session.workflowId?.takeIf { it.isNotBlank() }
            ?: throw PluginHostException("WORKFLOW_NOT_FOUND", "External session has no workflow binding")
        val descriptor = workflows.findDescriptor(workflowId)
            ?: throw WorkflowNotFoundException(workflowId)
        val workflowPluginId = descriptor.pluginId ?: throw WorkflowNotFoundException(workflowId)
        val workflow = workflows.resolvePlugin(workflowId)
        val workflowCapture = plugins.capture(workflowPluginId) ?: throw WorkflowNotFoundException(workflowId)
        val execution = context.execution ?: throw PluginHostException("CONTEXT_REQUIRED", "A captured workspace is required")
        val ticket = registry.ticket(context, session.sourceKey)
        val invocation = gateway.get().captureContext(workflowCapture, session.id, context.workspacePath)
        try {
            val arguments = buildJsonObject {
                put("sourceKey", session.sourceKey); put("sessionId", session.sessionId); put("workflowId", workflowId)
                put("workflowInstallRevision", workflowCapture.installRevision); put("workflowContentHash", workflowCapture.contentHash)
                put("workflowActivationEpoch", workflowCapture.activationEpoch); put("text", prompt)
                session.providerId?.let { put("providerId", it) }; session.model?.let { put("model", it) }
            }
            gateway.get().authorize(context, "sessions.workflowSend", arguments, PluginApprovalOperation.EXECUTE_TOOL,
                "Send external workflow request\n$arguments")
            gateway.get().authorize(invocation, "workflow.startTurn", arguments, PluginApprovalOperation.EXECUTE_TOOL,
                "Run plugin workflow\n$arguments")
            registry.checkTicket(context, session.sourceKey, ticket)
            invocation.checkIntegrity()
            if (workflows.resolvePlugin(workflowId) !== workflow) throw PluginHostException("CONTEXT_CHANGED", "Workflow publication changed during approval")
            val run = Run(PluginRuntimeOwner(context), UUID.randomUUID().toString(), System.currentTimeMillis())
            val sourceTicket = AtomicReference(ticket)
            val check = {
                context.checkCurrent(); invocation.checkCurrent(); execution.checkCurrent()
                synchronized(sourceTicket) { registry.checkTicket(context, session.sourceKey, sourceTicket.get()) }
                registry.requireSession(context, session.sourceKey, session.sessionId)
                if (workflows.resolvePlugin(workflowId) !== workflow) throw CancellationException("Workflow publication changed")
                synchronized(lock) { if (owners[session.id] !== run) throw CancellationException("External workflow owner changed") }
            }
            val persistence = object : TurnPersistence {
                override suspend fun persistWorkflowState(state: String?) {
                    check()
                    synchronized(sourceTicket) {
                        val updated = registry.updateSessions(context, session.sourceKey, sourceTicket.get()) { rows -> rows.map {
                            if (it.sessionId == session.sessionId) it.copy(workflowState = state) else it
                        } }
                        sourceTicket.set(updated)
                    }
                    check()
                }
            }
            val turn = WorkflowTurnContext(run.token, SessionRef.External(context.capture.id, session.sessionId, session.sourceKey),
                session.providerId, session.model, session.workflowState, persistence, workflowId, invocation, execution, check)
            val agentContext = AgentContext(null, null, context.workspacePath, null, sessionId = session.id, turn = turn)
            synchronized(lock) {
                registry.checkTicket(context, session.sourceKey, ticket)
                if (owners[session.id]?.job?.isActive == true) throw PluginHostException("REMOTE_RUN_BUSY", "External session is already running")
                if (owners.size >= 32 && session.id !in owners) throw PluginHostException("REMOTE_RUN_LIMIT", "Too many external runs")
                owners[session.id] = run
                hasOwners.value = true
                mutableStates.value += session.id to PluginRemoteRunState(running = true,
                    settled = listOf(AgentUIMessage(id = "external-user-${run.token}", role = MessageRole.USER, content = prompt)))
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    var completed = false
                    val activeJob = requireNotNull(coroutineContext[Job])
                    val monitor = launch {
                        registry.groups.collect {
                            if (runCatching { check() }.isFailure) activeJob.cancel(CancellationException("External session projection changed"))
                        }
                    }
                    try {
                        context.whileCurrent {
                            invocation.whileCurrent {
                                workflow.executeEvents(prompt, agentContext, emptyList()).collect { event ->
                                    check()
                                    if (completed) throw PluginHostException("WORKFLOW_EVENT_STALE", "Workflow emitted data after its terminal event")
                                    when (event) {
                                        is AgentEvent.AssistantDelta -> update(session.id, run) { value ->
                                            val assistant = value.assistant ?: AgentUIMessage(id = "external-${run.token}", role = MessageRole.ASSISTANT, content = "")
                                            value.copy(assistant = assistant.copy(content = event.accumulated), retry = null)
                                        }
                                        is AgentEvent.ReasoningDelta -> update(session.id, run) { value ->
                                            val assistant = value.assistant ?: AgentUIMessage(id = "external-${run.token}", role = MessageRole.ASSISTANT, content = "")
                                            value.copy(assistant = assistant.copy(reasoning = event.accumulated), retry = null)
                                        }
                                        is AgentEvent.AssistantText -> {
                                            projectMessage(session.id, run, AgentUIMessage(id = event.messageId, role = MessageRole.ASSISTANT,
                                                content = event.content, reasoning = event.reasoning.takeIf { it.isNotBlank() }, attachments = event.attachments))
                                        }
                                        is AgentEvent.ToolCallStarted -> update(session.id, run) { value -> value.copy(tools = value.tools +
                                            (event.id to RunningToolOutput(pluginSessionToolMessageId(event.id), "", event.toolName, event.argsPreview))) }
                                        is AgentEvent.ToolCallProgress -> update(session.id, run) { value ->
                                            val previous = value.tools[event.id] ?: throw PluginHostException("WORKFLOW_EVENT_STALE", "Unknown workflow tool")
                                            value.copy(tools = value.tools + (event.id to previous.copy(text = event.accumulated)))
                                        }
                                        is AgentEvent.ToolCallFinished -> {
                                            val previous = states.value[session.id]?.tools?.get(event.id)
                                            projectMessage(session.id, run, AgentUIMessage(id = pluginSessionToolMessageId(event.id), role = MessageRole.TOOL,
                                                content = event.result, toolName = event.toolName, toolArgs = event.argsPreview ?: previous?.toolArgs.orEmpty(), isError = event.isError))
                                            update(session.id, run) { it.copy(tools = it.tools - event.id) }
                                        }
                                        is AgentEvent.Retrying -> update(session.id, run) { it.copy(retry = RetryState(event.attempt, event.maxRetries, event.error)) }
                                        is AgentEvent.Failed -> throw PluginHostException(event.reasonCode ?: "PLUGIN_WORKFLOW_FAILED", "Plugin workflow failed")
                                        AgentEvent.Completed -> completed = true
                                        AgentEvent.PlanRejected -> throw PluginHostException("PLAN_REJECTED", "Workflow plan was rejected")
                                        else -> Unit
                                    }
                                }
                                if (!completed) throw PluginHostException("PLUGIN_WORKFLOW_NO_TERMINAL", "Workflow ended without a terminal event")
                                check()
                                onFinished()
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        if (runCatching { check() }.isSuccess) update(session.id, run) {
                            it.copy(error = (failure as? PluginHostException)?.code ?: "PLUGIN_WORKFLOW_FAILED")
                        }
                    } finally {
                        monitor.cancel()
                        invocation.close()
                        synchronized(lock) {
                            if (owners[session.id] === run) {
                                run.job = null
                                if (runCatching { run.owner.checkCurrent() }.isSuccess) {
                                    val current = mutableStates.value[session.id] ?: PluginRemoteRunState()
                                    mutableStates.value += session.id to current.copy(running = false, retry = null, tools = emptyMap())
                                } else { owners.remove(session.id); mutableStates.value -= session.id }
                                hasOwners.value = owners.isNotEmpty()
                            }
                        }
                    }
                }
                run.job = job
                job.start()
            }
        } catch (failure: Throwable) {
            invocation.close()
            throw failure
        }
    }

    private fun projectMessage(id: String, run: Run, message: AgentUIMessage) = update(id, run) { state ->
        state.copy(assistant = null, settled = if (message.id in state.renderedIds) state.settled
            else (state.settled.filterNot { it.id == message.id } + message).takeLast(100))
    }

    fun stop(context: PluginInvocationContext, sessionId: String) {
        synchronized(lock) {
            val run = owners[sessionId] ?: return
            run.owner.requireCaller(context)
            run.job?.cancel()
        }
    }

    internal fun updateTool(context: PluginInvocationContext, sessionId: String, callId: String, tool: RunningToolOutput?) {
        val run = synchronized(lock) { owners[sessionId] } ?: return
        run.owner.requireCaller(context)
        update(sessionId, run) {
            if (it.tools.size >= 64 && callId !in it.tools) throw PluginHostException("REMOTE_TOOL_LIMIT", "Too many external tools")
            it.copy(tools = if (tool == null) it.tools - callId else it.tools + (callId to tool))
        }
    }

    internal fun retainMessages(context: PluginInvocationContext, sessionId: String, renderedIds: Set<String>) {
        if (renderedIds.size > 500) PluginConversationJson.invalid("Too many rendered IDs")
        val run = synchronized(lock) { owners[sessionId] } ?: return
        run.owner.requireCaller(context)
        update(sessionId, run) { it.copy(settled = it.settled.filterNot { message -> message.id in renderedIds }, renderedIds = renderedIds.toSet()) }
    }

    private fun append(id: String, run: Run, text: String, reasoning: Boolean) {
        if (text.isEmpty()) return
        update(id, run) { state ->
            val current = state.assistant ?: AgentUIMessage(id = "remote-${run.token}", role = MessageRole.ASSISTANT, content = "")
            if (current.content.length + current.reasoning.orEmpty().length + text.length > 512 * 1024) throw PluginHostException("REMOTE_BUFFER_OVERFLOW", "External stream exceeds its budget")
            state.copy(retry = null, assistant = if (reasoning) current.copy(reasoning = current.reasoning.orEmpty() + text) else current.copy(content = current.content + text))
        }
    }

    private fun settle(id: String, run: Run) = update(id, run) { state ->
        val assistant = state.assistant ?: return@update state
        val message = assistant.copy(reasoning = assistant.reasoning?.takeIf { it.isNotBlank() })
        state.copy(assistant = null, settled = if (message.id in state.renderedIds) state.settled else (state.settled + message).takeLast(100))
    }

    private fun update(id: String, run: Run, transform: (PluginRemoteRunState) -> PluginRemoteRunState) = synchronized(lock) {
        if (owners[id] !== run) return@synchronized
        run.owner.checkCurrent()
        run.touchedAt = System.currentTimeMillis()
        mutableStates.value += id to transform(mutableStates.value[id] ?: PluginRemoteRunState())
    }

    override fun close() {
        synchronized(lock) { owners.values.forEach { it.job?.cancel() }; owners.clear(); hasOwners.value = false; mutableStates.value = emptyMap() }
        scope.cancel()
    }
}
