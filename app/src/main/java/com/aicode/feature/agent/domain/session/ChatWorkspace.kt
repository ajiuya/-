package com.aicode.feature.agent.domain.session

import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.workspace.domain.model.WorkspaceRef

// 只用于会话归组和选中记录，运行时仍需精确的容器来源。
internal val WorkspaceRef.chatKey: String
    get() = if (backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) "local:$workspaceId" else stableKey

internal fun ChatSessionEntity.belongsToChatWorkspace(ref: WorkspaceRef): Boolean {
    val stored = workspaceRef ?: return false
    return if (ref.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL) {
        stored.backendKind == WorkspaceRef.BackendKind.NATIVE_LOCAL &&
            workspacePath == ref.workspaceId && stored.workspaceId == ref.workspaceId
    } else stored == ref
}

internal fun ChatSessionEntity.isStoredChildOf(parent: ChatSessionEntity): Boolean =
    parentId == parent.id && id != parent.id && workspacePath == parent.workspacePath &&
        !hasInvalidWorkspaceIdentity && !parent.hasInvalidWorkspaceIdentity && workspaceRef == parent.workspaceRef
