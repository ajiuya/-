package com.aicode.feature.agent.presentation.draft

import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.normalizeRemoteWorkspacePath
import com.aicode.feature.workspace.data.local.dao.RemoteConnectionDao
import com.aicode.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.aicode.feature.workspace.domain.model.RemoteProtocol
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart

internal class AttachmentDraftSource(
    val identity: String,
    private val verify: suspend () -> Unit
) {
    suspend fun checkCurrent() = verify()
}

class AttachmentDraftSourceResolver @Inject constructor(
    private val executionModeHolder: ExecutionModeHolder,
    private val containerSettings: ContainerSettingsRepository,
    private val remoteDao: RemoteConnectionDao,
    private val remoteSshConnection: RemoteSshConnection
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val changes: Flow<Unit>
        get() = merge(
            executionModeHolder.mode.map { Unit },
            executionModeHolder.modeSelectionRevisions.map { Unit },
            containerSettings.activeProfileSelectionRevisions.map { Unit },
            containerSettings.profileConfigurationRevisions.map { Unit },
            containerSettings.activeProfileIdFlow.map { Unit },
            containerSettings.activeProfileFlow.map { Unit },
            remoteDao.getAllConnections()
                .map { connections -> connections.map { it.endpoint() }.sortedBy { it.id } }
                .distinctUntilChanged()
                .map { Unit },
            remoteSshConnection.connectionState.map { Unit },
            remoteSshConnection.identityState.map { it?.generation }.distinctUntilChanged().map { Unit }
        ).onStart { emit(Unit) }

    internal suspend fun capture(workspacePath: String): AttachmentDraftSource {
        currentCoroutineContext().ensureActive()
        val workspace = normalizeAbsolutePath(workspacePath)
        val (modeRevision, mode) = synchronized(executionModeHolder) {
            executionModeHolder.modeSelectionRevision to executionModeHolder.currentMode()
        }
        val snapshot = containerSettings.captureProfileSnapshot()
        val profile = selectedProfile(snapshot, mode)
        val endpoint = endpointFor(profile)
        val transport = if (mode == ExecutionMode.REMOTE_SSH) remoteSshConnection.identityState.value else null
        val connectionState = if (mode == ExecutionMode.REMOTE_SSH) remoteSshConnection.connectionState.value else null
        val identity = stableIdentity(mode, profile, workspace, endpoint)

        fun checkRevisions() {
            synchronized(executionModeHolder) {
                if (executionModeHolder.modeSelectionRevision != modeRevision || executionModeHolder.currentMode() != mode) {
                    throw CancellationException("Attachment draft execution mode changed")
                }
            }
            containerSettings.checkProfileSnapshot(snapshot)
            if (mode == ExecutionMode.REMOTE_SSH) {
                if (remoteSshConnection.identityState.value !== transport ||
                    remoteSshConnection.connectionState.value != connectionState) {
                    throw CancellationException("Attachment draft SSH channel changed")
                }
                transport?.let(remoteSshConnection::checkIdentity)
            }
        }

        val source = AttachmentDraftSource(identity) {
            currentCoroutineContext().ensureActive()
            checkRevisions()
            val current = containerSettings.captureProfileSnapshot()
            val currentProfile = selectedProfile(current, mode)
            val currentEndpoint = endpointFor(currentProfile)
            if (stableIdentity(mode, currentProfile, workspace, currentEndpoint) != identity) {
                throw CancellationException("Attachment draft source changed")
            }
            containerSettings.checkProfileSnapshot(current)
            checkRevisions()
            currentCoroutineContext().ensureActive()
        }
        source.checkCurrent()
        return source
    }

    private fun selectedProfile(snapshot: ContainerProfileSnapshot, mode: ExecutionMode): ContainerProfile {
        val profile = snapshot.profiles.singleOrNull { it.id == snapshot.selectedProfileId }
            ?: throw IllegalStateException("Selected attachment draft profile is unavailable")
        check(snapshot.activeProfile.id == snapshot.selectedProfileId && profile.mode == mode) {
            "Attachment draft execution profile is inconsistent"
        }
        return profile
    }

    private suspend fun endpointFor(profile: ContainerProfile): Endpoint? {
        if (profile.mode != ExecutionMode.REMOTE_SSH) return null
        val source = profile.rootfsSource as? RootfsSource.RemoteSsh
            ?: throw IllegalStateException("Attachment draft SSH source is unavailable")
        val endpoint = remoteDao.getConnectionById(source.connectionId)?.endpoint()
            ?: throw IllegalStateException("Attachment draft SSH connection is unavailable")
        check(endpoint.id == source.connectionId) { "Attachment draft SSH connection is inconsistent" }
        return endpoint
    }

    private data class Endpoint(
        val id: String,
        val protocol: RemoteProtocol,
        val host: String,
        val port: Int,
        val username: String
    )

    private fun RemoteConnectionEntity.endpoint() = Endpoint(id, protocol, host, port, username)

    private fun stableIdentity(
        mode: ExecutionMode,
        profile: ContainerProfile,
        workspace: String,
        endpoint: Endpoint?
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun append(value: String?) {
            if (value == null) {
                digest.update(0.toByte())
            } else {
                digest.update(1.toByte())
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                digest.update(bytes)
            }
        }
        fun appendList(values: List<String>) {
            append(values.size.toString())
            values.forEach(::append)
        }

        append("attachment-draft-source-v1")
        append(mode.name)
        append(profile.id)
        append(profile.isBuiltin.toString())
        when (val rootfs = profile.rootfsSource) {
            is RootfsSource.Asset -> {
                append("asset")
                append(rootfs.path)
            }
            is RootfsSource.LocalFile -> {
                append("local-file")
                append(rootfs.uri)
            }
            is RootfsSource.RemoteSsh -> {
                append("remote-ssh")
                append(rootfs.connectionId)
                append(rootfs.remoteWorkspacePath)
            }
        }
        append(profile.shellPath)
        appendList(profile.extraBindings)
        appendList(profile.extraArgs)
        append(profile.env.size.toString())
        profile.env.toSortedMap().forEach { (key, value) ->
            append(key)
            append(value)
        }
        append(profile.localRuntime.name)
        append(profile.chrootInstance?.id)
        profile.chrootInstance?.let { instance ->
            append(instance.device.toString())
            append(instance.inode.toString())
            append(instance.installGeneration.toString())
        }
        append(workspace)
        append(endpoint?.id)
        endpoint?.let {
            append(it.protocol.name)
            append(it.host)
            append(it.port.toString())
            append(it.username)
            val rootfs = profile.rootfsSource as RootfsSource.RemoteSsh
            val actualPath = normalizeRemoteWorkspacePath(rootfs.remoteWorkspacePath, it.username)
            append(if (actualPath.startsWith('/')) normalizeAbsolutePath(actualPath) else actualPath)
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private fun normalizeAbsolutePath(path: String): String {
        require(path.startsWith('/') && '\u0000' !in path) { "Attachment draft workspace path must be absolute" }
        val parts = mutableListOf<String>()
        path.split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        return "/" + parts.joinToString("/")
    }
}
