package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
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
        localRuntimeCapture?.checkCurrent()
        sourceCheck()
    }
}

@Singleton
class PluginLaunchCaptureFactory @Inject constructor(
    private val settings: ContainerSettingsRepository,
    private val workspaces: WorkspaceRepository,
    private val installer: ContainerInstaller,
    private val runtimeCommands: LocalRuntimeCommands
) {
    suspend fun capture(
        capture: PluginCapture,
        sourceFingerprint: String,
        checkSource: () -> Unit
    ): PluginLaunchCapture {
        capture.checkCurrent()
        checkSource()
        val snapshot = settings.captureProfileSnapshot()
        settings.checkProfileSnapshot(snapshot)
        checkSource()
        val profile = localProfile(snapshot)
        val rawRoot = workspaces.pluginLaunchRoot()
        val root = File(rawRoot).canonicalFile
        if (rawRoot != root.path || !root.isDirectory) {
            throw PluginHostException("PLUGIN_RUNTIME_UNAVAILABLE", "A private native plugin launch root is required")
        }
        val rootIdentity = PluginDependencyTarget.directoryIdentity(root)
        val pluginRoot = installer.aicodeDir.canonicalFile
        val pluginRootIdentity = PluginDependencyTarget.directoryIdentity(pluginRoot)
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
            profile.toString(), root.path, rootIdentity, pluginRoot.path, pluginRootIdentity, installedIdentity.orEmpty()
        ).joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, fingerprint)
        fun verifySource() {
            capture.checkActive()
            checkSource()
            settings.checkProfileSnapshot(snapshot)
            if (workspaces.pluginLaunchRoot() != rawRoot || PluginDependencyTarget.directoryIdentity(root) != rootIdentity ||
                installer.aicodeDir.canonicalFile != pluginRoot || PluginDependencyTarget.directoryIdentity(pluginRoot) != pluginRootIdentity) {
                throw CancellationException("Plugin native launch source changed")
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
        val runtime = if (profile.isChroot) runtimeCommands.capture(
            profile, snapshot.configurationRevision, root.path, owner, fingerprint, ::verifySource
        ) else null
        verifySource()
        return PluginLaunchCapture(profile, root.path, owner, runtime, fingerprint, ::verifySource).also { it.checkCurrent() }
    }

    private fun localProfile(snapshot: ContainerProfileSnapshot): ContainerProfile {
        val selected = snapshot.activeProfile
        val local = if (selected.mode == ExecutionMode.LOCAL_PROOT) {
            selected.takeIf { it.id == snapshot.selectedProfileId }
        } else {
            snapshot.profiles.firstOrNull { it.id == snapshot.defaultContainerId && it.mode == ExecutionMode.LOCAL_PROOT }
                ?: ContainerProfile.BUILTIN_ALPINE.takeIf { snapshot.defaultContainerId == ContainerProfile.BUILTIN_ID }
        } ?: throw PluginHostException("PLUGIN_RUNTIME_UNAVAILABLE", "An installed local plugin runtime must be selected")
        if (local.mode != ExecutionMode.LOCAL_PROOT) {
            throw PluginHostException("PLUGIN_RUNTIME_UNAVAILABLE", "A local plugin runtime is required")
        }
        return local.copy(extraBindings = local.extraBindings.toList(), extraArgs = local.extraArgs.toList(), env = local.env.toMap())
    }
}
