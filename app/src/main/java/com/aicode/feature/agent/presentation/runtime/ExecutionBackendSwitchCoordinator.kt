package com.aicode.feature.agent.presentation.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.terminal.domain.DelegatingTerminalSessionProvider
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

@Singleton
class ExecutionBackendSwitchCoordinator @Inject constructor(
    private val registry: ExecutionBackendRegistry,
    private val agents: AgentRunManager,
    private val terminals: DelegatingTerminalSessionProvider,
    private val modes: ExecutionModeHolder,
    private val settings: ContainerSettingsRepository
) {
    internal data class Request(
        val source: ExecutionBackendRegistry.Selection,
        val target: ExecutionBackendRegistry.Publication,
        val nativeMode: ExecutionMode,
        val modeRevision: Long,
        val profileRevision: Long,
        val configurationRevision: Long
    ) {
        val allowed: Boolean get() = when (target.backend.id) {
            ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID -> nativeMode == ExecutionMode.LOCAL_PROOT
            ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID -> nativeMode == ExecutionMode.REMOTE_SSH
            else -> !target.backend.id.startsWith("builtin:")
        }
    }

    internal data class Choices(val active: ExecutionBackendRegistry.Publication? = null, val targets: List<Request> = emptyList())

    internal val choices = combine(
        registry.snapshots, modes.mode, modes.modeSelectionRevisions,
        settings.activeProfileSelectionRevisions, settings.profileConfigurationRevisions
    ) { snapshot, mode, modeRevision, profileRevision, configurationRevision ->
        Choices(snapshot.selection.publication, snapshot.publications.map {
            Request(snapshot.selection, it, mode, modeRevision, profileRevision, configurationRevision)
        }.filter { it.allowed })
    }

    private val switches = Mutex()

    internal suspend fun select(request: Request) = withTimeout(SWITCH_TIMEOUT_MS) {
        val caller = currentCoroutineContext()
        val source = request.source
        val departing = source.publication
        val target = request.target
        check(request.allowed) { "Backend does not match the native execution mode" }
        switches.withLock {
            val change = registry.captureSwitch(target, source)
            val profile = settings.captureProfileSnapshot()
            if (profile.selectionRevision != request.profileRevision || profile.configurationRevision != request.configurationRevision) {
                throw CancellationException("Execution profile changed before backend switch")
            }
            fun checkEnvironment() {
                settings.checkProfileSnapshot(profile)
                if (modes.currentMode() != request.nativeMode || modes.modeSelectionRevision != request.modeRevision) {
                    throw CancellationException("Execution mode changed during backend switch")
                }
                caller.ensureActive()
            }
            fun checkCurrent() {
                change.checkCurrent()
                checkEnvironment()
            }
            checkCurrent()
            if (departing === target) return@withLock
            var committed = false
            fun commit() {
                change.commit(::checkEnvironment)
                committed = true
            }
            if (departing == null) {
                check(source.id == null) { "The departing backend is unavailable" }
                commit()
            } else agents.retireBackend(departing) {
                checkCurrent()
                terminals.closeForBackendSwitch(source, ::checkCurrent) { commit() }
            }
            check(committed) { "Backend cleanup did not commit the switch" }
            target.checkCurrent()
            checkEnvironment()
            val selected = registry.captureSelection()
            if (selected.publication !== target || selected.revision != source.revision + 1) {
                throw CancellationException("Execution backend switch was not committed")
            }
        }
    }

    private companion object {
        const val SWITCH_TIMEOUT_MS = 30_000L
    }
}
