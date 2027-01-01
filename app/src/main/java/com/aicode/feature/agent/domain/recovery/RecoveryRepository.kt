package com.aicode.feature.agent.domain.recovery

import androidx.room.withTransaction
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.dao.AgentRecoveryDao
import com.aicode.feature.agent.data.local.dao.RecoveryPendingRows
import com.aicode.feature.agent.data.local.dao.confirmedFinalMessageId
import com.aicode.feature.agent.data.local.dao.currentDraft
import com.aicode.feature.agent.data.local.dao.notificationSeqs
import com.aicode.feature.agent.data.local.dao.recoverySnapshot
import com.aicode.feature.agent.data.local.dao.resumeSnapshot
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.RecoveryDraftEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRunEntity
import com.aicode.feature.agent.data.local.entity.RecoveryToolEntity
import com.aicode.feature.agent.data.local.entity.TodoItemEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.plan.SubmitPlanTool
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import com.aicode.feature.agent.domain.workflow.ToolPreviewImageCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal suspend fun AgentDatabase.cancelUnstartedCard(
    request: RecoveryRequestEntity, input: RecoveryRequestPayload, detail: String, now: Long
) {
    val instructionId = input.subAgentInstructionId
    if (input.origin != RecoveryOrigin.CARD || instructionId.isNullOrBlank() || input.notificationSeqs.isNotEmpty() ||
        input.isAutoTrigger || !input.persistUserMessage) return
    val interactions = subAgentInteractionDao()
    val accepted = interactions.getById(instructionId) ?: return
    val parentId = accepted.parentSessionId
    val parentGeneration = accepted.parentGeneration ?: return
    val recovery = agentRecoveryDao()
    val childId = request.sessionId
    if (accepted.kind != "MESSAGE_FROM_PARENT" || accepted.origin != "USER" || accepted.content != input.request ||
        accepted.subSessionId != childId || accepted.generation != request.generation || parentId == childId ||
        !recovery.isInRecoveryScope(parentId, parentGeneration, input.projectRoot, childId, request.generation) ||
        interactions.hasInstructionResolution(parentId, childId, instructionId) || recovery.messageRow(request.inputMessageId) != null) return
    for (run in recovery.runsForRequest(request.id)) {
        if (run.step > 0 || run.committedStep > 0 || interactions.latestExecution(parentId, childId, run.id)?.kind == "STARTED") return
    }
    val cancellation = accepted.copy(
        id = "instruction-cancelled:$instructionId", kind = "INSTRUCTION_CANCELLED", origin = "SYSTEM",
        content = detail, timestamp = maxOf(now, accepted.timestamp + 1),
        instructionId = instructionId, sourceMessageId = null, runId = null
    )
    check(interactions.insertIgnore(cancellation) != -1L) { "Subagent cancellation event id conflict" }
}

