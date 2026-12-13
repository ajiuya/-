package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.settings.data.repository.ContainerRuntimeProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.PluginLaunchDirectory
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

class PluginLaunchCapture internal constructor(
    val profile: ContainerProfile,
    val nativeLaunchRoot: String,
    val runtimeOwner: RuntimeOwner,
    val localRuntimeCapture: LocalRuntimeCapture?,
    val sourceFingerprint: String,
    private val sourceCheck: () -> Unit
) {
    init {
        require(profile.mode == ExecutionMode.LOCAL_PROOT)
        require(runtimeOwner.kind == RuntimeOwnerKind.PLUGIN)
        require(localRuntimeCapture == null || localRuntimeCapture.owner == runtimeOwner &&
            localRuntimeCapture.profileId == profile.id && localRuntimeCapture.instance == profile.chrootInstance &&
            localRuntimeCapture.workspacePath == nativeLaunchRoot &&
            (localRuntimeCapture.profile == null || localRuntimeCapture.profile == profile))
        require(!profile.isChroot || localRuntimeCapture != null)
    }

    fun checkCurrent() {
        sourceCheck()
        if (localRuntimeCapture != null) requireRuntime { localRuntimeCapture.checkCurrent() }
        sourceCheck()
    }
}

@Singleton
class PluginLaunchCaptureFactory @Inject constructor(
    private val settings: ContainerSettingsRepository,
    private val workspaces: WorkspaceRepository,
    private val installer: ContainerInstaller,
    private val runtimeCommands: LocalRuntimeCommands,
    private val executionBackends: ExecutionBackendRegistry
) {
    suspend fun capture(
        capture: PluginCapture,
        sourceFingerprint: String,
        checkSource: () -> Unit
    ): PluginLaunchCapture {
        capture.checkCurrent()
        checkSource()
        return captureFrozen(capture, sourceFingerprint, checkSource, settings.captureRuntimeProfileSnapshot(executionBackends))
    }

    internal suspend fun captureDependencySource(
        capture: PluginCapture,
        request: PluginDependencyRequest,
        checkSource: () -> Unit
    ): PluginDependencySource {
        capture.checkActive()
        val snapshot = settings.captureRuntimeProfileSnapshot(executionBackends)
        val launch = if (snapshot.profile.isChroot) {
            captureFrozen(capture, "dependencies:${request.requestId}:${request.inputDigest}", checkSource, snapshot)
        } else null
        snapshot.checkCurrent()
        return PluginDependencySource(snapshot, launch)
    }

    private suspend fun captureFrozen(
        capture: PluginCapture,
        sourceFingerprint: String,
        checkSource: () -> Unit,
        runtimeSnapshot: ContainerRuntimeProfileSnapshot
    ): PluginLaunchCapture {
        val snapshot = runtimeSnapshot.containerSnapshot
        checkSource()
        val profile = runtimeSnapshot.profile
        fun projects() = if (profile.isChroot) workspaces.pluginLaunchProjects else File(workspaces.pluginLaunchRoot())
        val rawRoot = requireRuntime { projects() }
        val dedicated = if (profile.isChroot) requireRuntime {
            PluginLaunchDirectory.prepare(rawRoot, capture.id, capture.installRevision)
        } else null
        val root = dedicated?.directory ?: rawRoot.canonicalFile
        if (dedicated == null && (rawRoot != root || !root.isDirectory)) {
            throw PluginHostException("PLUGIN_RUNTIME_UNAVAILABLE", "A private native plugin launch root is required")
        }
        val rootIdentity = dedicated?.identity ?: PluginDependencyTarget.directoryIdentity(root)
        val pluginRoot = requireRuntime { if (profile.isChroot) installer.aicodeDir.absoluteFile else installer.aicodeDir.canonicalFile }
        val pluginRootIdentity = requireRuntime { PluginDependencyTarget.directoryIdentity(pluginRoot) }
        val installedIdentity = if (profile.isChroot) null else {
            if (!installer.isInstalledFor(profile)) throw ContainerNotInitializedException()
            val rawRootfs = installer.rootfsDirFor(profile)
            val rootfs = File(rawRootfs.parentFile.canonicalFile, rawRootfs.name)
            PluginDependencyTarget.rootfsIdentity(rootfs, if (profile.isBuiltin) ".installed" else ".installed_custom")
        }
        val fingerprint = PluginFiles.sha256(listOf(
            capture.id, capture.installRevision, capture.contentHash, capture.activationEpoch.toString(),
            sourceFingerprint, snapshot.selectedProfileId, snapshot.defaultContainerId,
            snapshot.selectionRevision.toString(), snapshot.configurationRevision.toString(),
            runtimeSnapshot.backend.id, runtimeSnapshot.backend.instanceId, runtimeSnapshot.backendSelectionRevision.toString(),
            runtimeSnapshot.useDefault.toString(), profile.toString(), root.path, rootIdentity,
            pluginRoot.path, pluginRootIdentity, installedIdentity.orEmpty()
        ).joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, fingerprint)
        fun verifySource() {
            capture.checkActive()
            checkSource()
            runtimeSnapshot.checkCurrent()
            try {
                dedicated?.checkCurrent?.invoke()
                if (projects() != rawRoot ||
                    (dedicated == null && PluginDependencyTarget.directoryIdentity(root) != rootIdentity) ||
                    installer.aicodeDir.canonicalFile != pluginRoot || PluginDependencyTarget.directoryIdentity(pluginRoot) != pluginRootIdentity) {
                    throw CancellationException("Plugin native launch source changed")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw CancellationException("Plugin native launch source changed", failure)
            }
            if (installedIdentity != null) {
                if (!installer.isInstalledFor(profile)) throw ContainerNotInitializedException()
                val rawRootfs = installer.rootfsDirFor(profile)
                val rootfs = File(rawRootfs.parentFile.canonicalFile, rawRootfs.name)
                if (PluginDependencyTarget.rootfsIdentity(rootfs, if (profile.isBuiltin) ".installed" else ".installed_custom") != installedIdentity) {
                    throw CancellationException("Plugin native container installation changed")
                }
            }
            checkSource()
            capture.checkActive()
        }
        verifySource()
        val runtime = if (profile.isChroot) requireRuntime {
            runtimeCommands.capture(profile, snapshot.configurationRevision, root.path, owner, fingerprint, ::verifySource)
        } else null
        verifySource()
        return PluginLaunchCapture(profile, root.path, owner, runtime, fingerprint, ::verifySource).also { it.checkCurrent() }
    }
}

private inline fun <T> requireRuntime(block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    if (failure is PluginCaptureException || failure is PluginHostException) throw failure
    throw PluginHostException("PLUGIN_RUNTIME_UNAVAILABLE", "The local plugin runtime is unavailable").apply { initCause(failure) }
}
