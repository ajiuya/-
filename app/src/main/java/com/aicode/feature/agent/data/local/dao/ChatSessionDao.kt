package com.aicode.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.aicode.feature.agent.data.local.entity.AgentNotificationEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import kotlinx.coroutines.flow.Flow

private const val NON_EMPTY_ANCESTORS = """
    WITH RECURSIVE non_empty_ancestors(id) AS (
        SELECT s.parentId FROM chat_sessions s WHERE s.parentId IS NOT NULL AND (
            s.autoDispatchBlockedReason IS NOT NULL OR EXISTS (SELECT 1 FROM agent_messages WHERE sessionId = s.id)
            OR EXISTS (SELECT 1 FROM chat_sessions p WHERE p.id = s.parentId AND (p.workspacePath != s.workspacePath
                OR p.backendInstanceId IS NOT s.backendInstanceId OR p.workspaceId IS NOT s.workspaceId))
            OR EXISTS (SELECT 1 FROM agent_recovery_requests q WHERE q.sessionId = s.id AND q.generation = s.executionGeneration
                AND q.status NOT IN ('COMPLETED', 'ABANDONED'))
        )
        UNION
        SELECT s.parentId FROM chat_sessions s JOIN non_empty_ancestors a ON s.id = a.id WHERE s.parentId IS NOT NULL
    )
"""

private const val LOCAL_CHAT_ROWS = """
    SELECT * FROM chat_sessions WHERE workspacePath = :path AND workspaceId = :path AND backendInstanceId IS NOT NULL
"""

private const val EMPTY_ROOT = """
    AND parentId IS NULL AND autoDispatchBlockedReason IS NULL AND id NOT IN (SELECT id FROM non_empty_ancestors)
    AND NOT EXISTS (SELECT 1 FROM agent_messages WHERE sessionId = chat_sessions.id)
    AND NOT EXISTS (SELECT 1 FROM agent_recovery_requests q WHERE q.sessionId = chat_sessions.id
        AND q.generation = chat_sessions.executionGeneration AND q.status NOT IN ('COMPLETED', 'ABANDONED'))
    ORDER BY isPinned DESC, updatedAt DESC, id ASC
"""

