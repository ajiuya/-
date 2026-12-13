package com.aicode.feature.agent.domain.container

import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.ExecutionModeRepository
import com.aicode.feature.terminal.domain.RemoteTerminalSessionManager
import com.aicode.feature.terminal.domain.TerminalSessionManager
import com.aicode.feature.workspace.domain.LocalFileAccess
import com.aicode.feature.workspace.domain.RemoteSftpFileAccess
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

@Singleton
class NativeExecutionBackendPublication @Inject constructor(
    private val registry: ExecutionBackendRegistry,
    private val settings: ContainerSettingsRepository,
    private val modes: ExecutionModeHolder,
    private val preferences: ExecutionModeRepository,
    private val connection: RemoteSshConnection,
    private val localCommands: LinuxContainerEngine,
    private val remoteCommands: RemoteSshEngine,
    private val localFiles: LocalFileAccess,
    private val remoteFiles: RemoteSftpFileAccess,
    private val localTerminals: TerminalSessionManager,
    private val remoteTerminals: RemoteTerminalSessionManager
) {
    private val started = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            registry.restoreSelection(preferences.selectedBackendIdFlow.first())
            scope.launch {
                registry.activeBackendId.collectLatest { preferences.setSelectedBackendId(it) }
            }
            var previousModeRevision: Long? = null
            var previousProfileRevision: Long? = null
            var localPublication: ExecutionBackendRegistry.Publication? = null
            var remotePublication: ExecutionBackendRegistry.Publication? = null
            combine(settings.activeProfileFlow, settings.profileConfigurationRevisions,
                modes.modeSelectionRevisions, connection.identityState) { _, _, _, _ -> Unit }
                .collectLatest {
                    val profile = settings.captureProfileSnapshot()
                    val mode = modes.currentMode()
                    val modeRevision = modes.modeSelectionRevision
                    val local = profile.profiles.firstOrNull { it.id == profile.selectedProfileId && it.mode == ExecutionMode.LOCAL_PROOT }
                        ?: profile.profiles.firstOrNull { it.id == profile.defaultContainerId && it.mode == ExecutionMode.LOCAL_PROOT }
                        ?: profile.profiles.firstOrNull { it.mode == ExecutionMode.LOCAL_PROOT }
                        ?: ContainerProfile.BUILTIN_ALPINE.takeIf { profile.profiles.isEmpty() }
                    fun checkProfile() {
                        settings.checkProfileSnapshot(profile)
                        if (modes.modeSelectionRevision != modeRevision) throw CancellationException("Native backend selection changed")
                    }
                    if (local != null) {
                        localPublication = registry.publish(NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
                            WorkspaceRef.nativeLocal(local.id, "/").backendInstanceId, local.name,
                            BackendCapabilities(terminal = true, isRemoteEnvironment = false,
                                projectConfigLocation = ProjectConfigLocation.WORKSPACE_DIR),
                            localCommands, localFiles, localTerminals), profile, ::checkProfile)
                    } else {
                        checkProfile()
                        localPublication?.let(registry::revoke)
                        localPublication = null
                    }
                    val config = connection.config
                    if (config != null && profile.profiles.any { it.mode == ExecutionMode.REMOTE_SSH && it.rootfsSource is RootfsSource.RemoteSsh }) {
                        val identity = connection.identityState.value
                        remotePublication = registry.publish(NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID,
                            WorkspaceRef.nativeSsh(config.host, config.port, config.username, "/").backendInstanceId,
                            profile.profiles.firstOrNull { it.id == profile.selectedProfileId }?.name ?: "SSH",
                            BackendCapabilities(terminal = true, isRemoteEnvironment = true),
                            remoteCommands, remoteFiles, remoteTerminals), profile) {
                            checkProfile()
                            if (connection.config != config || connection.identityState.value !== identity) {
                                throw CancellationException("Native SSH backend changed")
                            }
                        }
                    } else {
                        checkProfile()
                        remotePublication?.let(registry::revoke)
                        remotePublication = null
                    }
                    val nativeSelectionChanged = previousModeRevision != null &&
                        (previousModeRevision != modeRevision || previousProfileRevision != profile.selectionRevision)
                    val selected = registry.activeBackendId.value
                    if (selected == null || nativeSelectionChanged || selected in setOf(
                            ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID)) {
                        val target = if (mode == ExecutionMode.REMOTE_SSH) ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
                            else ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
                        if (!registry.setActiveBackend(target)) registry.restoreSelection(target)
                    }
                    previousModeRevision = modeRevision
                    previousProfileRevision = profile.selectionRevision
                }
        }
    }
}
