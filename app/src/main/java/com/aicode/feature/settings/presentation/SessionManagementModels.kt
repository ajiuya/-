package com.aicode.feature.settings.presentation

import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.session.chatKey
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.ArrayDeque

enum class SessionScopeFilter { ALL, CURRENT, OFFLINE }

data class WorkspaceBucket(
    val path: String,
    val name: String,
    val workspace: Workspace?,
    val isCurrent: Boolean,
    val isReadOnly: Boolean,
    val sessions: List<ChatSessionEntity>,
    val workspaceRef: WorkspaceRef? = workspace?.ref,
    val key: String = managedWorkspaceKey(workspaceRef, path),
    val hasInvalidWorkspaceIdentity: Boolean = false
) {
    val isAvailable: Boolean get() = workspace?.available == true && !isReadOnly
    val canOpen: Boolean get() = workspace?.available == true && !hasInvalidWorkspaceIdentity &&
        (isAvailable || workspaceRef == null && workspace?.type !in setOf(WorkspaceType.PLUGIN, WorkspaceType.REMOTE))
    val sourceLabel: String get() = workspace?.group?.takeIf { it.isNotBlank() }
        ?: workspaceRef?.let { ref -> ref.pluginId?.let { "$it:${ref.backendLocalId}" } }
        ?: workspaceRef?.profileId ?: workspace?.backendId.orEmpty()
    fun matches(session: ChatSessionEntity): Boolean = key == session.managementWorkspaceKey
}

internal fun managedWorkspaceKey(ref: WorkspaceRef?, path: String): String =
    ref?.let { "ref:${it.chatKey}" } ?: "legacy:${path.length}:$path"

internal val ChatSessionEntity.managementWorkspaceKey: String
    get() = if (!hasInvalidWorkspaceIdentity && (workspaceRef?.profileId == null || workspacePath == workspaceId)) {
        managedWorkspaceKey(workspaceRef, workspacePath)
    } else "invalid:" + listOf(backendInstanceId, workspaceId, workspacePath).joinToString("") {
        if (it == null) "-1:" else "${it.length}:$it"
    }

internal val Workspace.managementWorkspaceKey: String
    get() = if (type != WorkspaceType.PLUGIN || ref != null) managedWorkspaceKey(ref, path)
    else "unavailable:" + listOf(type.name, backendId.orEmpty(), instanceId.orEmpty(), id, path)
        .joinToString("") { "${it.length}:$it" }

internal fun sameManagedSessionWorkspace(left: ChatSessionEntity, right: ChatSessionEntity): Boolean =
    left.backendInstanceId == right.backendInstanceId && left.workspaceId == right.workspaceId && left.workspacePath == right.workspacePath

internal fun sameManagedTarget(source: ChatSessionEntity, target: Workspace): Boolean =
    !source.hasInvalidWorkspaceIdentity && source.managementWorkspaceKey == target.managementWorkspaceKey

data class SessionMessageSearchHit(
    val messageId: String,
    val sessionId: String,
    val sessionTitle: String,
    val workspacePath: String,
    val snippet: String,
    val timestamp: Long,
    val workspaceRef: WorkspaceRef? = null,
    val bucketKey: String = managedWorkspaceKey(workspaceRef, workspacePath)
)

data class ManagedMessage(
    val id: String,
    val role: String,
    val content: String,
    val timestamp: Long,
    val thinking: String?,
    val toolName: String?,
    val toolArgs: String?,
    val toolCalls: String?,
    val hasAttachments: Boolean,
    val isError: Boolean
)

data class SessionDetailState(
    val session: ChatSessionEntity? = null,
    val messages: List<ManagedMessage> = emptyList(),
    val children: List<ChatSessionEntity> = emptyList(),
    val loading: Boolean = false,
    val hasMore: Boolean = false,
    val error: Boolean = false
)

enum class SessionManagementError {
    DATA, SEARCH, OPERATION, TARGET_CHANGED, PROTECTED, INVALID_SELECTION, NOT_FOUND, ROOT_REQUIRED, STORAGE, CLEANUP_PENDING
}

