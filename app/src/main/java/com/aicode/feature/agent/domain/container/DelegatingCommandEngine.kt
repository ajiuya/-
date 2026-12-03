package com.aicode.feature.agent.domain.container

import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import dagger.Lazy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [CommandEngine] 的委托层：同时持有本地与远程两套实现，每次方法调用时按
 * [ExecutionModeHolder.currentMode] 转发到对应实现。
 *
 * 这样 Hilt 注入时机不再影响最终行为——无论 [CommandEngine] 在何时被首次注入，
 * 真正执行命令时才读取当前模式。
 */
@Singleton
class DelegatingCommandEngine @Inject constructor(
    private val modeHolder: ExecutionModeHolder,
    private val localEngine: LinuxContainerEngine,
    private val remoteEngine: RemoteSshEngine,
    private val backendRegistry: ExecutionBackendRegistry? = null,
    private val workspaces: Lazy<WorkspaceRepository>? = null
) : CommandEngine {

    private fun delegate(): CommandEngine {
        val execution = WorkspaceExecutionContext.current()
        execution?.checkCurrent()
        execution?.executionBackend?.let { backend ->
            if (!backend.capabilities.command) throw UnsupportedOperationException("This execution backend does not support commands")
            return backend.commandEngine
        }
        if (execution?.workspaceRef?.backendKind == WorkspaceRef.BackendKind.PLUGIN || execution == null &&
            (backendRegistry?.activeBackend?.value?.let { WorkspaceRef.kindOf(it.instanceId) == WorkspaceRef.BackendKind.PLUGIN } == true ||
                workspaces?.get()?.selection?.value?.workspace?.type == WorkspaceType.PLUGIN)) {
            throw CancellationException("A captured plugin command backend is required")
        }
        val mode = execution?.mode ?: modeHolder.currentMode()
        return if (mode == ExecutionMode.REMOTE_SSH) remoteEngine else localEngine
    }

    private fun <T> metadata(block: (CommandEngine) -> T): T {
        val execution = WorkspaceExecutionContext.current()
        return block(delegate()).also { execution?.checkCurrent() }
    }

    override val initProgress: StateFlow<ContainerInitState>
        get() = metadata { it.initProgress }

    override fun runCommandStream(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): Flow<CommandEvent> {
        val execution = WorkspaceExecutionContext.current()
        val backend = delegate()
        if (execution == null) return backend.runCommandStream(command, projectPath, timeoutMs)
        return flow {
            execution.checkCurrent()
            backend.runCommandStream(command, projectPath, timeoutMs).collect { event ->
                execution.checkCurrent()
                emit(event)
                execution.checkCurrent()
            }
            execution.checkCurrent()
        }.flowOn(execution)
    }

    private suspend fun <T> captured(block: suspend (CommandEngine) -> T): T {
        val execution = WorkspaceExecutionContext.current()
        val backend = delegate()
        execution?.checkCurrent()
        return block(backend).also { execution?.checkCurrent() }
    }

    override suspend fun runCommandSync(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): String = captured { it.runCommandSync(command, projectPath, timeoutMs) }

    override suspend fun runCommandSyncWithExit(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = captured { it.runCommandSyncWithExit(command, projectPath, timeoutMs) }

    override suspend fun runCommandSyncUnbounded(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = captured { it.runCommandSyncUnbounded(command, projectPath, timeoutMs) }

    override suspend fun runCommandSyncIfReady(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult? = captured { it.runCommandSyncIfReady(command, projectPath, timeoutMs) }

    override fun isContainerInstalled(): Boolean = metadata { it.isContainerInstalled() }

    override fun isProvisioned(): Boolean = metadata { it.isProvisioned() }

    override fun defaultShell(): String = metadata { it.defaultShell() }

    override fun notReadyHint(): String? = metadata { it.notReadyHint() }

    override suspend fun ensureInstalled() = captured { it.ensureInstalled() }
}