@Singleton
class RecoveryRepository private constructor(
    private val recoveryDao: AgentRecoveryDao,
    private val database: AgentDatabase?
) {
    @Inject constructor(database: AgentDatabase) : this(database.agentRecoveryDao(), database)

    internal constructor(recoveryDao: AgentRecoveryDao) : this(recoveryDao, null)

    private suspend fun <T> notificationTransaction(notifications: AgentNotificationCenter, block: suspend () -> T): T {
        notifications.initialize()
        return if (database != null) database.withTransaction(block) else block()
    }

    private val ownerFence = UUID.randomUUID().toString()
    private val initializationMutex = Mutex()
    private var initialized = false
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun initialize() {
        initializationMutex.withLock {
            if (initialized) return
            recoveryDao.initializeRecovery(ownerFence, System.currentTimeMillis())
            initialized = true
        }
    }

    suspend fun enqueue(
        sessionId: String,
        payload: RecoveryRequestPayload,
        environment: String,
        requestId: String = UUID.randomUUID().toString(),
        inputMessageId: String = UUID.randomUUID().toString()
    ): RecoveryRequest {
        initialize()
        require(environment.isNotBlank() && requestId.isNotBlank() && inputMessageId.isNotBlank())
        val payloadJson = encodePayload(payload)
        val now = System.currentTimeMillis()
        return checkNotNull(recoveryDao.enqueueRequest(RecoveryRequestEntity(
            id = requestId, sessionId = sessionId, generation = 0, environment = environment,
            inputMessageId = inputMessageId, queueOrder = 0, payloadJson = payloadJson, status = "QUEUED",
            activeRunId = null, continuationCount = 0, continuationOutputTokens = 0, continuationChars = 0,
            createdAt = now, updatedAt = now
        ))) { "Target session deleted" }.toModel()
    }

    suspend fun updateQueued(requestId: String, payload: RecoveryRequestPayload): Boolean =
        recoveryDao.updateQueuedRequest(requestId, encodePayload(payload), System.currentTimeMillis())

    suspend fun reorderQueued(sessionId: String, requestIds: List<String>): Boolean =
        recoveryDao.reorderQueuedRequests(sessionId, requestIds, System.currentTimeMillis())

    suspend fun claim(requestId: String, environment: String, confirmed: Boolean = false): RecoveryRun? {
        initialize()
        return recoveryDao.claimRequest(
            requestId, environment, confirmed, UUID.randomUUID().toString(), ownerFence, System.currentTimeMillis()
        )?.toModel()
    }

    suspend fun awaitConfirmation(requestId: String): Boolean =
        recoveryDao.awaitRecoveryConfirmation(requestId, System.currentTimeMillis())

    suspend fun claimPending(
        scope: RecoveryScope,
        target: PendingRecoveryTarget,
        environment: String,
        unknownToolsVerified: Boolean
    ): RecoveryRun? {
        initialize()
        return recoveryDao.claimPendingRecovery(
            scope, target, environment, unknownToolsVerified, UUID.randomUUID().toString(), ownerFence, System.currentTimeMillis()
        )?.toModel()
    }

    fun observePending(sessionId: String): Flow<List<RecoveryItem>> = pendingItems(recoveryDao.observePendingRows(sessionId))

    fun observePending(scope: RecoveryScope): Flow<List<RecoveryItem>> =
        pendingItems(recoveryDao.observePendingScopeRows(scope.sessionId, scope.generation, scope.workspacePath))

    private fun pendingItems(pendingRows: Flow<List<RecoveryPendingRows>>): Flow<List<RecoveryItem>> =
        pendingRows.onStart { initialize() }.map { rows ->
            rows.map { row ->
                val active = row.runs.singleOrNull { it.run.id == row.request.activeRunId }
                val tools = row.runs.flatMap { it.tools }
                val draft = active?.let { current ->
                    current.run.currentDraft(current.drafts.singleOrNull())?.toModel()
                        ?: current.run.resumeSnapshot()?.takeIf {
                            current.run.committedStep == 0 && it.draftText.isNotEmpty()
                        }?.let {
                            RecoveryDraft(it.sourceRunId, it.sourceStep, it.sourceRevision, it.draftText, current.run.updatedAt)
                        }
                }
                RecoveryItem(
                    request = row.request.toModel(),
                    payload = json.decodeFromString(row.request.payloadJson),
                    run = active?.run?.toModel(),
                    draft = draft,
                    unknownTools = tools.filter { it.status == "UNKNOWN" }.map { it.toModel() },
                    pendingTools = tools.filter {
                        it.assistantMessageId != null && it.status in listOf("DECLARED", "WAITING_APPROVAL", "STARTED")
                    }.map { it.toModel() },
                    holdReason = row.sessions.singleOrNull()?.autoDispatchBlockedReason,
                    stage = active?.let {
                        it.run.recoverySnapshot(it.drafts.singleOrNull(), tools, row.request.inputMessageId in row.inputMessageIds).stage
                    } ?: RecoveryStage.NOT_STARTED
                )
            }
        }

    internal suspend fun restoreToolImages(
        request: RecoveryRequest,
        history: List<AgentMessage>,
        cache: ToolPreviewImageCache
    ): List<AgentMessage> {
        val calls = recoveryDao.toolsForRequest(request.id).filter {
            it.toolName == "viewImage" && it.status == "FINISHED" && it.resultMessageId != null && it.assistantMessageId != null
        }.groupBy { it.toolCallId }
        if (calls.isEmpty()) return history
        val declarations = history.filterIsInstance<AgentMessage.AssistantMessage>().associateBy { it.id }
        val restored = history.toMutableList()
        var remaining = ToolPreviewImageCache.MAX_CALL_BYTES
        for (index in history.indices.reversed()) {
            val message = history[index] as? AgentMessage.ToolResultMessage ?: continue
            val call = calls[message.id]?.singleOrNull() ?: continue
            if (message.toolName != call.toolName || message.messageId != call.resultMessageId) continue
            val assistant = declarations[call.assistantMessageId] ?: continue
            if (assistant.toolCalls.none { it.id == message.id && it.name == call.toolName }) continue
            val row = recoveryDao.messageRow(message.messageId) ?: continue
            if (row.sessionId != request.sessionId || row.toolCallId != message.id || row.toolName != call.toolName ||
                row.role != "TOOL" || row.isError || row.isCompacted || row.isContextExcluded || row.content != message.result) continue
            val attachments = row.toUIMessage().attachments
            val totalBytes = attachments.sumOf { it.sizeBytes }
            if (attachments.isEmpty() || totalBytes > remaining) continue
            val images = cache.restore(request.sessionId, message.id, message.toolName, attachments)
            if (images.isEmpty()) continue
            restored[index] = message.copy(images = images)
            remaining -= totalBytes.toInt()
            if (remaining == 0) break
        }
        return restored
    }

    suspend fun request(requestId: String): RecoveryRequest? = recoveryDao.requestRow(requestId)?.toModel()

    suspend fun notificationRequest(sessionId: String, seq: Long): RecoveryRequest? {
        val generation = recoveryDao.sessionGate(sessionId)?.executionGeneration ?: return null
        return recoveryDao.requestsForSession(sessionId).firstOrNull {
            it.generation == generation && seq in it.notificationSeqs()
        }?.toModel()
    }

    suspend fun unboundNotifications(sessionId: String, items: List<PendingNotification>): List<PendingNotification> {
        if (items.isEmpty()) return emptyList()
        val generation = recoveryDao.sessionGate(sessionId)?.executionGeneration ?: return emptyList()
        val bound = mutableSetOf<Long>()
        for (row in recoveryDao.requestsForSession(sessionId)) {
            if (row.generation == generation) bound += row.notificationSeqs()
        }
        return items.filterNot { it.seq in bound }
    }

    fun observeNotificationInputMessageIds(sessionId: String): Flow<Map<Long, String>> =
        recoveryDao.observeRequestsForSession(sessionId).map { requests ->
            buildMap {
                requests.forEach { request ->
                    val seqs = runCatching {
                        json.decodeFromString<RecoveryRequestPayload>(request.payloadJson).notificationSeqs
                    }.getOrDefault(emptyList())
                    seqs.forEach { seq -> put(seq, request.inputMessageId) }
                }
            }
        }

    suspend fun payload(requestId: String): RecoveryRequestPayload? =
        recoveryDao.requestRow(requestId)?.let { json.decodeFromString(it.payloadJson) }

    suspend fun run(runId: String): RecoveryRun? = recoveryDao.runRow(runId)?.toModel()

    suspend fun runFor(requestId: String): RecoveryRun? =
        recoveryDao.requestRow(requestId)?.activeRunId?.let { run(it) }

    suspend fun isCurrent(runId: String): Boolean = recoveryDao.ownedRunning(runId, ownerFence) != null

    internal suspend fun isCurrentForSession(runId: String, sessionId: String): Boolean =
        recoveryDao.ownedRunning(runId, ownerFence)?.sessionId == sessionId

    suspend fun canDispatch(sessionId: String): Boolean {
        val session = recoveryDao.sessionGate(sessionId) ?: return false
        return session.autoDispatchBlockedReason == null
    }

    suspend fun beginStep(runId: String): RecoveryStep? =
        recoveryDao.beginRecoveryStep(runId, ownerFence, System.currentTimeMillis())

    suspend fun restartStream(runId: String, step: RecoveryStep): RecoveryStep? =
        recoveryDao.restartRecoveryStream(runId, ownerFence, step, System.currentTimeMillis())

    suspend fun clearThinkingSnapshots(
        runId: String,
        sessionId: String,
        step: RecoveryStep,
        messageIds: List<String>
    ): Boolean = recoveryDao.clearRecoveryThinkingSnapshots(runId, ownerFence, sessionId, step, messageIds)

    suspend fun saveDraft(runId: String, step: RecoveryStep, text: String, force: Boolean = false): Boolean =
        recoveryDao.saveRecoveryDraft(
            runId, ownerFence, step, capDraftText(text),
            System.currentTimeMillis(), if (force) 0 else DRAFT_MINIMUM_INTERVAL_MS, MAX_DRAFT_BYTES
        )

    suspend fun declareTools(runId: String, step: RecoveryStep, calls: List<RecoveryToolCall>): Boolean =
        recoveryDao.declareRecoveryTools(runId, ownerFence, step, calls, System.currentTimeMillis())

    suspend fun markToolWaitingApproval(runId: String, toolCallId: String): Boolean =
        recoveryDao.markRecoveryTool(runId, ownerFence, toolCallId, false, System.currentTimeMillis())

    suspend fun markToolStarted(runId: String, toolCallId: String): Boolean =
        recoveryDao.markRecoveryTool(runId, ownerFence, toolCallId, true, System.currentTimeMillis())

    internal suspend fun recordRejection(runId: String, callId: String, plan: Boolean) {
        suspend fun record() {
            val run = recoveryDao.ownedRunning(runId, ownerFence) ?: return
            if (run.step <= 0 || run.step != run.committedStep || run.confirmedFinalMessageId() != null) return
            val denied = recoveryDao.toolRow(run.id, callId) ?: return
            if (denied.step != run.step || denied.revision != run.revision || denied.assistantMessageId == null) return
            if (plan) {
                if (denied.toolName != SubmitPlanTool.NAME || denied.status != "STARTED") return
            } else if (denied.status != "WAITING_APPROVAL") return
            val proof = RecoveryResumeSnapshot(RecoveryStage.TOOLS_NOT_EXECUTED, "", run.id, run.step, run.revision,
                rejectedToolCallId = denied.toolCallId)
            recoveryDao.updateRunRow(run.copy(resumeSnapshotJson = json.encodeToString(proof)))
        }
        if (database != null) database.withTransaction { record() } else record()
    }

    internal suspend fun recordDeviceToolRejection(runId: String, callId: String) {
        suspend fun record() {
            val run = recoveryDao.ownedRunning(runId, ownerFence) ?: return
            if (run.step <= 0 || run.step != run.committedStep || run.confirmedFinalMessageId() != null) return
            val denied = recoveryDao.toolRow(run.id, callId) ?: return
            if (denied.toolName !in DeviceToolsCatalog.names || denied.status != "STARTED" ||
                denied.step != run.step || denied.revision != run.revision
            ) return
            val assistant = denied.assistantMessageId?.let { recoveryDao.messageRow(it) } ?: return
            if (assistant.sessionId != run.sessionId || assistant.role != "ASSISTANT") return
            val calls = assistant.toolCallsJson?.let {
                runCatching { json.decodeFromString<List<ToolCall>>(it) }.getOrNull()
            } ?: return
            if (calls.none { it.id == callId && it.name == denied.toolName }) return
            val proof = RecoveryResumeSnapshot(RecoveryStage.TOOLS_UNKNOWN, "", run.id, run.step, run.revision,
                rejectedToolCallId = denied.toolCallId)
            recoveryDao.updateRunRow(run.copy(resumeSnapshotJson = json.encodeToString(proof)))
        }
        if (database != null) database.withTransaction { record() } else record()
    }

    internal suspend fun commitCommandResult(runId: String, sessionId: String, save: suspend () -> Unit) {
        suspend fun commit() {
            val run = recoveryDao.ownedRunning(runId, ownerFence)
            if (run == null || run.sessionId != sessionId || run.step != 0) throw CancellationException("Command owner changed")
            save()
            if (!finish(runId, RecoveryStatus.COMPLETED)) throw CancellationException("Command outcome changed")
        }
        if (database != null) database.withTransaction { commit() } else commit()
    }

    suspend fun commitInput(runId: String, entity: AgentMessageEntity, notificationSeqs: List<Long> = emptyList()): Boolean =
        recoveryDao.commitRecoveryInput(runId, ownerFence, entity, notificationSeqs)

    suspend fun commitSupplementalInput(runId: String, entity: AgentMessageEntity): Boolean =
        recoveryDao.commitRecoverySupplementalInput(runId, ownerFence, entity)

    suspend fun freezeInputSnapshot(runId: String, snapshotJson: String, messageId: String? = null): String? =
        recoveryDao.freezeRecoveryInputSnapshot(runId, ownerFence, snapshotJson, messageId)

    suspend fun commitAssistant(runId: String, step: RecoveryStep, entity: AgentMessageEntity, finalAnswer: Boolean = false): Boolean =
        recoveryDao.commitRecoveryAssistant(runId, ownerFence, step, entity, System.currentTimeMillis(), finalAnswer)

    suspend fun commitToolPlaceholder(runId: String, entity: AgentMessageEntity): Boolean =
        recoveryDao.commitRecoveryToolPlaceholder(runId, ownerFence, entity)

    suspend fun updateToolTiming(runId: String, callId: String, startedAtMs: Long?, durationMs: Long?): Boolean =
        recoveryDao.updateRecoveryToolTiming(runId, ownerFence, callId, startedAtMs, durationMs)

    suspend fun updateTurnDuration(runId: String, messageId: String, durationMs: Long): Boolean =
        recoveryDao.updateRecoveryTurnDuration(runId, ownerFence, messageId, durationMs)

    suspend fun commitToolResult(runId: String, entity: AgentMessageEntity, notificationSeqs: List<Long> = emptyList()): Boolean =
        recoveryDao.commitRecoveryToolResult(runId, ownerFence, entity, System.currentTimeMillis(), notificationSeqs)

    suspend fun commitScopedToolResults(
        scope: RecoveryScope,
        target: PendingRecoveryTarget,
        runId: String,
        results: List<AgentMessageEntity>
    ): Boolean = recoveryDao.commitScopedRecoveryToolResults(scope, target, runId, ownerFence, results, System.currentTimeMillis())

    suspend fun replaceTodos(runId: String, items: List<TodoItemEntity>): Boolean =
        recoveryDao.replaceRecoveryTodos(runId, ownerFence, items)

    suspend fun finish(runId: String, status: RecoveryStatus, holdReason: String? = null): Boolean =
        recoveryDao.finishRecoveryRun(runId, ownerFence, status.name, holdReason, System.currentTimeMillis())

    suspend fun abandonPending(requestId: String, sessionId: String): Boolean =
        recoveryDao.abandonPendingRecoveryRequest(requestId, sessionId, System.currentTimeMillis())

    suspend fun abandonPending(
        scope: RecoveryScope,
        target: PendingRecoveryTarget,
        notifications: AgentNotificationCenter,
        cancellationDetail: String = ""
    ): Boolean = notificationTransaction(notifications) {
        val now = System.currentTimeMillis()
        if (!recoveryDao.abandonScopedRecovery(scope, target, now)) return@notificationTransaction false
        val request = recoveryDao.requestRow(target.requestId) ?: return@notificationTransaction true
        val input = json.decodeFromString<RecoveryRequestPayload>(request.payloadJson)
        if (input.notificationSeqs.isNotEmpty()) {
            notifications.discard(target.sessionId, input.notificationSeqs)
            return@notificationTransaction true
        }
        if (input.projectRoot == scope.workspacePath) database?.cancelUnstartedCard(request, input, cancellationDetail, now)
        true
    }

    suspend fun interject(requestId: String, sessionId: String, generation: Long, notifications: AgentNotificationCenter): Long =
        notificationTransaction(notifications) {
            val row = recoveryDao.requestRow(requestId) ?: return@notificationTransaction 0L
            if (row.sessionId != sessionId || row.generation != generation || row.activeRunId != null ||
                row.status !in setOf("QUEUED", "AWAITING_CONFIRMATION")) return@notificationTransaction 0L
            val input = json.decodeFromString<RecoveryRequestPayload>(row.payloadJson)
            if (input.subAgentInstructionId != null || input.notificationSeqs.isNotEmpty()) return@notificationTransaction 0L
            val gate = recoveryDao.sessionGate(sessionId) ?: return@notificationTransaction 0L
            if (gate.executionGeneration != generation || gate.autoDispatchBlockedReason != null &&
                gate.autoDispatchBlockedReason !in setOf("PLAN_REJECTED", "USER_STOPPED")) return@notificationTransaction 0L
            if (!abandon(requestId)) return@notificationTransaction 0L
            val seq = notifications.enqueue(sessionId, PendingNotification(
                kind = AgentNotificationKind.USER_MESSAGE, sourceId = requestId, title = "",
                outcome = NotificationOutcome.COMPLETED, message = input.request, eventId = requestId,
                localProfileId = runCatching { json.decodeFromString<ProjectMemoryIdentity>(row.environment) }.getOrNull()
                    ?.takeIf { it.mode == "local_proot" }?.profileId
            ), generation)
            check(seq > 0) { "Notification recipient changed during handoff" }
            if (gate.autoDispatchBlockedReason != null) check(clearExplicitHold(sessionId))
            seq
        }

    suspend fun isInScope(scope: RecoveryScope, target: PendingRecoveryTarget): Boolean =
        recoveryDao.isInRecoveryScope(scope.sessionId, scope.generation, scope.workspacePath, target.sessionId, target.generation)

    suspend fun abandon(requestId: String): Boolean =
        recoveryDao.abandonRecoveryRequest(requestId, System.currentTimeMillis())

    suspend fun invalidateSession(sessionId: String, reason: String, generationBump: Boolean = true): Boolean {
        require(reason.isNotBlank())
        return recoveryDao.invalidateRecoverySession(sessionId, reason, generationBump, System.currentTimeMillis())
    }

    suspend fun deleteSession(sessionId: String, reason: String = "session_deleted"): Boolean {
        require(reason.isNotBlank())
        return recoveryDao.deleteRecoverySession(sessionId, reason)
    }

    suspend fun holdSession(sessionId: String, reason: String): Boolean {
        require(reason.isNotBlank())
        return recoveryDao.holdRecoverySession(sessionId, reason, System.currentTimeMillis())
    }

    suspend fun discardUnboundNotifications(
        sessionId: String, notifications: AgentNotificationCenter, activeProfile: String? = null, originalProfile: String? = null
    ) = notificationTransaction(notifications) {
        val unbound = unboundNotifications(sessionId, notifications.peek(sessionId)).filter {
            it.matchesProfile(activeProfile, originalProfile)
        }
        if (unbound.isNotEmpty()) notifications.discard(sessionId, unbound.map { it.seq })
    }

    suspend fun clearExplicitHold(sessionId: String): Boolean = recoveryDao.clearRecoveryHold(sessionId)

    suspend fun reserveStreamContinuation(
        runId: String, step: RecoveryStep, inputId: String, text: String,
        resultIds: Set<String>, limit: Int, outputTokens: Int, child: ChildStreamBinding? = null
    ): RecoveryStep? = recoveryDao.reserveStreamContinuation(
        runId, ownerFence, step, inputId, text, resultIds, limit, outputTokens, System.currentTimeMillis(), child
    )

    suspend fun isChildStreamCurrent(
        runId: String, child: ChildStreamBinding, resultIds: Set<String> = emptySet()
    ): Boolean = recoveryDao.isChildStreamCurrent(runId, ownerFence, child, resultIds)

    suspend fun incrementContinuationBudget(runId: String, outputTokens: Int, chars: Int): Boolean =
        recoveryDao.incrementRecoveryBudget(runId, ownerFence, outputTokens, chars, System.currentTimeMillis())

    private fun encodePayload(payload: RecoveryRequestPayload): String {
        require(payload.inputAttachments.all {
            !it.localPath.startsWith("data:", ignoreCase = true) &&
                !it.containerPath.startsWith("data:", ignoreCase = true)
        }) { "Recovery attachments must contain file paths" }
        val encoded = json.encodeToString(payload)
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES) { "Recovery request is too large" }
        return encoded
    }

    companion object {
        const val MAX_DRAFT_BYTES = 32_768
        const val DRAFT_MINIMUM_INTERVAL_MS = 500L
        const val MAX_PAYLOAD_BYTES = 512_000
        internal const val DRAFT_OMITTED_MARKER = "\n[… visible draft omitted …]\n"

        internal fun capDraftText(text: String): String {
            if (text.toByteArray(Charsets.UTF_8).size <= MAX_DRAFT_BYTES) return text
            val budget = MAX_DRAFT_BYTES - DRAFT_OMITTED_MARKER.toByteArray(Charsets.UTF_8).size
            val head = MessagePersistenceUseCase.capBytes(text, budget / 2)
            val tailBudget = budget - head.toByteArray(Charsets.UTF_8).size
            var start = text.length
            var used = 0
            while (start > head.length) {
                val point = Character.codePointBefore(text, start)
                val size = when {
                    point < 0x80 -> 1
                    point < 0x800 -> 2
                    point < 0x10000 -> 3
                    else -> 4
                }
                if (used + size > tailBudget) break
                used += size
                start -= Character.charCount(point)
            }
            return head + DRAFT_OMITTED_MARKER + text.substring(start)
        }
    }
}

private fun RecoveryRequestEntity.toModel() = RecoveryRequest(
    id, sessionId, generation, environment, inputMessageId, queueOrder, RecoveryStatus.valueOf(status), activeRunId,
    continuationCount, continuationOutputTokens, continuationChars, createdAt, updatedAt
)

private fun RecoveryRunEntity.toModel() = RecoveryRun(
    id, requestId, sessionId, generation, ownerFence, RecoveryStatus.valueOf(status), step, revision, committedStep,
    createdAt, updatedAt, endedAt, resumeSnapshot()
)

private fun RecoveryToolEntity.toModel() = RecoveryTool(
    runId, toolCallId, toolName, step, revision, RecoveryToolStatus.valueOf(status), assistantMessageId, resultMessageId, updatedAt
)

private fun RecoveryDraftEntity.toModel() = RecoveryDraft(runId, step, revision, text, updatedAt)