data class SessionManagementState(
    val buckets: List<WorkspaceBucket> = emptyList(),
    val filteredBuckets: List<WorkspaceBucket> = emptyList(),
    val filter: SessionScopeFilter = SessionScopeFilter.ALL,
    val query: String = "",
    val hits: List<SessionMessageSearchHit> = emptyList(),
    val searchLimited: Boolean = false,
    val searching: Boolean = false,
    val loading: Boolean = true,
    val messageCounts: Map<String, Int> = emptyMap(),
    val childCounts: Map<String, Int> = emptyMap(),
    val protectedIds: Set<String> = emptySet(),
    val mutationRunning: Boolean = false,
    val cleanupPendingIds: Set<String> = emptySet(),
    val error: SessionManagementError? = null,
    val detail: SessionDetailState = SessionDetailState()
)

class ManagedMoveTarget internal constructor(
    val workspace: Workspace,
    internal val validate: () -> Unit
)

sealed interface SessionManagementEvent {
    data class Changed(val ids: Set<String>) : SessionManagementEvent
    data class Open(val workspace: Workspace, val sessionId: String, val validate: () -> Unit) : SessionManagementEvent
    data class Exported(val success: Boolean) : SessionManagementEvent
}

internal fun buildWorkspaceBuckets(
    workspaces: List<Workspace>,
    current: Workspace?,
    sessions: List<ChatSessionEntity>,
    projectsRoot: String
): List<WorkspaceBucket> {
    val roots = sessions.filter { it.parentId == null }.groupBy { it.managementWorkspaceKey }
    val listed = workspaces.sortedByDescending { it == current }.distinctBy { it.managementWorkspaceKey }.map { workspace ->
        WorkspaceBucket(
            path = workspace.path,
            name = workspace.name,
            workspace = workspace,
            isCurrent = current != null && workspace.managementWorkspaceKey == current.managementWorkspaceKey,
            isReadOnly = workspace.ref == null && workspace.type in setOf(WorkspaceType.REMOTE, WorkspaceType.PLUGIN),
            sessions = roots[workspace.managementWorkspaceKey].orEmpty().sortedWith(managedSessionOrder),
            key = workspace.managementWorkspaceKey
        )
    }
    val known = listed.map { it.key }.toSet()
    val offline = roots.filterKeys { it !in known }.map { (key, rows) ->
        val first = rows.first()
        val path = first.workspacePath
        val legacy = first.backendInstanceId == null && first.workspaceId == null
        val matching = workspaces.filter { it.type !in setOf(WorkspaceType.PLUGIN, WorkspaceType.REMOTE) && it.path == path }
        val legacyWorkspace = if (legacy) matching.singleOrNull() else null
        val claimed = workspaces.any { it.path == path }
        val internalPath = legacy && !claimed && isPrivateProjectPath(path, projectsRoot)
        WorkspaceBucket(
            path = path,
            name = path.trimEnd('/').substringAfterLast('/').ifBlank { path },
            workspace = legacyWorkspace,
            isCurrent = false,
            isReadOnly = !internalPath,
            sessions = rows.sortedWith(managedSessionOrder),
            workspaceRef = first.workspaceRef,
            key = key,
            hasInvalidWorkspaceIdentity = first.hasInvalidWorkspaceIdentity
        )
    }
    return (listed + offline).sortedWith(
        compareByDescending<WorkspaceBucket> { it.isCurrent }
            .thenByDescending { it.isAvailable }
            .thenByDescending { it.sessions.maxOfOrNull { row -> row.updatedAt } ?: 0L }
            .thenBy { it.path }.thenBy { it.key }
    )
}

internal val managedSessionOrder: Comparator<ChatSessionEntity> =
    compareByDescending<ChatSessionEntity> { it.isPinned }.thenByDescending { it.updatedAt }.thenBy { it.id }

internal fun isPrivateProjectPath(path: String, root: String): Boolean {
    val prefix = root.trimEnd('/') + "/"
    return path.startsWith(prefix) && path.removePrefix(prefix).isNotBlank() &&
        path.split('/').none { it == "." || it == ".." }
}

