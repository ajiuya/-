package com.aicode.feature.agent.domain.subagent

import androidx.room.withTransaction
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.dao.SubAgentInteractionDao
import com.aicode.feature.agent.data.local.dao.confirmedFinalMessageId
import com.aicode.feature.agent.data.local.dao.isValidFinalAnswer
import com.aicode.feature.agent.data.local.dao.retireUnstartedInput
import com.aicode.feature.agent.data.local.dao.stopChildRequest
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRunEntity
import com.aicode.feature.agent.data.local.entity.SubAgentInteractionEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.notification.AgentMessageAction
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.cancelUnstartedCard
import com.aicode.feature.agent.domain.session.isStoredChildOf
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

@Singleton
class SubAgentInteractionJournal private constructor(
    private val interactionDao: SubAgentInteractionDao,
    private val agentMessageDao: AgentMessageDao,
    private val chatSessionDao: ChatSessionDao,
    private val notifications: AgentNotificationCenter,
    private val database: AgentDatabase?
) {
    @Inject
    constructor(database: AgentDatabase, notifications: AgentNotificationCenter) : this(
        database.subAgentInteractionDao(), database.agentMessageDao(), database.chatSessionDao(), notifications, database
    )

    // 独立 DAO 夹具入口；生产构造器始终使用同一个 Room 数据库事务。
    internal constructor(
        interactionDao: SubAgentInteractionDao,
        agentMessageDao: AgentMessageDao,
        chatSessionDao: ChatSessionDao,
        notifications: AgentNotificationCenter = AgentNotificationCenter()
    ) : this(interactionDao, agentMessageDao, chatSessionDao, notifications, null)

    suspend fun record(
        event: SubAgentEvent,
        finish: (suspend () -> Boolean)? = null
    ): SubAgentInteractionEntity = requireNotNull(record(event, finish, onlyNew = false))

    internal suspend fun recordParentStopOnce(event: SubAgentEvent): SubAgentInteractionEntity? {
        require(event.stoppedByParent)
        return record(event, null, onlyNew = true)
    }

    private suspend fun record(event: SubAgentEvent, finish: (suspend () -> Boolean)?, onlyNew: Boolean): SubAgentInteractionEntity? {
        notifications.initialize()
        return transaction {
            val existing = interactionDao.getById(event.eventId)
            if (existing != null) {
                if (onlyNew) return@transaction null
                val entry = existingFor(event, existing)
                enqueueNotification(entry, runMessageIds = event.runMessageIds)
                return@transaction entry
            }
            if (finish != null && !finish()) throw CancellationException("Subagent run no longer owned")
            val terminal = when {
                event.stoppedByParent && database != null -> stopChild(event, database) ?: return@transaction null
                finish != null -> settledTerminal(event)
                else -> event
            }
            val entry = recordEntry(terminal)
            if (terminal.type == SubAgentEventType.INSTRUCTION_CANCELLED && database != null) {
                val dao = database.agentRecoveryDao()
                for (request in dao.requestsForSession(entry.subSessionId)) {
                    if (request.generation == entry.generation && request.status !in listOf("COMPLETED", "ABANDONED") &&
                        request.payloadJson.contains(checkNotNull(entry.instructionId))) {
                        dao.retireUnstartedInput(request, System.currentTimeMillis())
                    }
                }
            }
            enqueueNotification(entry, runMessageIds = event.runMessageIds)
            entry
        }
    }

    private suspend fun stopChild(event: SubAgentEvent, db: AgentDatabase): SubAgentEvent? {
        val child = chatSessionDao.getById(event.subSessionId) ?: return event
        val parent = chatSessionDao.getById(event.parentSessionId) ?: return event
        if (!child.isStoredChildOf(parent) ||
            event.generation != null && event.generation != child.executionGeneration ||
            event.parentGeneration != null && event.parentGeneration != parent.executionGeneration) {
            throw CancellationException("Subagent stop target changed")
        }
        val dao = db.agentRecoveryDao()
        val target = event.stopTarget
        val runId = event.runId ?: if (target == null) interactionDao.latestExecution(parent.id, child.id, null)?.runId else target.runId
        val requestId = target?.requestId ?: runId?.let { dao.runRow(it)?.requestId } ?: return event
        val request = dao.requestRow(requestId) ?: return event
        if (request.sessionId != child.id || request.generation != child.executionGeneration ||
            runId != null && request.activeRunId != runId) throw CancellationException("Subagent request changed")
        if (request.status in listOf("COMPLETED", "ABANDONED")) return null
        if (request.status !in listOf("QUEUED", "RUNNING")) return if (runId == null && target != null) event else null
        val bound = event.copy(runId = request.activeRunId, generation = child.executionGeneration,
            parentGeneration = parent.executionGeneration)
        val now = System.currentTimeMillis()
        dao.stopChildRequest(request, now)
        if (dao.requestRow(request.id)?.status == "COMPLETED") return settledTerminal(bound)
        if (request.payloadJson.contains("\"subAgentInstructionId\"")) {
            db.cancelUnstartedCard(request, Json.decodeFromString<RecoveryRequestPayload>(request.payloadJson), event.detail, now)
        }
        return bound
    }

    private suspend fun settledTerminal(event: SubAgentEvent): SubAgentEvent {
        if (event.runId == null || event.type != SubAgentEventType.FAILED && event.type != SubAgentEventType.STOPPED) return event
        val run = interactionDao.recoveryRunsForChild(event.subSessionId).find { it.id == event.runId } ?: return event
        if (run.status != "COMPLETED" || event.generation != null && event.generation != run.generation) return event
        val start = interactionDao.latestExecution(event.parentSessionId, event.subSessionId, run.id) ?: return event
        val parent = chatSessionDao.getById(event.parentSessionId) ?: return event
        if (event.parentGeneration != null && event.parentGeneration != parent.executionGeneration ||
            chatSessionDao.getById(event.subSessionId)?.executionGeneration != run.generation) return event
        val source = confirmedAnswer(start, run, parent.executionGeneration) ?: return event
        return event.copy(type = SubAgentEventType.COMPLETED, detail = "", origin = null,
            sourceMessageId = source.takeIf { it.isAssistantBody() }?.id)
    }

    private suspend fun confirmedAnswer(
        start: SubAgentInteractionEntity, run: RecoveryRunEntity, parentGeneration: Long
    ): AgentMessageEntity? {
        if (start.kind != SubAgentEventType.STARTED.name || start.runId != run.id || start.subSessionId != run.sessionId ||
            start.generation != run.generation || start.parentGeneration != parentGeneration) return null
        val source = agentMessageDao.getMessageById(run.confirmedFinalMessageId() ?: return null) ?: return null
        return source.takeIf { it.sessionId == run.sessionId && it.isValidFinalAnswer() }
    }

    suspend fun isCurrent(entry: SubAgentInteractionEntity): Boolean {
        val parent = chatSessionDao.getById(entry.parentSessionId) ?: return false
        if (entry.parentGeneration != null && parent.executionGeneration != entry.parentGeneration) return false
        val child = chatSessionDao.getById(entry.subSessionId)
        if (entry.kind == SubAgentEventType.STOPPED.name && entry.runId != null &&
            interactionDao.latestExecution(entry.parentSessionId, entry.subSessionId, null)?.runId != entry.runId) return false
        return if (child == null) entry.kind == SubAgentEventType.DELETED.name
        else child.isStoredChildOf(parent) && (entry.generation == null || child.executionGeneration == entry.generation)
    }

    private suspend fun recordEntry(event: SubAgentEvent): SubAgentInteractionEntity {
        require(event.eventId.isNotBlank()) { "Subagent interaction requires an event id" }
        require(event.parentSessionId != event.subSessionId) { "A subagent cannot be its own parent" }
        val parent = requireNotNull(chatSessionDao.getById(event.parentSessionId)) {
            "Subagent interaction parent session does not exist"
        }
        val child = requireNotNull(chatSessionDao.getById(event.subSessionId)) {
            "Subagent interaction child session does not exist"
        }
        require(child.isStoredChildOf(parent)) { "Subagent interaction does not belong to this parent" }
        val isInstructionResolution = event.type == SubAgentEventType.STARTED ||
            event.type == SubAgentEventType.INSTRUCTION_CANCELLED
        require(event.instructionId == null || isInstructionResolution) {
            "Only STARTED or INSTRUCTION_CANCELLED can reference an accepted user instruction"
        }
        if (event.type == SubAgentEventType.INSTRUCTION_CANCELLED) {
            require(!event.instructionId.isNullOrBlank()) {
                "INSTRUCTION_CANCELLED requires an accepted user instruction id"
            }
        }
        if (isInstructionResolution) {
            require(event.sourceMessageId == null) {
                "Instruction resolution identity is not an assistant source message id"
            }
            event.instructionId?.let { instructionId ->
                val instruction = requireNotNull(interactionDao.getById(instructionId)) {
                    "Instruction has not been accepted"
                }
                require(instruction.parentSessionId == parent.id && instruction.subSessionId == child.id &&
                    instruction.kind == SubAgentEventType.MESSAGE_FROM_PARENT.name && instruction.origin == "USER") {
                    "Instruction resolution must reference a USER message accepted for this same parent and child"
                }
            }
        }

        val sourceMessage = event.sourceMessageId?.let { sourceMessageId ->
            val source = requireNotNull(agentMessageDao.getMessageById(sourceMessageId)) {
                "Subagent interaction source message does not exist"
            }
            require(source.sessionId == child.id) { "Source message does not belong to this child" }
            if (event.type == SubAgentEventType.COMPLETED) {
                require(source.isAssistantBody()) { "Completion source must be an assistant body" }
            }
            source
        }
        val start = if (event.type in setOf(SubAgentEventType.COMPLETED, SubAgentEventType.FAILED,
                SubAgentEventType.STOPPED, SubAgentEventType.INTERRUPTED) &&
            !(event.stoppedByParent && event.stopTarget != null && event.runId == null)) {
            interactionDao.latestExecution(parent.id, child.id, event.runId)
        } else null
        val entry = SubAgentInteractionEntity(
            id = event.eventId,
            parentSessionId = parent.id,
            subSessionId = child.id,
            kind = event.type.name,
            content = if (event.type == SubAgentEventType.COMPLETED && sourceMessage != null) {
                sourceMessage.content
            } else {
                event.detail
            },
            timestamp = event.timestamp,
            origin = event.origin ?: event.type.defaultOrigin(),
            sourceMessageId = sourceMessage?.id,
            title = child.title,
            model = child.model ?: parent.model,
            instructionId = event.instructionId,
            generation = event.generation ?: start?.generation ?: child.executionGeneration,
            parentGeneration = event.parentGeneration ?: start?.parentGeneration ?: parent.executionGeneration,
            runId = event.runId ?: start?.runId,
            agentName = start?.agentName ?: child.subagentType?.takeIf { it.isNotBlank() && it != "subagent" }
        )
        if (interactionDao.insertIgnore(entry) != -1L) return entry
        return existingFor(event, checkNotNull(interactionDao.getById(event.eventId)) {
            "Ignored subagent interaction is missing"
        })
    }

    /** 冷启动恢复审计，不广播 SPAWNED/消息，也不恢复并发槽位。 */
    suspend fun recoverInterrupted(detail: String = ""): List<SubAgentInteractionEntity> {
        notifications.initialize()
        return transaction {
            val recovered = mutableListOf<SubAgentInteractionEntity>()
            for (start in interactionDao.getUnfinishedExecutions()) {
                val parent = chatSessionDao.getById(start.parentSessionId) ?: continue
                val child = chatSessionDao.getById(start.subSessionId) ?: continue
                if (!child.isStoredChildOf(parent)) continue
                if (start.generation != null && start.generation != child.executionGeneration ||
                    start.parentGeneration != null && start.parentGeneration != parent.executionGeneration) continue
                val runs = interactionDao.recoveryRunsForChild(child.id)
                val run = if (start.runId != null) runs.find { it.id == start.runId } else runs.firstOrNull {
                    it.generation == child.executionGeneration &&
                        (start.kind == SubAgentEventType.SPAWNED.name && it.createdAt >= start.timestamp ||
                            it.createdAt <= start.timestamp && (it.endedAt == null || it.endedAt >= start.timestamp))
                }
                // 没有执行代际的旧导入日志只读；恢复账本才能证明它属于待恢复执行。
                if (start.generation == null && run == null) continue
                if (run != null && (run.generation != child.executionGeneration || run.status in listOf("RUNNING", "ABANDONED"))) continue
                if (run?.status == "COMPLETED") {
                    val source = confirmedAnswer(start, run, parent.executionGeneration) ?: continue
                    val body = source.takeIf { it.isAssistantBody() }
                    val completed = start.copy(
                        id = "terminal-${run.id}",
                        kind = SubAgentEventType.COMPLETED.name,
                        content = body?.content.orEmpty(),
                        timestamp = maxOf(run.endedAt ?: run.updatedAt, start.timestamp + 1),
                        origin = SubAgentEventType.COMPLETED.defaultOrigin(),
                        sourceMessageId = body?.id,
                        instructionId = null
                    )
                    if (interactionDao.insertIgnore(completed) != -1L) {
                        recovered += completed
                        enqueueNotification(completed, requiresConfirmation = true)
                    }
                    continue
                }
                val interrupted = start.copy(
                    id = "interrupted:${start.id}",
                    kind = SubAgentEventType.INTERRUPTED.name,
                    content = detail,
                    timestamp = maxOf(System.currentTimeMillis(), start.timestamp + 1),
                    origin = "SYSTEM",
                    sourceMessageId = null,
                    instructionId = null,
                    generation = start.generation ?: child.executionGeneration,
                    parentGeneration = start.parentGeneration ?: parent.executionGeneration,
                    runId = run?.id ?: start.runId
                )
                if (interactionDao.insertIgnore(interrupted) != -1L) recovered += interrupted
                enqueueNotification(interrupted, requiresConfirmation = true)
            }
            recovered
        }
    }

    private suspend fun enqueueNotification(
        entry: SubAgentInteractionEntity,
        requiresConfirmation: Boolean = false,
        runMessageIds: Set<String> = emptySet()
    ) {
        val parentGeneration = entry.parentGeneration ?: return
        val childGeneration = entry.generation ?: return
        val parent = chatSessionDao.getById(entry.parentSessionId) ?: return
        val child = chatSessionDao.getById(entry.subSessionId)
        if (parent.executionGeneration != parentGeneration) return
        if (child != null && (!child.isStoredChildOf(parent) || child.executionGeneration != childGeneration)) return
        val kind = SubAgentEventType.valueOf(entry.kind)
        if (kind == SubAgentEventType.STOPPED && entry.origin == "PARENT") return
        val item: PendingNotification
        val recipient: String
        val generation: Long
        when (kind) {
            SubAgentEventType.COMPLETED, SubAgentEventType.FAILED, SubAgentEventType.STOPPED,
            SubAgentEventType.INTERRUPTED -> {
                recipient = entry.parentSessionId
                generation = parentGeneration
                item = PendingNotification(
                    kind = AgentNotificationKind.SUBAGENT,
                    sourceId = entry.subSessionId,
                    title = entry.agentName ?: entry.title.orEmpty(),
                    outcome = when (kind) {
                        SubAgentEventType.COMPLETED -> NotificationOutcome.COMPLETED
                        SubAgentEventType.FAILED -> NotificationOutcome.FAILED
                        else -> NotificationOutcome.STOPPED
                    },
                    detail = entry.content.takeIf { kind != SubAgentEventType.COMPLETED && it.isNotBlank() },
                    resultExcerpt = entry.content.takeIf { kind == SubAgentEventType.COMPLETED && it.isNotBlank() }
                        ?.take(SubAgentDigester.EXCERPT_MAX_CHARS),
                    changedFiles = if (kind == SubAgentEventType.COMPLETED) changedFiles(entry, runMessageIds) else emptyList(),
                    eventId = entry.id
                )
            }
            SubAgentEventType.MESSAGE_FROM_PARENT, SubAgentEventType.MESSAGE_FROM_SUB -> {
                if (entry.origin == "USER" || entry.content.isBlank()) return
                val fromParent = kind == SubAgentEventType.MESSAGE_FROM_PARENT
                recipient = if (fromParent) entry.subSessionId else entry.parentSessionId
                generation = if (fromParent) childGeneration else parentGeneration
                item = PendingNotification(
                    kind = AgentNotificationKind.AGENT_MESSAGE,
                    sourceId = if (fromParent) entry.parentSessionId else entry.subSessionId,
                    title = if (fromParent) parent.title else entry.agentName ?: entry.title.orEmpty(),
                    outcome = NotificationOutcome.COMPLETED,
                    message = entry.content,
                    fromParent = fromParent,
                    action = if (fromParent) {
                        if (entry.origin == "USER") AgentMessageAction.ADD_INSTRUCTION else AgentMessageAction.CORRECTION
                    } else AgentMessageAction.MESSAGE,
                    targetTitle = child?.subagentType?.takeIf { it.isNotBlank() && it != "subagent" }
                        ?: child?.title,
                    eventId = entry.id
                )
            }
            else -> return
        }
        val original = parent.workspaceRef?.profileId
        val profile = if (original == null) null else {
            val sourceGeneration = if (item.fromParent) parentGeneration else childGeneration
            val environment = database?.agentRecoveryDao()?.notificationEnvironment(item.sourceId, sourceGeneration, entry.runId)
            if (environment == null) original else {
                val identity = runCatching { Json.decodeFromString<ProjectMemoryIdentity>(environment) }.getOrNull() ?: return
                if (identity.mode != "local_proot" || identity.projectRoot != parent.workspacePath || identity.profileId.isBlank()) return
                identity.profileId
            }
        }
        notifications.enqueue(recipient, item.copy(localProfileId = profile), generation,
            requiresConfirmation || kind == SubAgentEventType.INTERRUPTED)
    }

    private suspend fun changedFiles(entry: SubAgentInteractionEntity, messageIds: Set<String>): List<String> {
        val sources = messageIds.toList().chunked(400).flatMap {
            interactionDao.changedFileSources(entry.subSessionId, it)
        }
        return SubAgentDigester.digest(sources.map {
            AgentMessageEntity(it.id, entry.subSessionId, "TOOL", "", 0, toolName = it.toolName, toolArgs = it.toolArgs)
        }).changedFiles
    }

    private suspend fun <T> transaction(block: suspend () -> T): T =
        if (database != null) database.withTransaction { block() } else block()

    private fun existingFor(event: SubAgentEvent, entry: SubAgentInteractionEntity): SubAgentInteractionEntity {
        require(entry.parentSessionId == event.parentSessionId &&
            entry.subSessionId == event.subSessionId && entry.kind == event.type.name &&
            entry.instructionId == event.instructionId && (!event.stoppedByParent || entry.origin == "PARENT") &&
            (event.generation == null || entry.generation == event.generation) &&
            (event.parentGeneration == null || entry.parentGeneration == event.parentGeneration) &&
            (event.runId == null || entry.runId == event.runId)) {
            "Subagent interaction event id was reused for a different relationship, execution, kind or instruction"
        }
        return entry
    }

    private fun AgentMessageEntity.isAssistantBody(): Boolean =
        role == "ASSISTANT" && content.isNotBlank() && !isContextSummary && !isCompactionMarker && !isContextExcluded
}

internal fun SubAgentEventType.defaultOrigin(): String = when (this) {
    SubAgentEventType.SPAWNED, SubAgentEventType.MESSAGE_FROM_PARENT -> "PARENT"
    SubAgentEventType.MESSAGE_FROM_SUB, SubAgentEventType.COMPLETED, SubAgentEventType.FAILED -> "SUB"
    SubAgentEventType.STOPPED, SubAgentEventType.DELETED, SubAgentEventType.STARTED,
    SubAgentEventType.INSTRUCTION_CANCELLED, SubAgentEventType.INTERRUPTED -> "SYSTEM"
}
