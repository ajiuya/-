package com.aicode.feature.agent.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Ignore
import androidx.room.PrimaryKey
import com.aicode.feature.agent.domain.model.ChatSession
import com.aicode.feature.agent.domain.model.GoalStatus
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.workspace.domain.model.WorkspaceRef

@Entity(
    tableName = "chat_sessions",
    indices = [Index(value = ["workspacePath"]), Index(value = ["backendInstanceId", "workspaceId"])]
)
data class ChatSessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val workspacePath: String = "",
    /** 会话级持续目标文本；null 表示未设定目标。 */
    val goal: String? = null,
    /** goal 生命周期状态；[goal] 为 null 时无意义。 */
    val goalStatus: String? = null,
    val goalTurnCount: Int = 0,
    val goalStartInputTokens: Int = 0,
    val goalStartOutputTokens: Int = 0,
    val reasoningEffort: String = ReasoningEffort.MEDIUM.name,
    val providerId: String? = null,
    val model: String? = null,
    val totalInputTokens: Int = 0,
    val totalOutputTokens: Int = 0,
    val lastInputTokens: Int = 0,
    val isPinned: Boolean = false,
    /** 子代理会话：父会话 id；null 表示普通根会话。 */
    val parentId: String? = null,
    /** 子代理会话：派生子代理的类型（如 coder / researcher）；null 表示普通根会话。 */
    val subagentType: String? = null,
    @ColumnInfo(defaultValue = "0")
    val executionGeneration: Long = 0,
    val autoDispatchBlockedReason: String? = null,
    val workflowId: String? = null,
    val workflowState: String? = null,
    val backendInstanceId: String? = null,
    val workspaceId: String? = null
) {
    @get:Ignore
    val workspaceRef: WorkspaceRef?
        get() {
            val backend = backendInstanceId ?: return null
            val workspace = workspaceId ?: return null
            return runCatching { WorkspaceRef(backend, workspace) }.getOrNull()
        }

    @get:Ignore
    val hasInvalidWorkspaceIdentity: Boolean
        get() = (backendInstanceId != null || workspaceId != null) && workspaceRef == null

    fun toDomain(): ChatSession = ChatSession(
        id = id,
        title = title,
        createdAt = createdAt,
        updatedAt = updatedAt,
        workspacePath = workspacePath,
        goal = goal,
        goalStatus = goalStatus?.let { runCatching { GoalStatus.valueOf(it) }.getOrNull() },
        goalTurnCount = goalTurnCount,
        goalStartInputTokens = goalStartInputTokens,
        goalStartOutputTokens = goalStartOutputTokens,
        reasoningEffort = runCatching { ReasoningEffort.valueOf(reasoningEffort) }.getOrDefault(ReasoningEffort.MEDIUM),
        providerId = providerId,
        model = model,
        totalInputTokens = totalInputTokens,
        totalOutputTokens = totalOutputTokens,
        lastInputTokens = lastInputTokens,
        isPinned = isPinned,
        parentId = parentId,
        subagentType = subagentType,
        executionGeneration = executionGeneration,
        autoDispatchBlockedReason = autoDispatchBlockedReason,
        workflowId = workflowId,
        workflowState = workflowState,
        workspaceRef = workspaceRef,
        hasInvalidWorkspaceIdentity = hasInvalidWorkspaceIdentity
    )

    companion object {
        fun fromDomain(session: ChatSession): ChatSessionEntity {
            require(!session.hasInvalidWorkspaceIdentity) { "Invalid session workspace identity cannot be written from a domain model" }
            return ChatSessionEntity(
                id = session.id,
                title = session.title,
                createdAt = session.createdAt,
                updatedAt = session.updatedAt,
                workspacePath = session.workspacePath,
                goal = session.goal,
                goalStatus = session.goalStatus?.name,
                goalTurnCount = session.goalTurnCount,
                goalStartInputTokens = session.goalStartInputTokens,
                goalStartOutputTokens = session.goalStartOutputTokens,
                reasoningEffort = session.reasoningEffort.name,
                providerId = session.providerId,
                model = session.model,
                totalInputTokens = session.totalInputTokens,
                totalOutputTokens = session.totalOutputTokens,
                lastInputTokens = session.lastInputTokens,
                isPinned = session.isPinned,
                parentId = session.parentId,
                subagentType = session.subagentType,
                executionGeneration = session.executionGeneration,
                autoDispatchBlockedReason = session.autoDispatchBlockedReason,
                workflowId = session.workflowId,
                workflowState = session.workflowState,
                backendInstanceId = session.workspaceRef?.backendInstanceId,
                workspaceId = session.workspaceRef?.workspaceId
            )
        }
    }
}