internal fun filterWorkspaceBuckets(
    buckets: List<WorkspaceBucket>,
    filter: SessionScopeFilter,
    query: String
): List<WorkspaceBucket> {
    val keyword = query.trim()
    return buckets.mapNotNull { bucket ->
        if (!bucket.matchesScope(filter)) return@mapNotNull null
        if (keyword.isEmpty()) return@mapNotNull bucket
        if (bucket.name.contains(keyword, true) || bucket.path.contains(keyword, true)) return@mapNotNull bucket
        bucket.sessions.filter { it.title.contains(keyword, true) }
            .takeIf { it.isNotEmpty() }?.let { bucket.copy(sessions = it) }
    }
}

internal fun WorkspaceBucket.matchesScope(filter: SessionScopeFilter): Boolean = when (filter) {
    SessionScopeFilter.ALL -> true
    SessionScopeFilter.CURRENT -> isAvailable
    SessionScopeFilter.OFFLINE -> !isAvailable
}

internal fun sessionTreeIds(ids: Set<String>, sessions: List<ChatSessionEntity>): Set<String> =
    collectSessionTree(ids, managedSessionChildren(sessions))

private fun managedSessionChildren(sessions: List<ChatSessionEntity>): Map<String?, List<ChatSessionEntity>> {
    val byId = sessions.associateBy { it.id }
    return sessions.filter { child ->
        child.parentId == null || byId[child.parentId]?.let { sameManagedSessionWorkspace(it, child) } == true
    }.groupBy { it.parentId }
}

private fun collectSessionTree(ids: Set<String>, children: Map<String?, List<ChatSessionEntity>>): Set<String> {
    val result = ids.toMutableSet()
    val pending = ArrayDeque(ids)
    while (pending.isNotEmpty()) {
        children[pending.removeFirst()].orEmpty().forEach { if (result.add(it.id)) pending.addLast(it.id) }
    }
    return result
}

internal fun sessionChildCounts(sessions: List<ChatSessionEntity>): Map<String, Int> {
    val children = managedSessionChildren(sessions)
    return children[null].orEmpty().associate { it.id to (collectSessionTree(setOf(it.id), children).size - 1) }
}

internal fun protectedSessionTreeIds(protectedIds: Set<String>, sessions: List<ChatSessionEntity>): Set<String> {
    val result = protectedIds.toMutableSet()
    val byId = sessions.associateBy { it.id }
    protectedIds.forEach { id ->
        var parent = byId[id]?.parentId
        val seen = mutableSetOf<String>()
        while (parent != null && seen.add(parent)) {
            val parentSession = byId[parent] ?: break
            if (!sameManagedSessionWorkspace(byId[id] ?: break, parentSession)) break
            result += parent
            parent = parentSession.parentId
        }
    }
    return sessionTreeIds(result, sessions)
}

internal fun escapeSessionSearch(raw: String): String =
    raw.replace("!", "!!").replace("%", "!%").replace("_", "!_")

internal fun sessionSearchSnippet(content: String, query: String): String {
    val flat = content.replace(Regex("\\s+"), " ").trim()
    val index = flat.indexOf(query, ignoreCase = true)
    if (index < 0) return flat.take(96)
    val start = (index - 40).coerceAtLeast(0)
    val end = (index + query.length + 40).coerceAtMost(flat.length)
    return (if (start > 0) "…" else "") + flat.substring(start, end) + if (end < flat.length) "…" else ""
}

internal fun AgentMessageEntity.toManagedMessage(): ManagedMessage {
    val thinking = reasoning?.takeIf { it.isNotBlank() } ?: thinkingBlocksJson?.let { raw ->
        try {
            Json.parseToJsonElement(raw).jsonArray.mapNotNull { element ->
                val block = element.jsonObject
                if (block["type"]?.jsonPrimitive?.contentOrNull == "thinking") {
                    block["thinking"]?.jsonPrimitive?.contentOrNull
                } else null
            }.joinToString("\n\n").takeIf { it.isNotBlank() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    return ManagedMessage(
        id, role, content, timestamp, thinking, toolActionTitle ?: toolName, toolArgs,
        toolCallsJson?.takeIf { it.isNotBlank() && it != "[]" && it != "null" },
        !attachmentsJson.isNullOrBlank() && attachmentsJson != "[]" && attachmentsJson != "null", isError
    )
}
