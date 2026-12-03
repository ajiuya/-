package com.aicode.feature.agent.domain.session

import com.aicode.feature.agent.data.local.entity.ChatSessionEntity

enum class SessionManagementFailure {
    INVALID_SELECTION, SESSION_NOT_FOUND, ROOT_REQUIRED, BUSY, CHANGED, INVALID_TARGET, STORAGE_FAILURE, CLEANUP_PENDING
}

class SessionManagementException(
    val failure: SessionManagementFailure,
    val sessionIds: Set<String> = emptySet(),
    cause: Throwable? = null
) : IllegalStateException(when (failure) {
    SessionManagementFailure.INVALID_SELECTION -> "Session selection is empty or invalid"
    SessionManagementFailure.SESSION_NOT_FOUND -> "Selected session no longer exists"
    SessionManagementFailure.ROOT_REQUIRED -> "Session management requires root sessions"
    SessionManagementFailure.BUSY -> "Session has unfinished runtime activity"
    SessionManagementFailure.CHANGED -> "Session management snapshot changed"
    SessionManagementFailure.INVALID_TARGET -> "Workspace management target changed"
    SessionManagementFailure.STORAGE_FAILURE -> "Session management transaction failed"
    SessionManagementFailure.CLEANUP_PENDING -> "Workspace move binding cleanup is pending"
}, cause)

const val WORKSPACE_MOVE_PENDING = "WORKSPACE_MOVE_PENDING"

internal data class SessionManagementSnapshot(
    val rootIds: Set<String>,
    val sessions: List<ChatSessionEntity>
) {
    val ids: Set<String> get() = sessions.mapTo(linkedSetOf()) { it.id }
}
