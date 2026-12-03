package com.aicode.feature.agent.domain.memory

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge

class ProjectMemoryCapture(
    val identity: ProjectMemoryIdentity,
    val channelGeneration: String? = null,
    private val checkCurrent: suspend () -> Unit
) {
    suspend fun assertCurrent() = checkCurrent()
}

class ProjectMemoryIdentityResolver @Inject constructor(
    private val executionModeHolder: ExecutionModeHolder,
    private val containerSettings: ContainerSettingsRepository,
    private val remoteSshConnection: RemoteSshConnection,
    private val workspaceRepository: Provider<WorkspaceRepository>? = null,
    private val executionBackendRegistry: Provider<ExecutionBackendRegistry>? = null
) {
    val environmentChanges: Flow<Unit>
        get() = flow {
            val nativeChanges = combine(
                executionModeHolder.mode, containerSettings.activeProfileIdFlow, remoteSshConnection.connectionState
            ) { _, _, _ -> Unit }.drop(1)
            val workspaces = workspaceRepository?.get()
            val registry = executionBackendRegistry?.get()
            if (workspaces == null || registry == null) {
                emitAll(nativeChanges)
            } else {
                val pluginChanges = flow {
                    var previousSelection = workspaces.selection.value
                    var previousRevision = registry.selectionRevision
                    combine(workspaces.selection, registry.selectionRevisions) { selection, revision -> selection to revision }
                        .collect { (selection, revision) ->
                            val changed = selection !== previousSelection || revision != previousRevision
                            val plugin = isPlugin(previousSelection.workspace) || isPlugin(selection.workspace)
                            previousSelection = selection
                            previousRevision = revision
                            if (changed && plugin) emit(Unit)
                        }
                }
                emitAll(merge(nativeChanges, pluginChanges))
            }
        }

    suspend fun capture(
        workspaceRoot: String,
        expected: ProjectMemoryIdentity? = null,
        headless: Boolean = false
    ): ProjectMemoryCapture? {
        if (!validRoot(workspaceRoot) || (headless && expected == null)) return null
        val normalizedExpected = expected?.let(::normalize)
        val workspaces = workspaceRepository?.get()
        val selection = workspaces?.selection?.value
        val workspace = selection?.workspace
        val registry = executionBackendRegistry?.get()
        val activePlugin = registry?.activeBackend?.value?.let {
            WorkspaceRef.kindOf(it.instanceId) == WorkspaceRef.BackendKind.PLUGIN
        } == true
        if (isPlugin(workspace) || activePlugin) {
            checkNotNull(workspaces)
            checkNotNull(selection)
            checkNotNull(workspace)
            val ref = requireNotNull(workspace.ref) { "Plugin workspace reference is missing" }
            require(workspace.type == WorkspaceType.PLUGIN && ref.backendKind == WorkspaceRef.BackendKind.PLUGIN) {
                "Plugin workspace identity is invalid"
            }
            check(workspace.available && normalizeRoot(workspace.path) == normalizeRoot(workspaceRoot)) {
                "Plugin workspace path changed"
            }
            checkNotNull(registry) { "Plugin execution registry is unavailable" }
            val backendId = "${ref.pluginId}:${ref.backendLocalId}"
            require((workspace.backendId == null || workspace.backendId == backendId) &&
                (workspace.instanceId == null || workspace.instanceId == ref.backendInstanceId)) { "Plugin workspace backend changed" }
            val publication = checkNotNull(registry.publication(backendId)) { "Plugin execution backend is unavailable" }
            val revision = registry.selectionRevision
            val identity = normalize(ProjectMemoryIdentity(
                "plugin", projectRoot = workspaceRoot, backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId
            ))
            fun checkSelection() {
                if (workspaces.selection.value !== selection || registry.selectionRevision != revision ||
                    registry.activeBackendId.value != backendId || registry.activeBackend.value !== publication.backend ||
                    publication.backend.instanceId != ref.backendInstanceId
                ) throw CancellationException("Plugin project execution identity changed")
            }
            val captured = ProjectMemoryCapture(identity) {
                checkSelection()
                publication.checkCurrent()
                checkSelection()
            }
            captured.assertCurrent()
            check(normalizedExpected == null || captured.identity == normalizedExpected) { "Project memory environment changed" }
            return captured
        }
        check(normalizedExpected?.mode != "plugin") { "Plugin workspace is not selected" }
        val mode = executionModeHolder.currentMode()
        val captured = if (mode == ExecutionMode.REMOTE_SSH) {
            val transport = remoteSshConnection.captureIdentity()
            val config = remoteSshConnection.config ?: return null
            remoteSshConnection.checkIdentity(transport)
            val identity = normalize(ProjectMemoryIdentity(mode.name, config.host, config.port, config.username,
                normalizeRoot(workspaceRoot)))
            ProjectMemoryCapture(identity, transport.generation.toString()) {
                if (executionModeHolder.currentMode() != mode) throw CancellationException("Project execution mode changed")
                remoteSshConnection.checkIdentity(transport)
            }
        } else {
            val profileId = containerSettings.activeProfileIdFlow.first()
            val root = File(workspaceRoot).canonicalPath
            val identity = normalize(ProjectMemoryIdentity(mode.name, projectRoot = root, profileId = profileId))
            ProjectMemoryCapture(identity) {
                if (executionModeHolder.currentMode() != mode || containerSettings.activeProfileIdFlow.first() != profileId ||
                    File(workspaceRoot).canonicalPath != root
                ) throw CancellationException("Project execution identity changed")
            }
        }
        captured.assertCurrent()
        check(normalizedExpected == null || captured.identity == normalizedExpected) { "Project memory environment changed" }
        return captured
    }

    suspend fun freeze(workspaceRoot: String): ProjectMemoryIdentity? = capture(workspaceRoot)?.identity

    suspend fun freezeForSession(workspaceRoot: String, expected: ProjectMemoryIdentity?, headless: Boolean): ProjectMemoryIdentity? =
        capture(workspaceRoot, expected, headless)?.identity

    fun candidates(frozen: ProjectMemoryIdentity, projects: List<ProjectMemoryProject>): List<ProjectMemoryProject> =
        matchingCandidates(frozen, projects)

    companion object {
        private fun isPlugin(workspace: Workspace?): Boolean = workspace?.type == WorkspaceType.PLUGIN ||
            workspace?.ref?.backendKind == WorkspaceRef.BackendKind.PLUGIN

        fun matchingCandidates(frozen: ProjectMemoryIdentity, projects: List<ProjectMemoryProject>): List<ProjectMemoryProject> =
            projects.filter { sameEndpoint(frozen, it.identity) && containsRoot(frozen.projectRoot, it.identity.projectRoot) }

        fun sameEndpoint(a: ProjectMemoryIdentity, b: ProjectMemoryIdentity): Boolean =
            a.mode.equals(b.mode, true) && a.profileId == b.profileId && a.host.equals(b.host, true) &&
                a.port == b.port && a.username == b.username && a.backendInstanceId == b.backendInstanceId &&
                a.workspaceId == b.workspaceId

        fun containsRoot(workspace: String, project: String): Boolean =
            project == workspace || project.startsWith(workspace.trimEnd('/') + "/")

        fun normalizeRoot(path: String): String {
            require(validRoot(path)) { "Invalid project root" }
            val parts = mutableListOf<String>()
            path.split('/').forEach { part ->
                when (part) {
                    "", "." -> Unit
                    ".." -> { require(parts.isNotEmpty()) { "Project root escapes filesystem" }; parts.removeAt(parts.lastIndex) }
                    else -> parts.add(part)
                }
            }
            return "/" + parts.joinToString("/")
        }

        fun normalize(identity: ProjectMemoryIdentity): ProjectMemoryIdentity {
            val mode = identity.mode.trim().lowercase(Locale.ROOT)
            require(mode in setOf("local_proot", "remote_ssh", "plugin")) { "Invalid execution mode" }
            require(identity.host.length <= 512 && identity.username.length <= 256 && identity.profileId.length <= 256)
            require(listOf(identity.host, identity.username, identity.profileId).none { value -> value.any { it.isISOControl() } })
            if (mode == "plugin") {
                require(identity.host.isEmpty() && identity.username.isEmpty() && identity.port == 0 && identity.profileId.isEmpty())
                val ref = WorkspaceRef(requireNotNull(identity.backendInstanceId), requireNotNull(identity.workspaceId))
                require(ref.backendKind == WorkspaceRef.BackendKind.PLUGIN) { "Invalid plugin execution backend" }
            } else {
                require(identity.backendInstanceId == null && identity.workspaceId == null) { "Native identity contains plugin fields" }
            }
            if (mode == "remote_ssh") {
                require(identity.host.isNotBlank() && identity.username.isNotBlank() && identity.port in 1..65535 && identity.profileId.isEmpty())
                require(identity.host.none { it in "/\\@?#" } && identity.username.none { it in "/\\@:" })
            } else if (mode == "local_proot") {
                require(identity.host.isEmpty() && identity.username.isEmpty() && identity.port == 0 && identity.profileId.isNotBlank())
            }
            return identity.copy(mode = mode, host = identity.host.trim().lowercase(Locale.ROOT),
                projectRoot = normalizeRoot(identity.projectRoot))
        }

        private fun validRoot(path: String): Boolean = path.startsWith('/') && path.length <= 4096 &&
            path.none { it.isISOControl() || it == '\\' }
    }
}
