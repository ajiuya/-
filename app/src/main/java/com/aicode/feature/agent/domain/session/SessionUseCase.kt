package com.aicode.feature.agent.domain.session

import androidx.room.withTransaction
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.root.RootCommandManager
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.dao.SubAgentInteractionDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentityResolver
import com.aicode.feature.agent.domain.model.GoalStatus
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.RecoveryOrigin
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.plugin.runtime.PluginApprovalCoordinator
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SessionUseCase @Inject constructor(
    private val chatSessionDao: ChatSessionDao,
    private val agentMessageDao: AgentMessageDao,
    private val subAgentInteractionDao: SubAgentInteractionDao,
    private val recoveryRepository: RecoveryRepository? = null,
    private val subAgentJournal: com.aicode.feature.agent.domain.subagent.SubAgentInteractionJournal? = null,
    private val notificationRecovery: com.aicode.feature.agent.domain.recovery.RecoveryNotificationCoordinator? = null,
    private val managementDatabase: AgentDatabase? = null,
    private val sessionGrants: SessionPermissionGrantRepository? = null,
    private val rootCommands: RootCommandManager? = null,
    private val shizukuCommands: ShizukuManager? = null,
    private val pluginApprovals: PluginApprovalCoordinator? = null
) {
    private val coldStartCleanupStarted = AtomicBoolean(false)
    private val coldStartCleanupComplete = CompletableDeferred<Unit>()

    companion object {
        private const val TAG = "SessionUseCase"
        private val recoverableStates = setOf("AWAITING_CONFIRMATION", "INTERRUPTED", "FAILED")
        const val TITLE_MAX = 20
        /** 工具占位行前缀：标记「执行中、结果未回」的孤儿，UI 与回放据此识别。 */
        const val PENDING_TOOL_MARKER = "[running]"
        /** 历史版本 emoji 前缀；冷启动收尾与回放仍需识别。 */
        const val LEGACY_PENDING_TOOL_MARKER = "\u23F3"
        /** 历史版本停止 emoji 前缀；UI 剥离结果文本时兼容。 */
        const val LEGACY_STOPPED_TOOL_MARKER = "\u23F9"
        const val INTERRUPTED_TOOL_TEXT = "执行被中断（应用已关闭）"
    }

    /** 冷启动收尾：上次进程被杀时若有工具正在执行，其占位行会永久显示「执行中」。 */
    suspend fun initColdStartCleanup() {
        if (!coldStartCleanupStarted.compareAndSet(false, true)) {
            coldStartCleanupComplete.await()
            return
        }
        try {
            recoveryRepository?.initialize()
            subAgentJournal?.recoverInterrupted()
            notificationRecovery?.prepareConfirmationRequests()
            val n = listOf(PENDING_TOOL_MARKER, LEGACY_PENDING_TOOL_MARKER).sumOf { marker ->
                agentMessageDao.markPendingToolsInterrupted(
                    toolRole = MessageRole.TOOL.name,
                    pendingPrefix = "$marker%",
                    interruptedContent = INTERRUPTED_TOOL_TEXT
                )
            }
            if (n > 0) FileLogger.i(TAG, "冷启动收尾 $n 条残留「执行中」工具行为已中断")
            coldStartCleanupComplete.complete(Unit)
        } catch (error: Throwable) {
            coldStartCleanupComplete.completeExceptionally(error)
            FileLogger.e(TAG, "回收残留执行中工具行失败", error)
            throw error
        }
    }

    fun newSessionEntity(
        workspacePath: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: String = ReasoningEffort.MEDIUM.name
    ): ChatSessionEntity {
        val now = System.currentTimeMillis()
        return ChatSessionEntity(
            id = UUID.randomUUID().toString(),
            title = "新会话",
            workspacePath = workspacePath,
            createdAt = now,
            updatedAt = now,
            providerId = providerId,
            model = model,
            reasoningEffort = reasoningEffort
        )
    }

    fun newSessionEntity(
        workspaceRef: WorkspaceRef,
        workspacePath: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: String = ReasoningEffort.MEDIUM.name,
        workflowId: String? = null,
        workflowState: String? = null
    ): ChatSessionEntity = newSessionEntity(workspacePath, providerId, model, reasoningEffort).copy(
        workflowId = workflowId,
        workflowState = workflowState,
        backendInstanceId = workspaceRef.backendInstanceId,
        workspaceId = workspaceRef.workspaceId
    )

    fun getSessionsOfWorkspace(ref: WorkspaceRef, rootsOnly: Boolean = true): Flow<List<ChatSessionEntity>> = when {
        ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL ->
            chatSessionDao.observeLocalChatCandidates(ref.workspaceId, rootsOnly).map { rows ->
                rows.filter { it.belongsToChatWorkspace(ref) }
            }
        rootsOnly -> chatSessionDao.getRootSessionsByWorkspaceRef(ref.backendInstanceId, ref.workspaceId)
        else -> chatSessionDao.getAllSessionsByWorkspaceRef(ref.backendInstanceId, ref.workspaceId)
    }

    suspend fun getSessionById(id: String, ref: WorkspaceRef): ChatSessionEntity? =
        if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) {
            chatSessionDao.getById(id)?.takeIf { it.belongsToChatWorkspace(ref) }
        } else chatSessionDao.getByIdAndWorkspaceRef(id, ref.backendInstanceId, ref.workspaceId)

    suspend fun updateWorkflow(
        id: String,
        workspaceRef: WorkspaceRef,
        expectedGeneration: Long,
        workflowId: String?,
        workflowState: String?
    ): Boolean = chatSessionDao.updateWorkflow(
        id, workspaceRef.backendInstanceId, workspaceRef.workspaceId, expectedGeneration, workflowId, workflowState
    ) == 1

    suspend fun updateWorkflowState(
        id: String,
        workspaceRef: WorkspaceRef,
        expectedGeneration: Long,
        workflowId: String,
        workflowState: String?
    ): Boolean = chatSessionDao.updateWorkflowState(
        id, workspaceRef.backendInstanceId, workspaceRef.workspaceId, expectedGeneration, workflowId, workflowState
    ) == 1

    fun deriveTitle(request: String): String {
        val clean = request.trim().replace(Regex("\\s+"), " ")
        return if (clean.length <= TITLE_MAX) clean.ifBlank { "新对话" }
        else clean.take(TITLE_MAX) + "…"
    }

    /** 删除会话及其全部子代理会话（消息 + 会话记录一并删除）。返回被删除的会话 id 列表。 */
    suspend fun deleteSession(id: String): List<String> {
        chatSessionDao.getById(id)?.workspaceRef?.let { return deleteSession(id, it) }
        val deleted = linkedSetOf(id)
        var descendants = listOf(id)
        while (descendants.isNotEmpty()) {
            descendants = descendants.flatMap { parentId ->
                recoveryRepository?.deleteSession(parentId, "session_deleted")
                chatSessionDao.getSubSessionsByParentOnce(parentId).map { it.id }
            }.filter { deleted.add(it) }
        }
        deleted.toList().asReversed().forEach { sessionId ->
            subAgentInteractionDao.deleteByParent(sessionId)
            agentMessageDao.deleteBySession(sessionId)
            chatSessionDao.delete(sessionId)
        }
        return deleted.toList()
    }

    /** 删除某工作区下的全部会话（含子代理会话）及其消息，返回删除的会话数。 */
    suspend fun deleteSessionsByWorkspace(workspacePath: String): Int {
        val sessions = chatSessionDao.getAllSessionsByWorkspaceOnce(workspacePath)
        if (sessions.isEmpty()) return 0
        sessions.forEach { session ->
            recoveryRepository?.deleteSession(session.id, "session_deleted")
        }
        sessions.forEach { session ->
            subAgentInteractionDao.deleteByParent(session.id)
            agentMessageDao.deleteBySession(session.id)
        }
        chatSessionDao.deleteByWorkspace(workspacePath)
        return sessions.size
    }

    suspend fun deleteSession(id: String, ref: WorkspaceRef): List<String> {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, setOf(id))
        return database.withTransaction {
            val sessions = chatSessionDao.getAllSessionsByWorkspaceRefOnce(ref.backendInstanceId, ref.workspaceId)
                .filter { it.belongsToChatWorkspace(ref) }
            if (sessions.none { it.id == id }) return@withTransaction emptyList()
            val children = sessions.groupBy { it.parentId }
            val deleted = linkedSetOf<String>()
            fun visit(sessionId: String) {
                if (!deleted.add(sessionId)) throw SessionManagementException(SessionManagementFailure.CHANGED, setOf(id))
                children[sessionId].orEmpty().forEach { visit(it.id) }
            }
            visit(id)
            assertSubtreeWorkspaceIdentity(deleted, ref)
            deleted.forEach { recoveryRepository?.deleteSession(it, "session_deleted") }
            deleted.toList().asReversed().forEach { sessionId ->
                subAgentInteractionDao.deleteByParent(sessionId)
                agentMessageDao.deleteBySession(sessionId)
                if (chatSessionDao.deleteByIdAndWorkspaceRef(sessionId, ref.backendInstanceId, ref.workspaceId) != 1) {
                    throw SessionManagementException(SessionManagementFailure.CHANGED, deleted)
                }
            }
            deleted.toList()
        }
    }

    suspend fun deleteSessionsByWorkspace(ref: WorkspaceRef): Int {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE)
        return database.withTransaction {
            val sessions = if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) {
                chatSessionDao.localChatCandidates(ref.workspaceId, rootsOnly = false).filter { it.belongsToChatWorkspace(ref) }
            } else chatSessionDao.getAllSessionsByWorkspaceRefOnce(ref.backendInstanceId, ref.workspaceId)
            for ((owner, rows) in sessions.groupBy { requireNotNull(it.workspaceRef) }) {
                assertSubtreeWorkspaceIdentity(rows.mapTo(linkedSetOf()) { it.id }, owner)
            }
            sessions.forEach { recoveryRepository?.deleteSession(it.id, "session_deleted") }
            sessions.forEach {
                subAgentInteractionDao.deleteByParent(it.id)
                agentMessageDao.deleteBySession(it.id)
                chatSessionDao.delete(it.id)
            }
            sessions.size
        }
    }

    private suspend fun assertSubtreeWorkspaceIdentity(ids: Set<String>, ref: WorkspaceRef) {
        for (id in ids) {
            if (chatSessionDao.getSubSessionsByParentOnce(id).any {
                it.id !in ids || it.backendInstanceId != ref.backendInstanceId || it.workspaceId != ref.workspaceId
            }) throw SessionManagementException(SessionManagementFailure.CHANGED, ids)
        }
    }

    suspend fun associateLegacySessions(
        rootIds: Set<String>,
        originalPath: String,
        expectedGenerations: Map<String, Long>,
        targetRef: WorkspaceRef
    ): List<String> {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, rootIds)
        return database.withTransaction {
            val snapshot = managementSnapshot(rootIds)
            if (snapshot.ids != expectedGenerations.keys || snapshot.sessions.any {
                it.workspacePath != originalPath || it.backendInstanceId != null || it.workspaceId != null ||
                    it.executionGeneration != expectedGenerations[it.id] || it.executionGeneration == Long.MAX_VALUE
            }) throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
            bindLegacySessions(snapshot, targetRef)
        }
    }

    internal suspend fun associateLegacySessionsForManagement(
        snapshot: SessionManagementSnapshot,
        targetRef: WorkspaceRef,
        capture: ProjectMemoryCapture?,
        validate: () -> Unit
    ): List<String> {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, snapshot.ids)
        return database.withTransaction {
            validate()
            capture?.assertCurrent()
            if (snapshot.rootIds.size != 1 || managementSnapshot(snapshot.rootIds) != snapshot || snapshot.sessions.any {
                it.backendInstanceId != null || it.workspaceId != null || it.executionGeneration !in 0L until Long.MAX_VALUE
            }) throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
            val environment = capture?.verifiedEnvironment(snapshot.sessions.first().workspacePath, targetRef)
            for (session in snapshot.sessions) {
                if (session.autoDispatchBlockedReason != null ||
                    chatSessionDao.hasLegacyAssociationConflict(session.id, session.executionGeneration)
                ) throw SessionManagementException(SessionManagementFailure.BUSY, snapshot.ids)
                for (request in chatSessionDao.legacyPendingRequests(session.id, session.executionGeneration)) {
                    if (request.status !in recoverableStates || request.environment != environment ||
                        request.id.isBlank() || request.inputMessageId.isBlank()
                    ) throw SessionManagementException(SessionManagementFailure.BUSY, snapshot.ids)
                    advanceLegacyRequest(database, snapshot, session, request)
                }
            }
            val associated = bindLegacySessions(snapshot, targetRef)
            capture?.assertCurrent()
            validate()
            currentCoroutineContext().ensureActive()
            associated
        }
    }

    private fun ProjectMemoryCapture.verifiedEnvironment(path: String, target: WorkspaceRef): String? {
        val normalized = try {
            ProjectMemoryIdentityResolver.normalize(identity)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (normalized != identity || identity.projectRoot != path) return null
        val ref = when (identity.mode) {
            "local_proot" -> WorkspaceRef.nativeLocal(identity.profileId, path)
            "remote_ssh" -> {
                if (channelGeneration.isNullOrBlank()) return null
                WorkspaceRef.nativeSsh(identity.host, identity.port, identity.username, path)
            }
            "plugin" -> WorkspaceRef(identity.backendInstanceId ?: return null, identity.workspaceId ?: return null)
            else -> return null
        }
        return if (ref == target) Json.encodeToString(identity) else null
    }

    private suspend fun advanceLegacyRequest(
        database: AgentDatabase,
        snapshot: SessionManagementSnapshot,
        session: ChatSessionEntity,
        request: RecoveryRequestEntity
    ) {
        fun reject(): Nothing = throw SessionManagementException(SessionManagementFailure.BUSY, snapshot.ids)
        val recovery = database.agentRecoveryDao()
        val payload = try {
            Json.decodeFromString<RecoveryRequestPayload>(request.payloadJson)
        } catch (_: IllegalArgumentException) {
            reject()
        }
        if (payload.projectRoot != session.workspacePath ||
            (payload.origin == RecoveryOrigin.NOTIFICATION) != payload.notificationSeqs.isNotEmpty() ||
            (payload.origin == RecoveryOrigin.CARD) != (payload.subAgentInstructionId != null)
        ) reject()
        payload.subAgentInstructionId?.let { id ->
            val parent = snapshot.sessions.singleOrNull { it.id == session.parentId } ?: reject()
            val instruction = subAgentInteractionDao.getById(id) ?: reject()
            if (instruction.parentSessionId != parent.id || instruction.subSessionId != session.id ||
                instruction.parentGeneration != parent.executionGeneration || instruction.generation != session.executionGeneration ||
                instruction.origin != "USER" || instruction.kind != "MESSAGE_FROM_PARENT" || instruction.content != payload.request
            ) reject()
            if (chatSessionDao.advanceLegacyInstruction(id, session.id, parent.id,
                    session.executionGeneration, parent.executionGeneration) != 1) reject()
        }
        val input = recovery.messageRow(request.inputMessageId)
        if (input != null && (input.sessionId != session.id || input.role != MessageRole.USER.name || request.activeRunId == null)) reject()
        val runs = recovery.runsForRequest(request.id)
        if (request.activeRunId == null) {
            if (runs.isNotEmpty()) reject()
        } else if (runs.none { it.id == request.activeRunId && it.status == request.status }) reject()
        val next = request.generation + 1
        for (seq in payload.notificationSeqs) {
            val row = chatSessionDao.legacyRecoveryNotification(session.id, request.generation, seq) ?: reject()
            val item = try {
                Json.decodeFromString<PendingNotification>(row.payloadJson)
            } catch (_: IllegalArgumentException) {
                reject()
            }
            val prefix = "${session.id.length}:${session.id}:"
            if (seq <= 0 || item.seq != 0L || item.eventId.isBlank() || item.sourceId.isBlank() ||
                row.eventKey != "$prefix${request.generation}:${item.eventId}" ||
                (row.deliveredAt != null) != (input != null)
            ) reject()
            val knownSource = when (item.kind) {
                AgentNotificationKind.SUBAGENT -> snapshot.sessions.any { it.id == item.sourceId && it.parentId == session.id }
                AgentNotificationKind.AGENT_MESSAGE -> !item.message.isNullOrBlank() &&
                    if (item.fromParent) item.sourceId == session.parentId
                    else snapshot.sessions.any { it.id == item.sourceId && it.parentId == session.id }
                AgentNotificationKind.USER_MESSAGE -> item.sourceId == item.eventId && !item.message.isNullOrBlank()
                AgentNotificationKind.BACKGROUND_TASK -> true
            }
            if (!knownSource) reject()
            if (chatSessionDao.advanceLegacyRecoveryNotification(
                    session.id, request.generation, seq, row.eventKey, "$prefix$next:${item.eventId}"
                ) != 1) reject()
        }
        if (chatSessionDao.advanceLegacyRecoveryRuns(session.id, request.generation, request.id) != runs.size ||
            chatSessionDao.advanceLegacyRecoveryRequest(session.id, request.generation, request.id, request.environment) != 1
        ) reject()
    }

    private suspend fun bindLegacySessions(snapshot: SessionManagementSnapshot, targetRef: WorkspaceRef): List<String> {
        assertManagementSnapshot(snapshot)
        for (session in snapshot.sessions) {
            if (chatSessionDao.associateLegacySession(
                session.id, session.workspacePath, session.executionGeneration, targetRef.backendInstanceId, targetRef.workspaceId
            ) != 1) throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
        }
        currentCoroutineContext().ensureActive()
        return snapshot.sessions.map { it.id }
    }

    fun getAllSessionsFlow(): Flow<List<ChatSessionEntity>> = chatSessionDao.getAllSessionsFlow()

    internal suspend fun managementSnapshot(ids: Set<String>): SessionManagementSnapshot {
        if (ids.isEmpty() || ids.any { it.isBlank() }) throw SessionManagementException(SessionManagementFailure.INVALID_SELECTION, ids)
        val all = chatSessionDao.getAllOnce().associateBy { it.id }
        val roots = ids.sorted().map { id ->
            val root = all[id] ?: throw SessionManagementException(SessionManagementFailure.SESSION_NOT_FOUND, ids)
            if (root.parentId != null) throw SessionManagementException(SessionManagementFailure.ROOT_REQUIRED, ids)
            root
        }
        val children = all.values.groupBy { it.parentId }
        val selected = linkedMapOf<String, ChatSessionEntity>()
        fun visit(session: ChatSessionEntity, root: ChatSessionEntity) {
            if (session.workspacePath != root.workspacePath || session.backendInstanceId != root.backendInstanceId ||
                session.workspaceId != root.workspaceId || selected.put(session.id, session) != null
            ) throw SessionManagementException(SessionManagementFailure.CHANGED, ids)
            children[session.id].orEmpty().sortedBy { it.id }.forEach { visit(it, root) }
        }
        roots.forEach { visit(it, it) }
        return SessionManagementSnapshot(ids.toSet(), selected.values.toList())
    }

    private suspend fun assertManagementSnapshot(expected: SessionManagementSnapshot, pendingMove: Boolean = false) {
        val current = managementSnapshot(expected.rootIds)
        if (current.sessions != expected.sessions) throw SessionManagementException(SessionManagementFailure.CHANGED, expected.ids)
        for (session in current.sessions) {
            val requiredHold = if (pendingMove) WORKSPACE_MOVE_PENDING else null
            if (session.autoDispatchBlockedReason != requiredHold ||
                chatSessionDao.countManagementPendingRequests(session.id) != 0 ||
                chatSessionDao.countManagementRunningRuns(session.id) != 0 ||
                chatSessionDao.countManagementPendingNotifications(session.id) != 0) {
                throw SessionManagementException(SessionManagementFailure.BUSY, expected.ids)
            }
        }
    }

    internal suspend fun checkManagementReady(snapshot: SessionManagementSnapshot, pendingMove: Boolean = false) {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, snapshot.ids)
        database.withTransaction { assertManagementSnapshot(snapshot, pendingMove) }
    }

    internal suspend fun moveForManagement(
        snapshot: SessionManagementSnapshot,
        targetPath: String,
        validate: () -> Unit
    ) = moveForManagement(snapshot, targetPath, null, null, validate)

    internal suspend fun moveForManagement(
        snapshot: SessionManagementSnapshot,
        targetPath: String,
        sourceRef: WorkspaceRef?,
        targetRef: WorkspaceRef?,
        validate: () -> Unit
    ) {
        if (sourceRef != null && targetRef == null) {
            throw SessionManagementException(SessionManagementFailure.INVALID_TARGET, snapshot.ids)
        }
        if (snapshot.sessions.any { it.backendInstanceId != sourceRef?.backendInstanceId || it.workspaceId != sourceRef?.workspaceId }) {
            throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
        }
        moveSnapshotForManagement(snapshot, targetPath, targetRef, validate)
    }

    internal suspend fun moveForManagement(
        snapshot: SessionManagementSnapshot,
        targetPath: String,
        targetRef: WorkspaceRef,
        validate: () -> Unit
    ) = moveSnapshotForManagement(snapshot, targetPath, targetRef, validate)

    private suspend fun moveSnapshotForManagement(
        snapshot: SessionManagementSnapshot,
        targetPath: String,
        targetRef: WorkspaceRef?,
        validate: () -> Unit
    ) {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, snapshot.ids)
        database.withTransaction {
            validate()
            assertManagementSnapshot(snapshot)
            for (session in snapshot.sessions) {
                if (session.executionGeneration == Long.MAX_VALUE || session.hasInvalidWorkspaceIdentity) {
                    throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
                }
                val changed = if (targetRef == null) {
                    chatSessionDao.moveForManagement(session.id, session.workspacePath, session.executionGeneration, targetPath)
                } else {
                    chatSessionDao.moveForManagementWithRef(
                        session.id, session.workspacePath, session.executionGeneration, targetPath,
                        session.backendInstanceId, session.workspaceId, targetRef.backendInstanceId, targetRef.workspaceId
                    )
                }
                if (changed != 1) throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
                database.checkpointDao().deleteFileSnapshotsForSession(session.id)
                database.checkpointDao().deleteCheckpointsForSession(session.id)
            }
            validate()
            currentCoroutineContext().ensureActive()
        }
    }

    internal suspend fun finishMoveForManagement(snapshot: SessionManagementSnapshot) {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, snapshot.ids)
        database.withTransaction {
            assertManagementSnapshot(snapshot, pendingMove = true)
            for (session in snapshot.sessions) {
                val ref = session.workspaceRef
                val changed = if (session.backendInstanceId == null && session.workspaceId == null) {
                    chatSessionDao.finishManagementMove(session.id, session.workspacePath, session.executionGeneration)
                } else if (ref != null) {
                    chatSessionDao.finishManagementMoveWithRef(
                        session.id, session.workspacePath, session.executionGeneration, ref.backendInstanceId, ref.workspaceId
                    )
                } else 0
                if (changed != 1) throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
            }
            currentCoroutineContext().ensureActive()
        }
    }

    internal suspend fun deleteForManagement(snapshot: SessionManagementSnapshot, validate: () -> Unit) {
        val database = managementDatabase ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, snapshot.ids)
        database.withTransaction {
            validate()
            assertManagementSnapshot(snapshot)
            for (session in snapshot.sessions.asReversed()) {
                database.agentRecoveryDao().deleteRecoverySession(session.id, "session_deleted")
                database.checkpointDao().deleteFileSnapshotsForSession(session.id)
                database.checkpointDao().deleteCheckpointsForSession(session.id)
                database.todoItemDao().deleteBySession(session.id)
                chatSessionDao.deleteManagementNotifications(session.id)
                chatSessionDao.deleteManagementCallRecords(session.id)
                chatSessionDao.deleteManagementInteractions(session.id)
                agentMessageDao.deleteBySession(session.id)
                chatSessionDao.delete(session.id)
            }
            validate()
            currentCoroutineContext().ensureActive()
        }
    }

    internal suspend fun revokeManagementPermissions(ids: Set<String>) {
        val grants = sessionGrants ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, ids)
        val root = rootCommands ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, ids)
        val shizuku = shizukuCommands ?: throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, ids)
        pluginApprovals?.revokeSessions(ids)
        for (id in ids) {
            grants.revokeSession(id)
            root.revokeSessionPermits(id)
            shizuku.revokeSessionPermits(id)
        }
    }

    suspend fun getFirstSessionOfWorkspace(workspacePath: String): ChatSessionEntity? {
        return chatSessionDao.getRootSessionsByWorkspaceOnce(workspacePath).firstOrNull()
    }

    /** 工作区里最近更新的根会话（忽略置顶），供启动时进入最近会话。 */
    suspend fun getMostRecentSessionOfWorkspace(workspacePath: String): ChatSessionEntity? {
        return chatSessionDao.getLatestRootSessionByWorkspace(workspacePath)
    }

    /** 工作区下可复用的空会话（从未发送过消息的根会话，取最近更新的一个），供「新建会话」直接切过去。 */
    suspend fun getEmptySessionOfWorkspace(workspacePath: String): ChatSessionEntity? {
        return chatSessionDao.getEmptyRootSessionByWorkspace(workspacePath)
    }

    private suspend fun localRoots(ref: WorkspaceRef): List<ChatSessionEntity> =
        chatSessionDao.localChatCandidates(ref.workspaceId, rootsOnly = true).filter { it.belongsToChatWorkspace(ref) }

    suspend fun getFirstSessionOfWorkspace(ref: WorkspaceRef): ChatSessionEntity? =
        if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) localRoots(ref).firstOrNull()
        else chatSessionDao.getRootSessionsByWorkspaceRefOnce(ref.backendInstanceId, ref.workspaceId).firstOrNull()

    suspend fun getMostRecentSessionOfWorkspace(ref: WorkspaceRef): ChatSessionEntity? =
        if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) localRoots(ref).maxByOrNull { it.updatedAt }
        else chatSessionDao.getLatestRootSessionByWorkspaceRef(ref.backendInstanceId, ref.workspaceId)

    suspend fun getEmptySessionOfWorkspace(ref: WorkspaceRef): ChatSessionEntity? =
        if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) {
            chatSessionDao.emptyLocalChatCandidates(ref.workspaceId).firstOrNull { it.belongsToChatWorkspace(ref) }
        } else chatSessionDao.getEmptyRootSessionByWorkspaceRef(ref.backendInstanceId, ref.workspaceId)

    suspend fun recycleEmptySessions(ref: WorkspaceRef, keepId: String? = null): Int {
        var count = 0
        val roots = if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) {
            chatSessionDao.emptyLocalChatCandidates(ref.workspaceId).filter { it.belongsToChatWorkspace(ref) }
        } else chatSessionDao.getRootSessionsByWorkspaceRefOnce(ref.backendInstanceId, ref.workspaceId)
        roots.forEach { session ->
            if (session.id != keepId && isSessionEmpty(session.id)) {
                deleteSession(session.id, requireNotNull(session.workspaceRef))
                count++
            }
        }
        return count
    }

    /** 回收工作区下多余的空会话（从未发送过消息），保留 [keepId]；保证列表最多一个空会话。 */
    suspend fun recycleEmptySessions(workspacePath: String, keepId: String? = null): Int {
        var count = 0
        chatSessionDao.getRootSessionsByWorkspaceOnce(workspacePath).forEach { session ->
            if (session.id != keepId && isSessionEmpty(session.id)) {
                deleteSession(session.id)
                count++
            }
        }
        return count
    }

    /**
     * 创建子代理会话，继承父会话的 provider/model/reasoningEffort/workspacePath。
     * @param title 子会话标题（由 task 描述派生）
     * @param parentId 父会话 id
     * @param subagentType 子代理类型 id（自定义 agent 名，或默认通用子代理标识）
     * @param providerId 覆盖 provider；null 表示继承父会话
     * @param model 覆盖模型；null 表示继承父会话
     * @param reasoningEffort 覆盖思考强度；null 表示继承父会话
     */
    fun newSubSessionEntity(
        title: String,
        parentId: String,
        parent: ChatSessionEntity,
        subagentType: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: String? = null
    ): ChatSessionEntity {
        val now = System.currentTimeMillis()
        return ChatSessionEntity(
            id = UUID.randomUUID().toString(),
            title = title,
            workspacePath = parent.workspacePath,
            createdAt = now,
            updatedAt = now,
            providerId = providerId ?: parent.providerId,
            model = model ?: parent.model,
            reasoningEffort = reasoningEffort ?: parent.reasoningEffort,
            parentId = parentId,
            subagentType = subagentType,
            workflowId = parent.workflowId,
            workflowState = parent.workflowState,
            backendInstanceId = parent.backendInstanceId,
            workspaceId = parent.workspaceId
        )
    }

    suspend fun upsertSession(entity: ChatSessionEntity) {
        chatSessionDao.upsert(entity)
    }

    suspend fun updateTitle(sessionId: String, title: String) {
        chatSessionDao.updateTitle(sessionId, title)
    }

    suspend fun updatePinned(sessionId: String, pinned: Boolean) {
        chatSessionDao.updatePinned(sessionId, pinned)
    }

    suspend fun touch(sessionId: String, timestamp: Long) {
        chatSessionDao.touch(sessionId, timestamp)
    }

    suspend fun getSessionById(id: String): ChatSessionEntity? {
        return chatSessionDao.getById(id)
    }

    suspend fun updateProviderModel(sessionId: String, providerId: String?, model: String?) {
        chatSessionDao.updateProviderModel(sessionId, providerId, model)
    }

    suspend fun updateProviderModelWithDirectChildren(sessionId: String, providerId: String?, model: String?): List<String> {
        return chatSessionDao.updateProviderModelWithDirectChildren(sessionId, providerId, model)
    }

    suspend fun updateReasoningEffort(sessionId: String, effort: String) {
        chatSessionDao.updateReasoningEffort(sessionId, effort)
    }

    /**
     * 设定/覆盖会话 goal：重置轮次计数，并记录当前累计 token 作为消耗基线，状态置 ACTIVE。
     * [goal] 为 null/空白则清除目标。
     */
    suspend fun setGoal(sessionId: String, goal: String?, startInputTokens: Int, startOutputTokens: Int) {
        val trimmed = goal?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed == null) {
            chatSessionDao.updateGoal(sessionId, null, null, 0, 0)
        } else {
            chatSessionDao.updateGoal(sessionId, trimmed, GoalStatus.ACTIVE.name, startInputTokens, startOutputTokens)
        }
    }

    suspend fun updateGoalStatus(sessionId: String, status: GoalStatus?) {
        chatSessionDao.updateGoalStatus(sessionId, status?.name)
    }

    suspend fun incrementGoalTurn(sessionId: String) {
        chatSessionDao.incrementGoalTurn(sessionId)
    }

    suspend fun isSessionEmpty(sessionId: String): Boolean {
        return !agentMessageDao.hasMessages(sessionId) &&
            !chatSessionDao.hasPendingRecovery(sessionId) &&
            chatSessionDao.getRecoveryGate(sessionId)?.autoDispatchBlockedReason == null &&
            !chatSessionDao.hasNonEmptyDescendant(sessionId)
    }
}
