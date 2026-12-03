package com.aicode.feature.workspace.domain

import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.memory.MemoryStoragePaths
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentityResolver
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import java.io.File
import java.math.BigInteger
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * 项目级 `.aicode` 配置目录的归属解析。
 *
 * - 本地模式：配置随工作区走（`<workspacePath>/.aicode`），可被 AI 直接编辑、可 git 追踪；
 * - 远程模式：工作区在 SSH 服务器上，[java.io.File] 无法在本地创建该目录（写入必失败），
 *   故改存 App 私有目录 `filesDir/aicode/projects/<项目名-标识哈希>/`。标识基于
 *   「IP:端口:远程路径」，不同服务器上的同名路径不会互相覆盖。
 *
 * 与项目级记忆 [com.aicode.feature.agent.domain.memory.ProjectMemorySource] 使用同一套标识算法。
 */
@Singleton
class ProjectAicodeRoot @Inject constructor(
    private val workspaceRepository: WorkspaceRepository,
    private val executionModeHolder: ExecutionModeHolder,
    private val containerInstaller: ContainerInstaller,
    private val remoteSshConnection: RemoteSshConnection,
    private val executionBackendRegistry: Provider<ExecutionBackendRegistry>? = null
) {
    /** 当前工作区的项目级配置目录。 */
    fun current(): File {
        val execution = WorkspaceExecutionContext.current()
        val path = if (execution?.workspaceRef?.backendKind == WorkspaceRef.BackendKind.PLUGIN) {
            checkNotNull(execution.workspacePath) { "Plugin workspace path is missing" }
        } else workspaceRepository.currentPath()
        return forPath(path)
    }

    /** 指定工作区路径对应的项目级配置目录。 */
    fun forPath(workspacePath: String): File {
        val ref = workspaceRefForPath(workspacePath)
        if (ref != null) {
            val checkSource = capturePluginSource(workspacePath, ref)
            val aicode = containerInstaller.aicodeDir
            val directory = MemoryStoragePaths.withAppDirectory(
                File(File(aicode, PROJECTS_DIR), pluginProjectKey(ref, workspacePath)), aicode.parentFile
            )
            checkSource()
            return MemoryStoragePaths.checkRoot(directory).also { checkSource() }
        }
        return if (isRemote()) {
            File(File(containerInstaller.aicodeDir, PROJECTS_DIR), projectKey(workspacePath))
        } else {
            File(workspacePath, AICODE_DIR)
        }
    }

    fun workspaceRefForPath(workspacePath: String): WorkspaceRef? {
        val execution = WorkspaceExecutionContext.current()
        if (execution != null) {
            execution.checkCurrent()
            val ref = execution.workspaceRef ?: return null
            if (ref.backendKind != WorkspaceRef.BackendKind.PLUGIN) return null
            if (execution.workspacePath == null ||
                ProjectMemoryIdentityResolver.normalizeRoot(execution.workspacePath) != ProjectMemoryIdentityResolver.normalizeRoot(workspacePath)
            ) throw CancellationException("Plugin configuration workspace path changed")
            return ref
        }
        val selection = workspaceRepository.selection.value
        val workspace = selection.workspace
        val ref = workspace?.ref
        val activePlugin = executionBackendRegistry?.get()?.activeBackend?.value?.let {
            WorkspaceRef.kindOf(it.instanceId) == WorkspaceRef.BackendKind.PLUGIN
        } == true
        if (!activePlugin && workspace?.type != WorkspaceType.PLUGIN && ref?.backendKind != WorkspaceRef.BackendKind.PLUGIN) return null
        requireNotNull(workspace) { "Plugin configuration workspace is missing" }
        require(workspace.type == WorkspaceType.PLUGIN && ref?.backendKind == WorkspaceRef.BackendKind.PLUGIN) {
            "Plugin configuration workspace reference is invalid"
        }
        val pluginRef = requireNotNull(ref)
        require((workspace.backendId == null || workspace.backendId == "${pluginRef.pluginId}:${pluginRef.backendLocalId}") &&
            (workspace.instanceId == null || workspace.instanceId == pluginRef.backendInstanceId)) { "Plugin configuration backend changed" }
        if (!workspace.available || workspaceRepository.selection.value !== selection ||
            ProjectMemoryIdentityResolver.normalizeRoot(workspace.path) != ProjectMemoryIdentityResolver.normalizeRoot(workspacePath)
        ) throw CancellationException("Plugin configuration workspace selection changed")
        return pluginRef
    }

    fun capturePluginSource(workspacePath: String, ref: WorkspaceRef): () -> Unit {
        require(ref.backendKind == WorkspaceRef.BackendKind.PLUGIN)
        val root = ProjectMemoryIdentityResolver.normalizeRoot(workspacePath)
        check(workspaceRefForPath(workspacePath) == ref) { "Plugin configuration workspace changed" }
        val execution = WorkspaceExecutionContext.current()
        val selection = if (execution == null) workspaceRepository.selection.value else null
        val registry = if (execution == null) checkNotNull(executionBackendRegistry?.get()) {
            "Plugin configuration backend registry is unavailable"
        } else null
        val backendId = "${ref.pluginId}:${ref.backendLocalId}"
        val publication = registry?.let {
            checkNotNull(it.publication(backendId)) { "Plugin configuration backend is unavailable" }
        }
        val revision = registry?.selectionRevision
        fun checkSelection() {
            val currentRegistry = checkNotNull(registry)
            val currentPublication = checkNotNull(publication)
            if (workspaceRepository.selection.value !== selection || workspaceRefForPath(workspacePath) != ref ||
                currentRegistry.selectionRevision != revision || currentRegistry.activeBackendId.value != backendId ||
                currentRegistry.activeBackend.value !== currentPublication.backend || currentPublication.backend.instanceId != ref.backendInstanceId
            ) throw CancellationException("Plugin configuration selection changed")
        }
        val checkSource = {
            val installed = WorkspaceExecutionContext.current()
            if (execution != null) {
                if (installed != null && installed !== execution) throw CancellationException("Plugin configuration execution changed")
                execution.checkCurrent()
                if (execution.workspaceRef != ref || execution.workspacePath == null ||
                    ProjectMemoryIdentityResolver.normalizeRoot(execution.workspacePath) != root
                ) throw CancellationException("Plugin configuration workspace changed")
            } else {
                checkSelection()
                checkNotNull(publication).checkCurrent()
                checkSelection()
                if (installed != null && (installed.workspaceRef != ref || installed.workspacePath == null ||
                        ProjectMemoryIdentityResolver.normalizeRoot(installed.workspacePath) != root)) {
                    throw CancellationException("Plugin configuration execution changed")
                }
            }
        }
        checkSource()
        return checkSource
    }

    fun pluginProjectKey(ref: WorkspaceRef, workspacePath: String): String {
        require(ref.backendKind == WorkspaceRef.BackendKind.PLUGIN)
        val root = ProjectMemoryIdentityResolver.normalizeRoot(workspacePath)
        val identity = "${ref.stableKey.length}:${ref.stableKey}${root.length}:$root"
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return "plugin-" + digest.joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** 远程项目级资源在私有目录下的标识：项目名 + 「IP:端口:路径」哈希前 8 位。 */
    fun projectKey(workspacePath: String): String {
        workspaceRefForPath(workspacePath)?.let { ref ->
            val checkSource = capturePluginSource(workspacePath, ref)
            return pluginProjectKey(ref, workspacePath).also { checkSource() }
        }
        val name = workspacePath.trimEnd('/').substringAfterLast('/').ifBlank { "default" }
        val cfg = remoteSshConnection.config
        val identity = if (cfg != null) "${cfg.host}:${cfg.port}:$workspacePath" else workspacePath
        val digest = MessageDigest.getInstance("MD5").digest(identity.toByteArray(Charsets.UTF_8))
        val hash = BigInteger(1, digest).toString(16).padStart(32, '0').take(8)
        return "$name-$hash"
    }

    private fun isRemote(): Boolean =
        executionModeHolder.currentMode() == ExecutionMode.REMOTE_SSH

    private companion object {
        const val AICODE_DIR = ".aicode"
        const val PROJECTS_DIR = "projects"
    }
}