@Dao
interface ChatSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: ChatSessionEntity)

    @Query("SELECT * FROM chat_sessions WHERE workspacePath = :workspacePath AND backendInstanceId IS NULL AND workspaceId IS NULL ORDER BY isPinned DESC, updatedAt DESC")
    fun getAllSessionsByWorkspace(workspacePath: String): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions WHERE workspacePath = :workspacePath AND backendInstanceId IS NULL AND workspaceId IS NULL AND parentId IS NULL ORDER BY isPinned DESC, updatedAt DESC")
    fun getRootSessionsByWorkspace(workspacePath: String): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions WHERE workspacePath = :workspacePath AND backendInstanceId IS NULL AND workspaceId IS NULL ORDER BY isPinned DESC, updatedAt DESC")
    suspend fun getAllSessionsByWorkspaceOnce(workspacePath: String): List<ChatSessionEntity>

    @Query("SELECT * FROM chat_sessions WHERE workspacePath = :workspacePath AND backendInstanceId IS NULL AND workspaceId IS NULL AND parentId IS NULL ORDER BY isPinned DESC, updatedAt DESC")
    suspend fun getRootSessionsByWorkspaceOnce(workspacePath: String): List<ChatSessionEntity>

    @Query(NON_EMPTY_ANCESTORS + """
        SELECT * FROM chat_sessions WHERE workspacePath = :workspacePath AND backendInstanceId IS NULL AND workspaceId IS NULL
    """ + EMPTY_ROOT + " LIMIT 1")
    suspend fun getEmptyRootSessionByWorkspace(workspacePath: String): ChatSessionEntity?

    /** 最近更新的根会话（忽略置顶，仅按 updatedAt 降序），供启动时「打开最近会话」。 */
    @Query("SELECT * FROM chat_sessions WHERE workspacePath = :workspacePath AND backendInstanceId IS NULL AND workspaceId IS NULL AND parentId IS NULL ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatestRootSessionByWorkspace(workspacePath: String): ChatSessionEntity?

    @Query("SELECT * FROM chat_sessions WHERE backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId ORDER BY isPinned DESC, updatedAt DESC")
    fun getAllSessionsByWorkspaceRef(backendInstanceId: String, workspaceId: String): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions WHERE backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId AND parentId IS NULL ORDER BY isPinned DESC, updatedAt DESC")
    fun getRootSessionsByWorkspaceRef(backendInstanceId: String, workspaceId: String): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions WHERE backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId ORDER BY isPinned DESC, updatedAt DESC")
    suspend fun getAllSessionsByWorkspaceRefOnce(backendInstanceId: String, workspaceId: String): List<ChatSessionEntity>

    @Query("SELECT * FROM chat_sessions WHERE backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId AND parentId IS NULL ORDER BY isPinned DESC, updatedAt DESC")
    suspend fun getRootSessionsByWorkspaceRefOnce(backendInstanceId: String, workspaceId: String): List<ChatSessionEntity>

    @Query(LOCAL_CHAT_ROWS + " AND (:rootsOnly = 0 OR parentId IS NULL) ORDER BY isPinned DESC, updatedAt DESC, id ASC")
    fun observeLocalChatCandidates(path: String, rootsOnly: Boolean): Flow<List<ChatSessionEntity>>

    @Query(LOCAL_CHAT_ROWS + " AND (:rootsOnly = 0 OR parentId IS NULL) ORDER BY isPinned DESC, updatedAt DESC, id ASC")
    suspend fun localChatCandidates(path: String, rootsOnly: Boolean): List<ChatSessionEntity>

    @Query(NON_EMPTY_ANCESTORS + LOCAL_CHAT_ROWS + EMPTY_ROOT)
    suspend fun emptyLocalChatCandidates(path: String): List<ChatSessionEntity>

    @Query(NON_EMPTY_ANCESTORS + """
        SELECT * FROM chat_sessions WHERE backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId
    """ + EMPTY_ROOT + " LIMIT 1")
    suspend fun getEmptyRootSessionByWorkspaceRef(backendInstanceId: String, workspaceId: String): ChatSessionEntity?

    @Query("SELECT * FROM chat_sessions WHERE backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId AND parentId IS NULL ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatestRootSessionByWorkspaceRef(backendInstanceId: String, workspaceId: String): ChatSessionEntity?

    @Query("SELECT * FROM chat_sessions WHERE id = :id AND backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId")
    suspend fun getByIdAndWorkspaceRef(id: String, backendInstanceId: String, workspaceId: String): ChatSessionEntity?

    @Query("DELETE FROM chat_sessions WHERE backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId")
    suspend fun deleteByWorkspaceRef(backendInstanceId: String, workspaceId: String)

    @Query("DELETE FROM chat_sessions WHERE id = :id AND backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId")
    suspend fun deleteByIdAndWorkspaceRef(id: String, backendInstanceId: String, workspaceId: String): Int

    @Query("""
        UPDATE chat_sessions SET workflowId = :workflowId, workflowState = :workflowState
        WHERE id = :id AND backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId
          AND executionGeneration = :generation AND autoDispatchBlockedReason IS NULL
    """)
    suspend fun updateWorkflow(id: String, backendInstanceId: String, workspaceId: String, generation: Long, workflowId: String?, workflowState: String?): Int

    @Query("""
        UPDATE chat_sessions SET workflowState = :workflowState
        WHERE id = :id AND backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId
          AND executionGeneration = :generation AND workflowId = :workflowId AND autoDispatchBlockedReason IS NULL
    """)
    suspend fun updateWorkflowState(id: String, backendInstanceId: String, workspaceId: String, generation: Long, workflowId: String, workflowState: String?): Int

    @Query("""
        UPDATE chat_sessions SET backendInstanceId = :backendInstanceId, workspaceId = :workspaceId,
            executionGeneration = executionGeneration + 1
        WHERE id = :id AND workspacePath = :originalPath AND executionGeneration = :generation
          AND executionGeneration < 9223372036854775807 AND autoDispatchBlockedReason IS NULL
          AND backendInstanceId IS NULL AND workspaceId IS NULL
          AND NOT EXISTS (SELECT 1 FROM agent_recovery_requests q WHERE q.sessionId = chat_sessions.id
              AND q.generation = chat_sessions.executionGeneration AND q.status NOT IN ('COMPLETED', 'ABANDONED'))
          AND NOT EXISTS (SELECT 1 FROM agent_recovery_runs r WHERE r.sessionId = chat_sessions.id
              AND r.generation = chat_sessions.executionGeneration AND r.status = 'RUNNING')
          AND NOT EXISTS (SELECT 1 FROM agent_notification_outbox n WHERE n.sessionId = chat_sessions.id
              AND n.generation = chat_sessions.executionGeneration AND n.deliveredAt IS NULL AND n.retiredAt IS NULL)
    """)
    suspend fun associateLegacySession(id: String, originalPath: String, generation: Long, backendInstanceId: String, workspaceId: String): Int

    @Query("""
        SELECT EXISTS(SELECT 1 FROM agent_recovery_requests WHERE sessionId = :id
                AND (generation > :generation OR (generation != :generation AND status NOT IN ('COMPLETED', 'ABANDONED'))))
            OR EXISTS(SELECT 1 FROM agent_recovery_runs WHERE sessionId = :id
                AND (generation > :generation OR status = 'RUNNING'))
            OR EXISTS(SELECT 1 FROM agent_notification_outbox WHERE sessionId = :id
                AND (generation > :generation OR (generation != :generation AND deliveredAt IS NULL AND retiredAt IS NULL)))
    """)
    suspend fun hasLegacyAssociationConflict(id: String, generation: Long): Boolean

    @Query("SELECT * FROM agent_recovery_requests WHERE sessionId = :id AND generation = :generation AND status NOT IN ('COMPLETED', 'ABANDONED')")
    suspend fun legacyPendingRequests(id: String, generation: Long): List<RecoveryRequestEntity>

    @Query("""
        UPDATE agent_recovery_runs SET generation = generation + 1
        WHERE sessionId = :id AND generation = :generation AND requestId = :requestId
          AND status IN ('AWAITING_CONFIRMATION', 'INTERRUPTED', 'FAILED') AND endedAt IS NOT NULL
    """)
    suspend fun advanceLegacyRecoveryRuns(id: String, generation: Long, requestId: String): Int

    @Query("""
        UPDATE agent_recovery_requests SET generation = generation + 1
        WHERE sessionId = :id AND generation = :generation AND id = :requestId AND environment = :environment
          AND status IN ('AWAITING_CONFIRMATION', 'INTERRUPTED', 'FAILED')
    """)
    suspend fun advanceLegacyRecoveryRequest(id: String, generation: Long, requestId: String, environment: String): Int

    @Query("""
        UPDATE subagent_interactions SET generation = generation + 1, parentGeneration = parentGeneration + 1
        WHERE id = :id AND subSessionId = :child AND parentSessionId = :parent AND generation = :childGeneration
          AND parentGeneration = :parentGeneration AND kind = 'MESSAGE_FROM_PARENT' AND origin = 'USER'
          AND NOT EXISTS (SELECT 1 FROM subagent_interactions
              WHERE parentSessionId = :parent AND subSessionId = :child AND instructionId = :id AND kind = 'INSTRUCTION_CANCELLED')
    """)
    suspend fun advanceLegacyInstruction(id: String, child: String, parent: String, childGeneration: Long, parentGeneration: Long): Int

    @Query("""
        SELECT * FROM agent_notification_outbox
        WHERE seq = :seq AND sessionId = :id AND generation = :generation AND retiredAt IS NULL
          AND length(CAST(eventKey AS BLOB)) <= 16384 AND length(CAST(payloadJson AS BLOB)) <= 786432
          AND (requiresConfirmation = 1 OR deliveredAt IS NOT NULL)
    """)
    suspend fun legacyRecoveryNotification(id: String, generation: Long, seq: Long): AgentNotificationEntity?

    @Query("""
        UPDATE agent_notification_outbox SET generation = generation + 1, eventKey = :nextKey
        WHERE seq = :seq AND sessionId = :id AND generation = :generation AND eventKey = :oldKey
          AND retiredAt IS NULL AND (requiresConfirmation = 1 OR deliveredAt IS NOT NULL)
    """)
    suspend fun advanceLegacyRecoveryNotification(id: String, generation: Long, seq: Long, oldKey: String, nextKey: String): Int

    /** 指定父会话的全部子会话（子代理），按最近更新降序。 */
    @Query("SELECT * FROM chat_sessions WHERE parentId = :parentId ORDER BY updatedAt DESC")
    fun getSubSessionsByParent(parentId: String): Flow<List<ChatSessionEntity>>

    /** 指定父会话的全部子会话（子代理），一次性查询。 */
    @Query("SELECT * FROM chat_sessions WHERE parentId = :parentId ORDER BY updatedAt DESC")
    suspend fun getSubSessionsByParentOnce(parentId: String): List<ChatSessionEntity>

    @Query("SELECT * FROM chat_sessions ORDER BY isPinned DESC, updatedAt DESC, id ASC")
    fun getAllSessionsFlow(): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions")
    suspend fun getAllOnce(): List<ChatSessionEntity>

    @Query("""
        SELECT COUNT(*) FROM agent_recovery_requests q JOIN chat_sessions s ON s.id = q.sessionId
        WHERE s.id = :id AND q.generation = s.executionGeneration AND q.status NOT IN ('COMPLETED', 'ABANDONED')
    """)
    suspend fun countManagementPendingRequests(id: String): Int

    @Query("""
        SELECT COUNT(*) FROM agent_recovery_runs r JOIN chat_sessions s ON s.id = r.sessionId
        WHERE s.id = :id AND r.generation = s.executionGeneration AND r.status = 'RUNNING'
    """)
    suspend fun countManagementRunningRuns(id: String): Int

    @Query("""
        SELECT COUNT(*) FROM agent_notification_outbox n JOIN chat_sessions s ON s.id = n.sessionId
        WHERE s.id = :id AND n.generation = s.executionGeneration AND n.deliveredAt IS NULL AND n.retiredAt IS NULL
    """)
    suspend fun countManagementPendingNotifications(id: String): Int

    @Query("""
        UPDATE chat_sessions SET workspacePath = :targetPath, executionGeneration = executionGeneration + 1,
            autoDispatchBlockedReason = 'WORKSPACE_MOVE_PENDING'
        WHERE id = :id AND workspacePath = :originalPath AND executionGeneration = :generation
          AND autoDispatchBlockedReason IS NULL AND backendInstanceId IS NULL AND workspaceId IS NULL
    """)
    suspend fun moveForManagement(id: String, originalPath: String, generation: Long, targetPath: String): Int

    @Query("""
        UPDATE chat_sessions SET autoDispatchBlockedReason = NULL
        WHERE id = :id AND workspacePath = :targetPath AND executionGeneration = :generation
          AND autoDispatchBlockedReason = 'WORKSPACE_MOVE_PENDING' AND backendInstanceId IS NULL AND workspaceId IS NULL
    """)
    suspend fun finishManagementMove(id: String, targetPath: String, generation: Long): Int

    @Query("""
        UPDATE chat_sessions SET workspacePath = :targetPath, backendInstanceId = :targetBackendInstanceId,
            workspaceId = :targetWorkspaceId, executionGeneration = executionGeneration + 1,
            autoDispatchBlockedReason = 'WORKSPACE_MOVE_PENDING'
        WHERE id = :id AND workspacePath = :originalPath AND executionGeneration = :generation
          AND autoDispatchBlockedReason IS NULL AND backendInstanceId IS :sourceBackendInstanceId AND workspaceId IS :sourceWorkspaceId
    """)
    suspend fun moveForManagementWithRef(
        id: String, originalPath: String, generation: Long, targetPath: String,
        sourceBackendInstanceId: String?, sourceWorkspaceId: String?, targetBackendInstanceId: String, targetWorkspaceId: String
    ): Int

    @Query("""
        UPDATE chat_sessions SET autoDispatchBlockedReason = NULL
        WHERE id = :id AND workspacePath = :targetPath AND executionGeneration = :generation
          AND backendInstanceId = :backendInstanceId AND workspaceId = :workspaceId
          AND autoDispatchBlockedReason = 'WORKSPACE_MOVE_PENDING'
    """)
    suspend fun finishManagementMoveWithRef(id: String, targetPath: String, generation: Long, backendInstanceId: String, workspaceId: String): Int

    @Query("DELETE FROM agent_notification_outbox WHERE sessionId = :id")
    suspend fun deleteManagementNotifications(id: String)

    @Query("DELETE FROM llm_call_records WHERE sessionId = :id")
    suspend fun deleteManagementCallRecords(id: String)

    @Query("DELETE FROM subagent_interactions WHERE parentSessionId = :id OR subSessionId = :id")
    suspend fun deleteManagementInteractions(id: String)

    /** 分页读取（keyset：按 updatedAt,id 字典序取 [limit] 条），供备份流式导出。 */
    @Query("SELECT * FROM chat_sessions WHERE updatedAt > :lastUpdatedAt OR (updatedAt = :lastUpdatedAt AND id > :lastId) ORDER BY updatedAt ASC, id ASC LIMIT :limit")
    suspend fun getPageAfter(lastUpdatedAt: Long, lastId: String, limit: Int): List<ChatSessionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(sessions: List<ChatSessionEntity>)

    @Query("SELECT * FROM chat_sessions WHERE id = :id")
    suspend fun getById(id: String): ChatSessionEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM chat_sessions WHERE id = :id)")
    fun observeExists(id: String): Flow<Boolean>

    @Query("SELECT id, executionGeneration, autoDispatchBlockedReason FROM chat_sessions WHERE id = :id")
    suspend fun getRecoveryGate(id: String): RecoverySessionGate?

    @Query("SELECT id, executionGeneration, autoDispatchBlockedReason FROM chat_sessions WHERE id = :id")
    fun observeRecoveryGate(id: String): Flow<RecoverySessionGate?>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM agent_recovery_requests q JOIN chat_sessions s ON s.id = q.sessionId
            WHERE q.sessionId = :id AND q.generation = s.executionGeneration
              AND q.status NOT IN ('COMPLETED', 'ABANDONED'))
    """)
    suspend fun hasPendingRecovery(id: String): Boolean

    @Query(NON_EMPTY_ANCESTORS + "SELECT EXISTS(SELECT 1 FROM non_empty_ancestors WHERE id = :id)")
    suspend fun hasNonEmptyDescendant(id: String): Boolean

    /** 单个会话的实时流（根会话与子会话通用）。 */
    @Query("SELECT * FROM chat_sessions WHERE id = :id")
    fun getByIdFlow(id: String): Flow<ChatSessionEntity?>

    @Query("UPDATE chat_sessions SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: String, title: String)

    @Query("UPDATE chat_sessions SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: String, updatedAt: Long)

    @Query("UPDATE chat_sessions SET isPinned = :pinned WHERE id = :id")
    suspend fun updatePinned(id: String, pinned: Boolean)

    @Query("DELETE FROM chat_sessions WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM chat_sessions WHERE workspacePath = :workspacePath AND backendInstanceId IS NULL AND workspaceId IS NULL")
    suspend fun deleteByWorkspace(workspacePath: String)

    @Query("UPDATE chat_sessions SET providerId = :providerId, model = :model, lastInputTokens = 0 WHERE id = :id")
    suspend fun updateProviderModel(id: String, providerId: String?, model: String?)

    @Query("UPDATE chat_sessions SET providerId = :providerId, model = :model, lastInputTokens = 0 WHERE id IN (:ids)")
    suspend fun updateProviderModelBatch(ids: List<String>, providerId: String?, model: String?)

    @Transaction
    suspend fun updateProviderModelWithDirectChildren(id: String, providerId: String?, model: String?): List<String> {
        val parent = getById(id) ?: return emptyList()
        val ids = (listOf(parent.id) + getSubSessionsByParentOnce(id)
            .filter { it.parentId == id && it.workspacePath == parent.workspacePath &&
                it.backendInstanceId == parent.backendInstanceId && it.workspaceId == parent.workspaceId }
            .map { it.id }).distinct()
        updateProviderModelBatch(ids, providerId, model)
        return ids
    }

    @Query("UPDATE chat_sessions SET reasoningEffort = :effort WHERE id = :id")
    suspend fun updateReasoningEffort(id: String, effort: String)

    /** 设定/覆盖 goal：同时重置轮次计数与 token 快照。goal 为 null 表示清除。 */
    @Query("UPDATE chat_sessions SET goal = :goal, goalStatus = :status, goalTurnCount = 0, goalStartInputTokens = :startInput, goalStartOutputTokens = :startOutput WHERE id = :id")
    suspend fun updateGoal(id: String, goal: String?, status: String?, startInput: Int, startOutput: Int)

    @Query("UPDATE chat_sessions SET goalStatus = :status WHERE id = :id")
    suspend fun updateGoalStatus(id: String, status: String?)

    @Query("UPDATE chat_sessions SET goalTurnCount = goalTurnCount + 1 WHERE id = :id")
    suspend fun incrementGoalTurn(id: String)

    @Query("UPDATE chat_sessions SET totalInputTokens = totalInputTokens + :inputTokens, totalOutputTokens = totalOutputTokens + :outputTokens WHERE id = :id")
    suspend fun addTokenUsage(id: String, inputTokens: Int, outputTokens: Int)

    @Query("UPDATE chat_sessions SET lastInputTokens = :lastInputTokens WHERE id = :id")
    suspend fun updateLastInputTokens(id: String, lastInputTokens: Int)
}
