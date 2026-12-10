package com.aicode.feature.plugin.runtime

import java.util.UUID
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

enum class PluginApprovalOperation {
    EXECUTE_TOOL, EXECUTE_COMMAND, READ_FILES, WRITE_FILES, DELETE_FILES, PREPARE_DEPENDENCIES
}

enum class PluginApprovalChoice { REJECT, ONCE, ALWAYS_SESSION, ALWAYS }

internal fun pluginSessionOperationFingerprint(tool: String, arguments: JsonObject, sessionArguments: JsonElement = arguments): String {
    fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map { canonical(it) })
        else -> value
    }
    val bytes = JsonArray(listOf(JsonPrimitive(tool), canonical(arguments), canonical(sessionArguments))).toString().toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

internal data class PluginSessionApprovalScope(
    val pluginId: String,
    val installRevision: String,
    val contentHash: String,
    val activationEpoch: Long,
    val sessionId: String?,
    val runIdentity: Any?,
    val sourceIdentity: Any,
    val target: String,
    val policyIdentity: Any
)

data class PluginHostApproval(
    val id: String,
    val pluginId: String,
    val pluginName: String,
    val operation: PluginApprovalOperation,
    val details: String,
    val canAlwaysAllow: Boolean = false,
    val scopeSummary: String = "",
    val canAllowSession: Boolean = false,
    val pluginRunSession: Boolean = false
)

@Singleton
class PluginApprovalCoordinator @Inject constructor() {
    private sealed interface Approval
    private class SessionGrant : Approval
    private class Entry(val request: PluginHostApproval, val sourceIdentity: Any?, val chatSessionId: String?) : Approval {
        val decision = CompletableDeferred<PluginApprovalChoice>()
    }

    private val lock = Any()
    private val entries = linkedMapOf<String, Entry>()
    private val sessionGrants = linkedMapOf<PluginSessionApprovalScope, SessionGrant>()
    private val _pending = MutableStateFlow<PluginHostApproval?>(null)
    val pending: StateFlow<PluginHostApproval?> = _pending.asStateFlow()

    internal suspend fun awaitApproval(
        pluginId: String,
        pluginName: String,
        operation: PluginApprovalOperation,
        details: String,
        changes: Flow<Unit>,
        checkCurrent: () -> Unit,
        canAlwaysAllow: Boolean = false,
        scopeSummary: String = "",
        sourceIdentity: Any? = null,
        sessionScope: PluginSessionApprovalScope? = null,
        chatSessionId: String? = null,
        validateSession: suspend () -> Unit = {},
        remember: suspend () -> Unit = {}
    ): Boolean {
        checkCurrent()
        if (details.length > MAX_DETAILS) throw PluginHostException("APPROVAL_TOO_LARGE", "Approval details cannot be displayed in full")
        val approval: Approval = synchronized(lock) {
            sessionScope?.let { sessionGrants[it] } ?: run {
                if (entries.size >= MAX_PENDING) return false
                val request = PluginHostApproval(UUID.randomUUID().toString(), pluginId,
                    pluginName.take(200), operation, details, canAlwaysAllow, scopeSummary,
                    canAllowSession = sessionScope != null, pluginRunSession = sessionScope != null && sessionScope.sessionId == null)
                Entry(request, sourceIdentity, if (sessionScope != null) sessionScope.sessionId else chatSessionId).also {
                    entries[request.id] = it
                    publish()
                }
            }
        }
        val entry = when (approval) {
            is Entry -> approval
            is SessionGrant -> {
                validateSession()
                checkCurrent()
                return synchronized(lock) { sessionScope != null && sessionGrants[sessionScope] === approval }
            }
        }
        return try {
            val allowed = withTimeoutOrNull(APPROVAL_TIMEOUT_MS) {
                coroutineScope {
                    val watcher = launch {
                        changes.collect {
                            try { checkCurrent() } catch (_: CancellationException) {
                                entry.decision.complete(PluginApprovalChoice.REJECT)
                            } catch (_: IllegalStateException) {
                                entry.decision.complete(PluginApprovalChoice.REJECT)
                            }
                        }
                    }
                    try { entry.decision.await() } finally { watcher.cancelAndJoin() }
                }
            } ?: PluginApprovalChoice.REJECT
            checkCurrent()
            if (allowed == PluginApprovalChoice.REJECT || !synchronized(lock) { entries[entry.request.id] === entry }) return false
            val grantedScope = if (allowed == PluginApprovalChoice.ALWAYS_SESSION) {
                val scope = sessionScope ?: return false
                validateSession()
                checkCurrent()
                scope
            } else null
            if (allowed == PluginApprovalChoice.ALWAYS) {
                if (!canAlwaysAllow) return false
                remember()
                checkCurrent()
            }
            synchronized(lock) {
                if (entries[entry.request.id] !== entry) return false
                if (grantedScope != null) {
                    sessionGrants.getOrPut(grantedScope) { SessionGrant() }
                    if (sessionGrants.size > MAX_SESSION_GRANTS) sessionGrants.remove(sessionGrants.keys.first())
                }
                entries.remove(entry.request.id)
                publish()
                true
            }
        } finally {
            synchronized(lock) {
                if (entries.remove(entry.request.id, entry)) publish()
            }
        }
    }

    internal fun revokeSessions(sessionIds: Set<String>) {
        val revoked = synchronized(lock) {
            sessionGrants.keys.removeAll { it.sessionId != null && it.sessionId in sessionIds }
            val matching = entries.values.filter { it.chatSessionId != null && it.chatSessionId in sessionIds }
            matching.forEach { entries.remove(it.request.id) }
            if (matching.isNotEmpty()) publish()
            matching
        }
        revoked.forEach { it.decision.complete(PluginApprovalChoice.REJECT) }
    }

    fun resolve(id: String, allowed: Boolean) = resolve(id, if (allowed) PluginApprovalChoice.ONCE else PluginApprovalChoice.REJECT)

    fun resolve(id: String, choice: PluginApprovalChoice) {
        val entry = synchronized(lock) { entries[id]?.takeIf { _pending.value?.id == id } } ?: return
        if (choice == PluginApprovalChoice.ALWAYS && !entry.request.canAlwaysAllow) return
        if (choice == PluginApprovalChoice.ALWAYS_SESSION && !entry.request.canAllowSession) return
        entry.decision.complete(choice)
    }

    internal fun pendingFor(pluginId: String, sourceIdentity: Any): PluginHostApproval? = synchronized(lock) {
        entries.values.firstOrNull { it.request.pluginId == pluginId && it.sourceIdentity == sourceIdentity }?.request
    }

    private fun publish() { _pending.value = entries.values.firstOrNull()?.request }

    internal companion object {
        private const val MAX_PENDING = 16
        private const val MAX_SESSION_GRANTS = 1024
        const val MAX_DETAILS = 8_000
        private const val APPROVAL_TIMEOUT_MS = 120_000L
    }
}
