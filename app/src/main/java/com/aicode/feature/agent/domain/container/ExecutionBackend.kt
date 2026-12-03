package com.aicode.feature.agent.domain.container

import com.aicode.feature.terminal.domain.TerminalSessionProvider
import com.aicode.feature.workspace.domain.FileAccessProvider
import java.security.MessageDigest

enum class WorkspaceDiscoveryMode { SCAN, REGISTER, HYBRID }
enum class ProjectConfigLocation { WORKSPACE_DIR, APP_PRIVATE_DIR }

data class BackendCapabilities(
    val filesystem: Boolean = true,
    val command: Boolean = true,
    val terminal: Boolean = false,
    val fileWatch: Boolean = false,
    val portForward: Boolean = false,
    val isRemoteEnvironment: Boolean = true,
    val workspaceDiscovery: WorkspaceDiscoveryMode = WorkspaceDiscoveryMode.SCAN,
    val projectConfigLocation: ProjectConfigLocation = ProjectConfigLocation.APP_PRIVATE_DIR
)

interface ExecutionBackend {
    val id: String
    val instanceId: String
    val displayName: String
    val capabilities: BackendCapabilities
    val commandEngine: CommandEngine
    val fileAccess: FileAccessProvider
    val terminalSessionProvider: TerminalSessionProvider?
    fun environmentDescription(): String = displayName
    fun environmentCacheKey(): String = instanceId
    fun workspaceRootDisplay(workspacePath: String): String = workspacePath
    fun projectConfigKey(workspacePath: String): String = backendProjectKey(instanceId, workspacePath)
}

class NativeExecutionBackend(
    override val id: String,
    override val instanceId: String,
    override val displayName: String,
    override val capabilities: BackendCapabilities,
    override val commandEngine: CommandEngine,
    override val fileAccess: FileAccessProvider,
    override val terminalSessionProvider: TerminalSessionProvider?
) : ExecutionBackend

internal fun backendProjectKey(instanceId: String, path: String): String = MessageDigest.getInstance("SHA-256")
    .digest("${instanceId.length}:$instanceId${path.length}:$path".toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it.toInt() and 255) }
