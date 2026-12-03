package com.aicode.feature.plugin.runtime

import com.aicode.core.util.FileLogger
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginSessionSourceDefinition
import com.aicode.feature.plugin.domain.PluginExternalSessionDefinition
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import com.aicode.feature.plugin.domain.session.PluginSessionMutationResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import com.aicode.feature.plugin.domain.session.PluginSessionGroup
import com.aicode.feature.plugin.domain.session.PluginSessionListResult
import com.aicode.feature.plugin.domain.session.PluginSessionPage
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Singleton
class PluginSessionSourceService @Inject constructor(
    private val plugins: PluginManager,
    private val runtime: PluginRuntimeManager,
    private val registry: PluginSessionRegistry,
    private val capabilities: PluginCapabilityRepository,
    private val gateway: Provider<PluginHostGateway>
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean()
    val sessionGroups: StateFlow<List<PluginSessionGroup>> get() = registry.groups

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            plugins.ensureLoaded()
            plugins.snapshot.collectLatest { syncDeclaredSources() }
        }
    }

    fun sourceCount(): Int = plugins.sessionSources().size + plugins.externalSessions().size

    suspend fun syncDeclaredSources() {
        plugins.ensureLoaded()
        val sources = plugins.sessionSources().map { contribution ->
            PluginSessionRegistry.Source(backgroundContext(contribution.capture), contribution.value)
        }
        registry.syncSources(sources)
        registry.syncExternalSources(plugins.externalSessions().map { contribution ->
            PluginSessionRegistry.ExternalSource(backgroundContext(contribution.capture), contribution.value)
        })
    }

    suspend fun requestRefresh() = coroutineScope {
        syncDeclaredSources()
        plugins.sessionSources().map { contribution -> async {
            val context = backgroundContext(contribution.capture)
            val definition = contribution.value
            try {
                registry.checkSource(context, definition.key)
                registry.setLoading(context, definition.key, true)
                val handler = definition.handlers.refresh
                if (handler != null) {
                    invoke(context, definition, handler, buildJsonObject { put("sourceId", definition.localId) }, 20_000)
                } else {
                    val response = invoke(context, definition, definition.handlers.listSessions,
                        buildJsonObject { put("sourceId", definition.localId); put("offset", 0); put("limit", 200) })
                    val root = PluginConversationJson.objectValue(response, "listSessions response")
                    registry.setSessions(context, definition.key, PluginSessionCodec.sessions(context, definition, root["sessions"]))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (runCatching { context.checkCurrent() }.isSuccess) registry.setError(context, definition.key, "SESSION_REFRESH_FAILED")
                FileLogger.w("PluginSessionSource", "Session refresh failed: ${definition.key} (${error.javaClass.simpleName})")
            }
        } }.awaitAll()
        plugins.externalSessions().map { contribution -> async {
            val context = backgroundContext(contribution.capture)
            val definition = contribution.value
            val handler = definition.handlers.refresh ?: return@async
            val ticket = registry.ticket(context, definition.key)
            try {
                registry.setLoading(context, definition.key, true)
                val response = invokeExternal(context, definition, handler, buildJsonObject { put("sourceId", definition.localId) })
                val root = PluginConversationJson.objectValue(response, "refresh response")
                registry.checkTicket(context, definition.key, ticket)
                root["sessions"]?.let { raw -> registry.updateSessions(context, definition.key, ticket) {
                    PluginSessionCodec.sessions(context, definition, raw)
                } }
                registry.setLoading(context, definition.key, false)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (runCatching { registry.checkTicket(context, definition.key, ticket) }.isSuccess) {
                    registry.setError(context, definition.key, "SESSION_REFRESH_FAILED")
                }
            }
        } }.awaitAll()
        Unit
    }

    suspend fun listSessions(context: PluginInvocationContext): PluginSessionListResult {
        context.checkIntegrity()
        val publisher = backgroundContext(context.capture)
        val sessions = context.capture.content.sessionSources.flatMap { definition ->
            registry.ensureSource(publisher, definition)
            val response = invoke(context, definition, definition.handlers.listSessions,
                buildJsonObject { put("sourceId", definition.localId); put("offset", 0); put("limit", 200) })
            val root = PluginConversationJson.objectValue(response, "listSessions response")
            PluginSessionCodec.sessions(publisher, definition, root["sessions"]).also { registry.setSessions(publisher, definition.key, it) }
        }
        return PluginSessionListResult(sessions)
    }

    suspend fun readSession(context: PluginInvocationContext, sourceKey: String, sessionId: String,
        cursor: JsonElement? = null, maxMessages: Int = 50): PluginSessionPage {
        val external = context.capture.content.externalSessions.firstOrNull { it.key == sourceKey }
        if (external != null) {
            registry.requireSession(context, sourceKey, sessionId)
            val ticket = registry.ticket(context, sourceKey)
            if (cursor != null && cursor.toString().length > 4096) PluginConversationJson.invalid("Cursor is too large")
            val response = invokeExternal(context, external, external.handlers.readMessages, buildJsonObject {
                put("sourceId", external.localId); put("sessionId", sessionId)
                cursor?.let { put("cursor", it) }; put("maxMessages", maxMessages.coerceIn(1, 100))
            })
            registry.checkTicket(context, sourceKey, ticket)
            return PluginSessionCodec.page(response, sessionId)
        }
        val source = requireSource(context, sourceKey, sessionId)
        val ticket = registry.ticket(context, sourceKey)
        if (cursor != null && cursor.toString().length > 4096) PluginConversationJson.invalid("Cursor is too large")
        val response = invoke(context, source, source.handlers.readSession, buildJsonObject {
            put("sourceId", source.localId); put("sessionId", sessionId); cursor?.let { put("cursor", it) }; put("maxMessages", maxMessages.coerceIn(1, 100))
        })
        registry.checkTicket(context, sourceKey, ticket)
        registry.requireSession(context, sourceKey, sessionId)
        return PluginSessionCodec.page(response, sessionId)
    }

    suspend fun createSession(context: PluginInvocationContext, sourceKey: String, args: JsonObject): JsonElement {
        val source = requireDefinition(context, sourceKey)
        registry.checkSource(context, source.key)
        val handler = source.handlers.createSession ?: throw PluginHostException("SESSION_CREATE_UNSUPPORTED", "Session source cannot create sessions")
        val approvalArgs = buildJsonObject {
            put("sourceKey", source.key); put("sourceId", source.localId); put("handler", handler); put("arguments", args)
        }
        gateway.get().authorize(context, "sessionSource.createSession", approvalArgs, PluginApprovalOperation.EXECUTE_TOOL, "Create external session\nsource=$sourceKey\n$args")
        return invoke(context, source, handler, JsonObject(args + ("sourceId" to kotlinx.serialization.json.JsonPrimitive(source.localId))))
    }

    suspend fun sendMessage(context: PluginInvocationContext, sourceKey: String, sessionId: String, message: String): JsonElement {
        val source = requireSource(context, sourceKey, sessionId)
        if (message.isBlank() || message.length > 32_000) PluginConversationJson.invalid("External session message is empty or too long")
        val handler = source.handlers.sendMessage ?: throw PluginHostException("SESSION_SEND_UNSUPPORTED", "Session source cannot send messages")
        val args = buildJsonObject { put("sourceId", source.localId); put("sessionId", sessionId); put("message", message); put("operationId", UUID.randomUUID().toString()) }
        gateway.get().authorize(context, "sessionSource.sendMessage", args, PluginApprovalOperation.EXECUTE_TOOL, "Send external session message\nsource=$sourceKey\n$args")
        requireSource(context, sourceKey, sessionId)
        return invoke(context, source, handler, args)
    }

    suspend fun interruptSession(context: PluginInvocationContext, sourceKey: String, sessionId: String) {
        val source = requireSource(context, sourceKey, sessionId)
        val handler = source.handlers.interruptSession ?: throw PluginHostException("SESSION_INTERRUPT_UNSUPPORTED", "Session source cannot interrupt sessions")
        val args = buildJsonObject { put("sourceId", source.localId); put("sessionId", sessionId) }
        gateway.get().authorize(context, "sessionSource.interruptSession", args, PluginApprovalOperation.EXECUTE_TOOL, "Interrupt external session\nsource=$sourceKey\n$args")
        requireSource(context, sourceKey, sessionId)
        invoke(context, source, handler, args)
    }

    suspend fun followSession(context: PluginInvocationContext, sourceKey: String, sessionId: String) {
        if (context.capture.content.externalSessions.any { it.key == sourceKey }) {
            registry.requireSession(context, sourceKey, sessionId)
            return
        }
        val source = requireSource(context, sourceKey, sessionId)
        invoke(context, source, "sessionSource.follow", buildJsonObject { put("sourceId", source.localId); put("sessionId", sessionId) })
    }

    suspend fun unfollowSession(context: PluginInvocationContext, sourceKey: String, sessionId: String) {
        if (context.capture.content.externalSessions.any { it.key == sourceKey }) {
            registry.requireSession(context, sourceKey, sessionId)
            return
        }
        val source = requireSource(context, sourceKey, sessionId)
        invoke(context, source, "sessionSource.unfollow", buildJsonObject { put("sourceId", source.localId); put("sessionId", sessionId) })
    }

    suspend fun createManagedSession(context: PluginInvocationContext, sourceKey: String, args: JsonObject): PluginSessionMutationResult {
        val source = requireExternal(context, sourceKey)
        val handler = source.handlers.createSession ?: return PluginSessionMutationResult.Rejected("SESSION_CREATE_UNSUPPORTED")
        val ticket = registry.ticket(context, sourceKey)
        PluginConversationJson.keys(args, setOf("title", "workflowId", "backendInstanceId", "workspaceId", "providerId", "model"))
        args.keys.forEach { PluginConversationJson.optionalString(args, it, 4096) }
        val request = JsonObject(args + mapOf("sourceId" to JsonPrimitive(source.localId)))
        authorizeMutation(context, source, handler, "create", request)
        registry.checkTicket(context, sourceKey, ticket)
        val result = invokeExternal(context, source, handler, request)
        registry.checkTicket(context, sourceKey, ticket)
        val root = PluginConversationJson.objectValue(result, "create result")
        rejected(root)?.let { return it }
        val summary = parseMutationSummary(context, source, root)
            ?: throw PluginHostException("SESSION_SOURCE_INVALID", "Successful session creation requires a session summary")
        registry.updateSessions(context, sourceKey, ticket) { current ->
            if (current.any { it.sessionId == summary.sessionId }) throw PluginHostException("SESSION_SOURCE_INVALID", "Created session ID already exists")
            current + summary
        }
        return PluginSessionMutationResult.Success(summary)
    }

    suspend fun deleteSession(context: PluginInvocationContext, sourceKey: String, sessionId: String): PluginSessionMutationResult =
        mutateSession(context, sourceKey, sessionId, "delete", buildJsonObject {})

    suspend fun renameSession(context: PluginInvocationContext, sourceKey: String, sessionId: String, title: String): PluginSessionMutationResult {
        if (title.isBlank() || title.length > 200 || '\u0000' in title) PluginConversationJson.invalid("Invalid session title")
        return mutateSession(context, sourceKey, sessionId, "rename", buildJsonObject { put("title", title) })
    }

    suspend fun pinSession(context: PluginInvocationContext, sourceKey: String, sessionId: String, pinned: Boolean): PluginSessionMutationResult =
        mutateSession(context, sourceKey, sessionId, "pin", buildJsonObject { put("pinned", pinned) })

    private suspend fun mutateSession(context: PluginInvocationContext, sourceKey: String, sessionId: String,
        operation: String, arguments: JsonObject): PluginSessionMutationResult {
        val source = requireExternal(context, sourceKey)
        val existing = registry.requireSession(context, sourceKey, sessionId)
        val handler = when (operation) {
            "delete" -> source.handlers.deleteSession
            "rename" -> source.handlers.renameSession
            "pin" -> source.handlers.pinSession
            else -> null
        } ?: return PluginSessionMutationResult.Rejected("SESSION_OPERATION_UNSUPPORTED")
        val ticket = registry.ticket(context, sourceKey)
        val request = JsonObject(arguments + mapOf("sourceId" to JsonPrimitive(source.localId), "sessionId" to JsonPrimitive(sessionId)))
        authorizeMutation(context, source, handler, operation, request)
        registry.checkTicket(context, sourceKey, ticket)
        val response = invokeExternal(context, source, handler, request)
        registry.checkTicket(context, sourceKey, ticket)
        val root = PluginConversationJson.objectValue(response, "session mutation result")
        rejected(root)?.let { return it }
        val returned = parseMutationSummary(context, source, root)
        if (returned != null && returned.sessionId != sessionId) throw PluginHostException("SESSION_FORBIDDEN", "Mutation returned another session")
        val next = when (operation) {
            "delete" -> null
            "rename" -> returned ?: existing.copy(title = PluginConversationJson.string(arguments, "title", 200))
            "pin" -> returned ?: existing.copy(isPinned = requireNotNull(PluginConversationJson.boolean(arguments, "pinned")))
            else -> existing
        }
        registry.updateSessions(context, sourceKey, ticket) { current ->
            current.filterNot { it.sessionId == sessionId } + listOfNotNull(next)
        }
        return PluginSessionMutationResult.Success(next)
    }

    private fun rejected(root: JsonObject): PluginSessionMutationResult.Rejected? {
        val accepted = PluginConversationJson.boolean(root, "ok")
            ?: throw PluginHostException("SESSION_SOURCE_INVALID", "Session mutation requires an explicit boolean result")
        return if (accepted) null else PluginSessionMutationResult.Rejected(
            PluginConversationJson.optionalString(root, "code", 64)?.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,63}")) }
                ?: "SESSION_OPERATION_REJECTED")
    }

    private fun parseMutationSummary(context: PluginInvocationContext, source: PluginExternalSessionDefinition,
        root: JsonObject): PluginSessionSummary? = root["session"]?.let { raw ->
        PluginSessionCodec.sessions(context, source, JsonArray(listOf(PluginConversationJson.objectValue(raw, "session")))).single()
    }

    private suspend fun authorizeMutation(context: PluginInvocationContext, source: PluginExternalSessionDefinition,
        handler: String, operation: String, arguments: JsonObject) {
        val approval = buildJsonObject {
            put("sourceKey", source.key); put("handler", handler); put("operation", operation); put("arguments", arguments)
        }
        gateway.get().authorize(context, "sessions.$operation", approval, PluginApprovalOperation.EXECUTE_TOOL,
            "Manage external session\n$approval")
    }

    private fun requireExternal(context: PluginInvocationContext, key: String): PluginExternalSessionDefinition {
        context.checkIntegrity()
        val source = context.capture.content.externalSessions.firstOrNull { it.key == key }
            ?: throw PluginHostException("SESSION_SOURCE_NOT_FOUND", "External session source does not belong to this capture")
        registry.checkSource(context, key)
        return source
    }

    private suspend fun invokeExternal(context: PluginInvocationContext, source: PluginExternalSessionDefinition,
        handler: String, args: JsonObject): JsonElement = context.whileCurrent {
        if (context.capture.content.externalSessions.none { it == source }) throw PluginHostException("CONTEXT_CHANGED", "Session source changed")
        val publisher = if (context.background) context else backgroundContext(context.capture)
        runtime.invoke(context.capture, source.runtime, handler, args, context.runtimeContext(),
            { method, params -> gateway.get().call(publisher, method, params) }, method = "sessions.invoke", timeoutMs = 60_000)
    }

    private fun requireDefinition(context: PluginInvocationContext, key: String): PluginSessionSourceDefinition {
        context.checkCurrent()
        return context.capture.content.sessionSources.firstOrNull { it.key == key }
            ?: throw PluginHostException("SESSION_SOURCE_NOT_FOUND", "Session source does not belong to this plugin")
    }

    private fun requireSource(context: PluginInvocationContext, key: String, id: String): PluginSessionSourceDefinition {
        val source = requireDefinition(context, key)
        registry.requireSession(context, key, id)
        return source
    }

    private suspend fun invoke(context: PluginInvocationContext, source: PluginSessionSourceDefinition, handler: String,
        args: JsonObject, timeoutMs: Long = 60_000): JsonElement = context.whileCurrent {
        val process = context.capture.content.runtime ?: throw PluginHostException("PLUGIN_RUNTIME_UNAVAILABLE", "Session source runtime is unavailable")
        if (context.capture.content.sessionSources.none { it == source }) throw PluginHostException("CONTEXT_CHANGED", "Session source changed")
        val publisher = if (context.background) context else backgroundContext(context.capture)
        runtime.invoke(context.capture, process, handler, args, publisher.runtimeContext(),
            { method, params -> gateway.get().call(publisher, method, params) }, method = "ui.invoke", timeoutMs = timeoutMs)
    }

    private suspend fun backgroundContext(capture: com.aicode.feature.plugin.domain.PluginCapture): PluginInvocationContext {
        capabilities.ensureLoaded()
        return gateway.get().captureBackgroundContext(capture,
            PluginCapability.AUTOSTART.takeIf { capabilities.checkGranted(capture, it) })
    }
}
