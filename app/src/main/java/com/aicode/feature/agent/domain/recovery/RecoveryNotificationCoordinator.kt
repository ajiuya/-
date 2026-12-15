package com.aicode.feature.agent.domain.recovery

import android.content.Context
import androidx.room.withTransaction
import com.aicode.R
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.dao.SubAgentInteractionDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.SubAgentInteractionEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentityResolver
import com.aicode.feature.agent.domain.memory.ProjectMemoryJournal
import com.aicode.feature.agent.domain.notification.AgentMessageAction
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.domain.subagent.SubAgentDigester
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Singleton
class RecoveryNotificationCoordinator @Inject constructor(
    private val notifications: AgentNotificationCenter,
    private val recovery: RecoveryRepository,
    private val sessions: ChatSessionDao,
    private val interactions: SubAgentInteractionDao,
    private val projectJournal: ProjectMemoryJournal,
    @param:ApplicationContext private val context: Context,
    private val database: AgentDatabase? = null
) {
    suspend fun prepareConfirmationRequests(sessionId: String? = null) {
        recovery.initialize()
        notifications.initialize()
        val recipients = sessionId?.let(::listOf) ?: notifications.pendingRecipientIds()
        for (recipient in recipients) {
            if (database != null) database.withTransaction { prepareRecipient(recipient) }
            else prepareRecipient(recipient)
        }
    }

    private suspend fun prepareRecipient(recipient: String) {
        val pending = notifications.pendingForConfirmation(recipient)
        if (pending.isEmpty()) return
        val session = sessions.getById(recipient)?.takeIf { it.id == recipient } ?: return
        if (session.executionGeneration < 0 || session.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING) return
        val unclaimed = pending.distinctBy { it.seq }.filter { item ->
            val existing = recovery.request("notification-recovery-${item.seq}")
                ?: recovery.notificationRequest(recipient, item.seq) ?: return@filter true
            if (existing.sessionId == recipient && existing.generation == session.executionGeneration) {
                when (existing.status) {
                    RecoveryStatus.ABANDONED, RecoveryStatus.COMPLETED -> notifications.discard(recipient, listOf(item.seq))
                    RecoveryStatus.QUEUED -> recovery.awaitConfirmation(existing.id)
                    else -> Unit
                }
            }
            false
        }
        if (unclaimed.isEmpty() || session.hasInvalidWorkspaceIdentity) return
        val saved = try {
            projectJournal.sessionIdentity(recipient)?.also {
                if (!session.matchesIdentity(it)) return
            }
        } catch (_: IllegalArgumentException) {
            com.aicode.core.util.FileLogger.w("RecoveryNotifications", "Invalid notification environment; leaving it pending")
            return
        }
        val request = context.getString(R.string.session_recovery_notification_request)
        val localProfile = session.workspaceRef?.profileId
        for (item in unclaimed) {
            if (localProfile == null && item.localProfileId != null) continue
            val environment = when {
                saved != null && localProfile == null -> Json.encodeToString(saved)
                item.kind == AgentNotificationKind.USER_MESSAGE -> interjectionEnvironment(session, item)
                saved != null -> {
                    val origin = saved.copy(profileId = item.localProfileId ?: requireNotNull(localProfile))
                    if (runCatching { ProjectMemoryIdentityResolver.normalize(origin) }.getOrNull() != origin) continue
                    Json.encodeToString(origin)
                }
                item.kind == AgentNotificationKind.BACKGROUND_TASK -> null
                else -> interactionEnvironment(session, item)
            } ?: continue
            val id = "notification-recovery-${item.seq}"
            val payload = AgentNotificationFormatter.buildBoundedPayload(listOf(item), session.workspacePath, request)
                ?: continue
            recovery.enqueue(recipient, payload, environment, requestId = id, inputMessageId = "input-$id")
            recovery.awaitConfirmation(id)
        }
    }

    private suspend fun interactionEnvironment(session: ChatSessionEntity, item: PendingNotification): String? {
        val ref = session.workspaceRef ?: return null
        if (item.seq <= 0 || item.eventId.isBlank() || item.sourceId.isBlank() || item.sourceId == session.id) return null
        val entry = interactions.getById(item.eventId) ?: return null
        if (!item.matchesInteraction(entry)) return null
        val source = sessions.getById(item.sourceId) ?: return null
        if (source.id != item.sourceId || source.workspaceRef != ref || source.workspacePath != session.workspacePath ||
            source.executionGeneration < 0 || source.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING) return null
        val parent = if (item.fromParent) source else session
        val child = if (item.fromParent) session else source
        if (parent.parentId != null || child.parentId != parent.id || entry.parentSessionId != parent.id ||
            entry.subSessionId != child.id || entry.parentGeneration != parent.executionGeneration ||
            entry.generation != child.executionGeneration) return null
        val row = sessions.legacyRecoveryNotification(session.id, session.executionGeneration, item.seq) ?: return null
        if (row.seq != item.seq || row.sessionId != session.id || row.generation != session.executionGeneration ||
            !row.requiresConfirmation || row.deliveredAt != null || row.retiredAt != null ||
            row.eventKey != "${session.id.length}:${session.id}:${session.executionGeneration}:${item.eventId}") return null
        return try {
            if (Json.decodeFromString<PendingNotification>(row.payloadJson) != item.copy(seq = 0)) return null
            val original = ref.identityFor(session.workspacePath) ?: return null
            val identity = original.copy(profileId = item.localProfileId ?: original.profileId)
            if (ProjectMemoryIdentityResolver.normalize(identity) != identity) return null
            projectJournal.sessionIdentity(source.id)?.let { if (it != identity) return null }
            Json.encodeToString(identity)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun PendingNotification.matchesInteraction(entry: SubAgentInteractionEntity): Boolean {
        if (entry.id != eventId || entry.instructionId != null || command != null || exitCode != null || tailOutput != null) return false
        if (kind == AgentNotificationKind.AGENT_MESSAGE) {
            if (outcome != NotificationOutcome.COMPLETED || message.isNullOrBlank() || message != entry.content ||
                detail != null || resultExcerpt != null || changedFiles.isNotEmpty()) return false
            return if (fromParent) {
                entry.kind == "MESSAGE_FROM_PARENT" && entry.origin == "PARENT" && action != AgentMessageAction.ADD_INSTRUCTION
            } else {
                entry.kind == "MESSAGE_FROM_SUB" && entry.origin == "SUB" && action == AgentMessageAction.MESSAGE
            }
        }
        if (kind != AgentNotificationKind.SUBAGENT || fromParent || message != null || action != AgentMessageAction.MESSAGE ||
            targetTitle != null || (entry.kind != "COMPLETED" && changedFiles.isNotEmpty())) return false
        val content = entry.content.takeIf { it.isNotBlank() }
        return when (entry.kind) {
            "COMPLETED" -> entry.origin == "SUB" && outcome == NotificationOutcome.COMPLETED && detail == null &&
                resultExcerpt == content?.take(SubAgentDigester.EXCERPT_MAX_CHARS)
            "FAILED" -> entry.origin == "SUB" && outcome == NotificationOutcome.FAILED && detail == content && resultExcerpt == null
            "STOPPED", "INTERRUPTED" -> outcome == NotificationOutcome.STOPPED && detail == content && resultExcerpt == null
            else -> false
        }
    }

    private fun WorkspaceRef.identityFor(path: String): ProjectMemoryIdentity? {
        if (backendKind != WorkspaceRef.BackendKind.PLUGIN && workspaceId != path) return null
        val identity = when (backendKind) {
            WorkspaceRef.BackendKind.NATIVE_LOCAL -> ProjectMemoryIdentity(
                "local_proot", projectRoot = path, profileId = profileId ?: return null
            )
            WorkspaceRef.BackendKind.NATIVE_SSH -> {
                val ssh = sshEndpoint ?: return null
                ProjectMemoryIdentity("remote_ssh", ssh.host, ssh.port, ssh.username, path)
            }
            WorkspaceRef.BackendKind.PLUGIN -> ProjectMemoryIdentity(
                "plugin", projectRoot = path, backendInstanceId = backendInstanceId, workspaceId = workspaceId
            )
        }
        return identity.takeIf { ProjectMemoryIdentityResolver.normalize(it) == it }
    }

    private fun ChatSessionEntity.matchesIdentity(saved: ProjectMemoryIdentity): Boolean {
        if (hasInvalidWorkspaceIdentity || saved.projectRoot != workspacePath) return false
        val normalized = ProjectMemoryIdentityResolver.normalize(saved)
        if (normalized.projectRoot != workspacePath) return false
        val ref = workspaceRef ?: return true
        val original = ref.identityFor(workspacePath) ?: return false
        return if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) {
            original.copy(profileId = normalized.profileId) == normalized
        } else original == normalized
    }

    private suspend fun interjectionEnvironment(session: ChatSessionEntity, item: PendingNotification): String? {
        if (item.seq <= 0 || item.sourceId.isBlank() || item.eventId != item.sourceId ||
            item.outcome != NotificationOutcome.COMPLETED || item.message.isNullOrBlank()) return null
        val source = recovery.request(item.sourceId) ?: return null
        if (source.id != item.eventId || source.sessionId != session.id || source.generation != session.executionGeneration ||
            source.status != RecoveryStatus.ABANDONED || source.activeRunId != null || source.inputMessageId.isBlank()) return null
        val input = try {
            recovery.payload(source.id)
        } catch (_: SerializationException) {
            return null
        } ?: return null
        if (input.origin != RecoveryOrigin.USER || input.isAutoTrigger || !input.persistUserMessage ||
            input.subAgentInstructionId != null || input.notificationSeqs.isNotEmpty() ||
            input.request != item.message || input.projectRoot != session.workspacePath) return null
        return try {
            source.environment.takeIf { session.matchesIdentity(Json.decodeFromString<ProjectMemoryIdentity>(it)) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
