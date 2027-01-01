package com.aicode.feature.agent.presentation.runtime

import android.app.PendingIntent
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.aicode.MainActivity
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.core.util.formatCostUsd
import com.aicode.core.util.toUserMessage
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.command.SlashCommandContext
import com.aicode.feature.agent.domain.command.SlashCommandRegistry
import com.aicode.feature.agent.domain.command.SlashCommandRegistry.ResolvedCommand
import com.aicode.feature.agent.domain.context.CompactionPhase
import com.aicode.feature.agent.domain.context.CompactionProgress
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.memory.ProjectProgressCollector
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.GoalStatus
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.recovery.*
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.SessionManagementException
import com.aicode.feature.agent.domain.session.SessionManagementFailure
import com.aicode.feature.agent.domain.session.SessionManagementSnapshot
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.domain.session.SessionExecutionGeneration
import com.aicode.feature.agent.domain.session.belongsToChatWorkspace
import com.aicode.feature.agent.domain.session.chatKey
import com.aicode.feature.agent.domain.session.isStoredChildOf
import com.aicode.feature.agent.domain.skill.Skill
import com.aicode.feature.agent.domain.subagent.AgentDefinition
import com.aicode.feature.agent.domain.subagent.SubAgentDigest
import com.aicode.feature.agent.domain.subagent.SubAgentDigester
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.subagent.SubAgentStopTarget
import com.aicode.feature.agent.domain.tool.plan.PlanApprovalDecision
import com.aicode.feature.agent.domain.tool.question.UserQuestionAnswer
import com.aicode.feature.agent.domain.tool.toTransportString
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.domain.workflow.CompactionFailureDetail
import com.aicode.feature.agent.domain.workflow.ToolPreviewImageCache
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.AgentUIState
import com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import com.aicode.feature.agent.presentation.COMPACTION_FAILURE_TOOL_NAME
import com.aicode.feature.agent.presentation.KeySwitchState
import com.aicode.feature.agent.presentation.LlmCallEvent
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.agent.presentation.QueuedRequest
import com.aicode.feature.agent.presentation.RetryState
import com.aicode.feature.agent.presentation.RequestQueueState
import com.aicode.feature.agent.presentation.RunningToolOutput
import com.aicode.feature.agent.presentation.SubAgentCardState
import com.aicode.feature.agent.presentation.SubAgentCardStatus
import com.aicode.feature.agent.presentation.WorkflowStatus
import com.aicode.feature.agent.presentation.component.RewindOption
import com.aicode.feature.agent.presentation.component.formatTokenCount
import com.aicode.feature.agent.presentation.component.toolRunningLabelRes
import com.aicode.feature.agent.presentation.hasVisibleContent
import com.aicode.feature.agent.presentation.notification.AgentApprovalNotificationManager
import com.aicode.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import com.aicode.feature.agent.presentation.notification.AgentLiveNotificationManager
import com.aicode.feature.agent.presentation.preview.PreparingToolPreviewSnapshot
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.agent.domain.tool.engineeringReads
import com.aicode.feature.agent.domain.tool.engineeringWrites
import com.aicode.feature.terminal.domain.TabFinishedEvent
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

sealed interface RewindContextUsage {
    class Calculating : RewindContextUsage
    data class Ready(
        val estimate: com.aicode.feature.agent.domain.workflow.ContextUsageEstimate,
        val workspaceRef: com.aicode.feature.workspace.domain.model.WorkspaceRef?,
        val workspacePath: String,
        val executionGeneration: Long
    ) : RewindContextUsage
}

@Singleton
class AgentRunManager internal constructor(
    dependencies: AgentRunDependencies,
    runtimeContext: CoroutineContext,
    private val initializationDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    @Inject
    constructor(dependencies: AgentRunDependencies) : this(dependencies, Dispatchers.Main.immediate, Dispatchers.IO)

    private val agentWorkflow = dependencies.agentWorkflow
    private val toolRegistry = dependencies.toolRegistry
    private val agentMessageDao = dependencies.agentMessageDao
    private val chatSessionDao = dependencies.chatSessionDao
    private val llmCallRecordDao = dependencies.llmCallRecordDao
    private val modelCostCalculator = dependencies.modelCostCalculator
    private val aiProviderRepository = dependencies.aiProviderRepository
    private val defaultModelSettingsRepository = dependencies.defaultModelSettingsRepository
    private val modelReasoningEffortRepository = dependencies.modelReasoningEffortRepository
    private val toolPermissionManager = dependencies.toolPermissionManager
    private val askUserQuestionManager = dependencies.askUserQuestionManager
    private val planApprovalManager = dependencies.planApprovalManager
    private val sessionUseCase = dependencies.sessionUseCase
    private val messagePersistenceUseCase = dependencies.messagePersistenceUseCase
    private val terminalSessionProvider = dependencies.terminalSessionProvider
    private val terminalSessionManager = dependencies.terminalSessionManager
    private val slashCommandRegistry = dependencies.slashCommandRegistry
    private val checkpointManager = dependencies.checkpointManager
    private val checkpointDao = dependencies.checkpointDao
    private val agentSoundSettings = dependencies.agentSoundSettings
    private val generalSettingsRepository = dependencies.generalSettingsRepository
    private val rootAccessSettingsRepository = dependencies.rootAccessSettingsRepository
    private val agentLiveNotificationManager = dependencies.agentLiveNotificationManager
    private val approvalNotificationSettings = dependencies.approvalNotificationSettings
    private val agentApprovalNotificationManager = dependencies.agentApprovalNotificationManager
    private val subAgentEventBus = dependencies.subAgentEventBus
    private val agentNotificationCenter = dependencies.agentNotificationCenter
    private val agentDefinitionRepository = dependencies.agentDefinitionRepository
    private val todoItemDao = dependencies.todoItemDao
    private val recoveryRepository = dependencies.recoveryRepository
    private val projectMemoryJournal = dependencies.projectMemoryJournal
    private val projectMemoryIdentityResolver = dependencies.projectMemoryIdentityResolver
    private val projectMemorySessionCoordinator = dependencies.projectMemorySessionCoordinator
    private val projectMemoryRuntimeBindings = dependencies.projectMemoryRuntimeBindings
    private val projectMemoryPathResolver = dependencies.projectMemoryPathResolver
    private val projectProgressTerminalTracker = dependencies.projectProgressTerminalTracker
    private val context = dependencies.context
    private val fileVersions = dependencies.fileVersions
    private val executionModeHolder = dependencies.executionModeHolder
    private val containerSettingsRepository = dependencies.containerSettingsRepository
    private val remoteSshConnection = dependencies.remoteSshConnection
    private val workspaceExecutionContextFactory = dependencies.workspaceExecutionContextFactory
    private val workspaceRepository = dependencies.workspaceRepository
    private val workflowRegistry = dependencies.workflowRegistry
    private val backendRegistry = dependencies.backendRegistry
    private val pluginManager = dependencies.pluginManager
    private val pluginGateway = dependencies.pluginGateway
    val availableWorkflows: StateFlow<List<com.aicode.feature.agent.domain.workflow.WorkflowDescriptor>> =
        workflowRegistry?.workflows ?: MutableStateFlow(emptyList())

    private data class RunSource(
        val mode: ExecutionMode,
        val modeRevision: Long,
        val profileRevision: Long,
        val remote: RemoteConnectionIdentity?,
        val backendSelection: ExecutionBackendRegistry.Selection? = null,
        val workspaceSelection: com.aicode.feature.workspace.data.repository.WorkspaceRepository.Selection? = null,
        val workspaceRef: com.aicode.feature.workspace.domain.model.WorkspaceRef? = null
    )
    private val queuedSources = mutableMapOf<String, RunSource>()

    private fun captureSource(): Result<RunSource> = runCatching {
        val modeRevision = executionModeHolder.modeSelectionRevision
        val profileRevision = containerSettingsRepository.activeProfileSelectionRevision
        val mode = executionModeHolder.currentMode()
        val selection = workspaceRepository?.selection?.value
        val ref = workspaceRepository?.currentWorkspaceRef()
        RunSource(mode, modeRevision, profileRevision,
            if (mode == ExecutionMode.REMOTE_SSH && ref?.backendKind != com.aicode.feature.workspace.domain.model.WorkspaceRef.BackendKind.PLUGIN)
                remoteSshConnection.captureIdentity() else null,
            backendRegistry?.captureSelection(), selection, ref).also(::checkSource)
    }

    private fun checkSource(source: RunSource) {
        if (executionModeHolder.currentMode() != source.mode || executionModeHolder.modeSelectionRevision != source.modeRevision ||
            containerSettingsRepository.activeProfileSelectionRevision != source.profileRevision) {
            throw CancellationException("Agent execution source changed")
        }
        source.remote?.let(remoteSshConnection::checkIdentity)
        val backend = source.backendSelection
        fun checkSelection() {
            if (backend != null && (backendRegistry?.selectionRevision != backend.revision ||
                    backendRegistry.activeBackendId.value != backend.id) ||
                source.workspaceSelection != null && workspaceRepository?.selection?.value !== source.workspaceSelection) {
                throw CancellationException("Agent workspace backend changed")
            }
        }
        checkSelection()
        if (backend?.id != null) {
            val publication = backend.publication ?: throw CancellationException("Agent backend is unavailable")
            publication.checkCurrent()
            checkSelection()
        }
    }

    private fun RunSource.matchesChat(session: ChatSessionEntity): Boolean {
        if (session.hasInvalidWorkspaceIdentity) return false
        val ref = workspaceRef ?: return session.workspaceRef == null
        if (!session.belongsToChatWorkspace(ref)) return false
        if (ref.backendKind != WorkspaceRef.BackendKind.NATIVE_LOCAL) return true
        val selected = workspaceSelection?.workspace ?: return false
        return mode == ExecutionMode.LOCAL_PROOT && selected.ref == ref && selected.path == session.workspacePath
    }

    private fun checkSessionSource(session: ChatSessionEntity, source: RunSource) {
        checkSource(source)
        if (!source.matchesChat(session)) {
            throw CancellationException("Session requires its bound workspace or explicit legacy association")
        }
    }

    private fun freezeCapture(capture: ProjectMemoryCapture, source: RunSource) =
        ProjectMemoryCapture(capture.identity, capture.channelGeneration) {
            checkSource(source)
            capture.assertCurrent()
            checkSource(source)
        }

    private val ownerJob = SupervisorJob(runtimeContext[Job])
    private val managerScope = CoroutineScope(runtimeContext.minusKey(Job) + ownerJob + CoroutineExceptionHandler { _, failure ->
        FileLogger.e(TAG, "Agent runtime operation failed", failure)
        _startupError.value = failure.toUserMessage(context)
    })
    private val started = AtomicBoolean(false)
    private val bootstrap = CompletableDeferred<Boolean>()
    private val _startupError = MutableStateFlow<String?>(null)
    val startupError: StateFlow<String?> = _startupError.asStateFlow()

    private val admissionLock = Any()
    private val backendJobFence = ExecutionBackendJobFence(admissionLock)

    // A request can already be creating a session or persisting its queue entry before a
    // session id is known. Register it before starting, then recheck at the handoff.
    private fun trackSource(job: Job, source: Result<RunSource>?): Boolean = synchronized(admissionLock) {
        val selected = source?.getOrNull()?.backendSelection ?: return@synchronized true
        val publication = selected.publication ?: return@synchronized selected.id == null
        backendRegistry?.selectionRevision == selected.revision && !publication.revoked &&
            backendJobFence.track(job, publication)
    }

    private fun startForSource(job: Job, source: Result<RunSource>?) {
        if (trackSource(job, source)) job.start() else job.cancel(CancellationException("Backend is switching"))
    }

    private val admissionOwners = mutableMapOf<String, Job>()
    private val pendingRequestRegistrations = mutableMapOf<String, Pair<Job, CompletableDeferred<Boolean>>>()
    private val rewindAdmissionGates = mutableMapOf<String, CompletableDeferred<Boolean>>()

    private fun finishRequestRegistration(sessionId: String, owner: Job, accepted: Boolean = true) = synchronized(admissionLock) {
        val pending = pendingRequestRegistrations[sessionId] ?: return@synchronized
        if (pending.first === owner || sessionJobs[sessionId] === owner && commandOwners[sessionId] === pending.first) {
            pendingRequestRegistrations.remove(sessionId)
            pending.second.complete(accepted)
        }
    }
    private data class AdmissionHandoff(val owner: Job, val retainOwner: Boolean)
    private val sessionJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val _activeRequestSessions = MutableStateFlow<Set<String>>(emptySet())
    val activeRequestSessions: StateFlow<Set<String>> = _activeRequestSessions.asStateFlow()

    private fun isSessionBusy(sessionId: String, spawn: SubAgentStopTarget? = null): Boolean = synchronized(admissionLock) {
        subAgentEventBus.pendingSpawn(sessionId) !== spawn ||
            sessionId in _stoppingSessions.value || !stopAllSettled.value ||
            admissionOwners[sessionId]?.isCompleted == false || sessionJobs[sessionId]?.isCompleted == false ||
            commandOwners[sessionId]?.isCompleted == false || compressionCommandOwners[sessionId]?.isCompleted == false ||
            localCommandJobs[sessionId].orEmpty().any { !it.isCompleted } ||
            sessionId in _recoveryBusySessions.value
    }

    private fun admitSession(
        sessionId: String,
        job: Job,
        source: Result<RunSource>,
        epoch: Long,
        handoff: AdmissionHandoff? = null,
        notificationSeqs: List<Long> = emptyList(),
        reserveRequestOrder: Boolean = false,
        queuedRequestId: String? = null,
        stopTarget: SubAgentStopTarget? = null,
        register: () -> Unit = {}
    ): Boolean = synchronized(admissionLock) {
        val occupied = if (handoff == null) isSessionBusy(sessionId, stopTarget?.takeIf { it.spawnId != null }) else
            admissionOwners[sessionId] !== handoff.owner || !handoff.owner.isActive ||
                handoff.retainOwner && (commandOwners[sessionId] !== handoff.owner || sessionJobs[sessionId]?.isCompleted == false)
        if (job.isCancelled || job.isCompleted || sessionId in managedSessions || sessionId in deletedSessionIds ||
            sessionId in _stoppingSessions.value || !stopAllSettled.value ||
            epoch != acceptanceEpoch || occupied || !trackSource(job, source)) {
            return@synchronized false
        }
        if (stopTarget != null && !subAgentEventBus.bindRequest(sessionId, job, stopTarget)) return@synchronized false
        if (handoff?.retainOwner != true) admissionOwners[sessionId] = job
        if (reserveRequestOrder) {
            val pending = pendingRequestRegistrations[sessionId]?.takeIf { it.first === handoff?.owner }?.second
                ?: stopTarget?.spawnRegistration ?: CompletableDeferred<Boolean>()
            pendingRequestRegistrations[sessionId] = (if (handoff?.retainOwner == true) handoff.owner else job) to pending
        }
        val drainFence = queueDrainFence(sessionId, source).copy(epoch = epoch)
        _rewindContextUsages.update { it - sessionId }
        register()
        if (sessionJobs[sessionId] === job || commandOwners[sessionId] === job) _activeRequestSessions.update { it + sessionId }
        job.invokeOnCompletion {
            val released = synchronized(admissionLock) {
                finishRequestRegistration(sessionId, job, accepted = stopTarget?.spawnId == null)
                if (sessionJobs[sessionId] === job) sessionJobs.remove(sessionId)
                if (commandOwners[sessionId] === job) {
                    commandOwners.remove(sessionId)
                    if (localCommandJobs[sessionId].orEmpty().none { !it.isCompleted }) _runningCommandSessions.update { it - sessionId }
                }
                if (compressionCommandOwners[sessionId] === job) compressionCommandOwners.remove(sessionId)
                if (admissionOwners[sessionId] === job) {
                    admissionOwners.remove(sessionId)
                    _activeRequestSessions.update { it - sessionId }
                    true
                } else false
            }
            if (released) managerScope.launch {
                // Cancellation can precede the lazy job body. Only an unclaimed QUEUED row may move to confirmation.
                if (queuedRequestId != null) recoveryRepository.awaitConfirmation(queuedRequestId)
                processNextInQueue(sessionId, drainFence)
                if (notificationSeqs.isEmpty() || agentNotificationCenter.peek(sessionId).none { it.seq in notificationSeqs }) {
                    flushPendingNotifications(sessionId, drainFence)
                }
            }
        }
        job.start()
        true
    }

    private fun rejectedAdmission(acceptance: RequestAcceptanceObserver?): Job {
        acceptance?.invoke(null)
        return Job().apply { cancel(CancellationException("Session is busy")) }
    }
    private val requestAcceptance = Mutex()
    private val managedSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val managementRevisions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val managementMutex = Mutex()
    private val pendingSessionEvents = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val managementEventConflicts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun withSessionEvent(sessionId: String?, action: suspend () -> Unit) {
        if (sessionId == null) return
        pendingSessionEvents[sessionId] = pendingSessionEvents.getOrDefault(sessionId, 0) + 1
        if (sessionId in managedSessions) managementEventConflicts.add(sessionId)
        try {
            action()
        } finally {
            val remaining = pendingSessionEvents.getValue(sessionId) - 1
            if (remaining == 0) pendingSessionEvents.remove(sessionId) else pendingSessionEvents[sessionId] = remaining
        }
    }

    private fun isSessionFenceCurrent(sessionId: String, revision: Long): Boolean =
        sessionId !in managedSessions && sessionId !in deletedSessionIds &&
            managementRevisions.getOrDefault(sessionId, 0) == revision

    private suspend fun requireSessionFence(
        sessionId: String, revision: Long, workspacePath: String? = null, generation: Long? = null
    ): ChatSessionEntity {
        if (!isSessionFenceCurrent(sessionId, revision)) throw CancellationException("Session management fence changed")
        val session = chatSessionDao.getById(sessionId) ?: throw CancellationException("Session no longer exists")
        if (session.hasInvalidWorkspaceIdentity) throw CancellationException("Session workspace identity is invalid")
        if (!isSessionFenceCurrent(sessionId, revision) || session.id != sessionId ||
            workspacePath != null && session.workspacePath != workspacePath ||
            generation != null && session.executionGeneration != generation ||
            session.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING) {
            throw CancellationException("Session execution identity changed")
        }
        return session
    }
    private val queueMutations = mutableMapOf<String, Int>()
    private val _savingQueueSessions = MutableStateFlow<Set<String>>(emptySet())
    internal val savingQueueSessions = _savingQueueSessions.asStateFlow()
    private val queueMutationRevisions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private data class QueueMutationFence(val epoch: Long, val revision: Long, val source: Result<RunSource>?)
    private data class QueueSubmissionFence(val source: Result<RunSource>, val epoch: Long, val managementRevision: Long)
    private val queueDrainFences = mutableMapOf<String, QueueMutationFence>()
    private val deferredQueueDrains = mutableMapOf<String, QueueMutationFence>()
    private val activeQueueDrainFences = mutableMapOf<String, Pair<Job, QueueMutationFence>>()
    private val notificationDispatch = Mutex()
    private val terminalDelivery = Mutex()
    private var pendingNotificationStops = 0
    private val stopAllSettled = MutableStateFlow(true)
    private var acceptanceEpoch = 0L
    private val activeRecoveryRuns = mutableMapOf<String, String>()
    private val recoveryCodec = Json { ignoreUnknownKeys = true }
    private val _recoveryBusySessions = MutableStateFlow<Set<String>>(emptySet())
    val recoveryBusySessions: StateFlow<Set<String>> = _recoveryBusySessions.asStateFlow()
    // One consumed run identity per request; bound process-local history and discard deleted sessions.
    private val _consumedRecoveryTargets = MutableStateFlow<Map<String, PendingRecoveryTarget>>(emptyMap())
    internal val consumedRecoveryTargets: StateFlow<Map<String, PendingRecoveryTarget>> = _consumedRecoveryTargets.asStateFlow()
    private fun consumeRecoveryTarget(target: PendingRecoveryTarget) {
        val retained = _consumedRecoveryTargets.value.filterValues {
            it.sessionId != target.sessionId || it.generation == target.generation
        } - target.requestId
        _consumedRecoveryTargets.value = (retained + (target.requestId to target.copy(unknownTools = emptySet())))
            .entries.toList().takeLast(512).associate { it.key to it.value }
    }

    val recovering: StateFlow<Boolean> = _recoveryBusySessions.map { it.isNotEmpty() }
        .stateIn(managerScope, SharingStarted.Eagerly, false)
    private val planRejectedSessions = mutableSetOf<String>()
    private val rejectedPlanRuns = mutableMapOf<String, String>()
    private val goalEmptyTurnCounts = mutableMapOf<String, Int>()

    private val _agentStates = MutableStateFlow<Map<String, AgentUIState>>(emptyMap())
    val agentStates: StateFlow<Map<String, AgentUIState>> = _agentStates.asStateFlow()
    private val _completedSessions = MutableStateFlow<Set<String>>(emptySet())
    val completedSessions: StateFlow<Set<String>> = _completedSessions.asStateFlow()
    private val _subAgentCards = MutableStateFlow<Map<String, SubAgentCardState>>(emptyMap())
    val subAgentCards: StateFlow<Map<String, SubAgentCardState>> = _subAgentCards.asStateFlow()
    private val _runningTools = MutableStateFlow<Map<String, Map<String, RunningToolOutput>>>(emptyMap())
    val runningTools: StateFlow<Map<String, Map<String, RunningToolOutput>>> = _runningTools.asStateFlow()
    private val _preparingTools = MutableStateFlow<Map<String, String>>(emptyMap())
    val preparingTools: StateFlow<Map<String, String>> = _preparingTools.asStateFlow()
    private val _compactingSessions = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val compactingSessions: StateFlow<Map<String, Boolean>> = _compactingSessions.asStateFlow()
    private data class CompactionOwner(val job: Job, val attemptId: String, val phase: CompactionPhase = CompactionPhase.PREPARING)
    private val compactionOwners = HashMap<String, CompactionOwner>()
    private val compressionCommandOwners = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val commandOwners = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val localCommandJobs = java.util.concurrent.ConcurrentHashMap<String, MutableSet<Job>>()
    private val _compactionProgress = MutableStateFlow<Map<String, CompactionProgress>>(emptyMap())
    val compactionProgress = _compactionProgress.asStateFlow()
    private val _contextUsages = MutableStateFlow<Map<String, AgentEvent.ContextUsage>>(emptyMap())
    val contextUsages: StateFlow<Map<String, AgentEvent.ContextUsage>> = _contextUsages.asStateFlow()
    private val _rewindContextUsages = MutableStateFlow<Map<String, RewindContextUsage>>(emptyMap())
    val rewindContextUsages = _rewindContextUsages.asStateFlow()

    fun clearContextUsage(sessionId: String) {
        _contextUsages.update { it - sessionId }
        _rewindContextUsages.update { it - sessionId }
    }
    private val _generationSpeeds = MutableStateFlow<Map<String, AgentEvent.GenerationSpeed>>(emptyMap())
    val generationSpeeds: StateFlow<Map<String, AgentEvent.GenerationSpeed>> = _generationSpeeds.asStateFlow()
    private val _statusGenerations = MutableStateFlow<Map<String, Long>>(emptyMap())
    val statusGenerations = _statusGenerations.asStateFlow()
    private fun advanceStatusGeneration(sessionId: String) = _statusGenerations.update {
        it + (sessionId to (it.getOrDefault(sessionId, 0L) + 1L))
    }
    private val assistantStreams = AssistantStreamStore()
    internal val assistantSnapshots = assistantStreams.snapshots
    internal fun acknowledgeRendered(frame: AssistantStream) = assistantStreams.acknowledge(frame)

    // 子会话摘要仍只消费正在输出的正文，不能把待 UI 交接的已落库消息算作新输出。
    val streamingTexts = assistantSnapshots.map { sessions ->
        sessions.mapNotNull { (sid, frames) -> frames.lastOrNull()?.takeIf { it.live }?.content?.let { sid to it } }.toMap()
    }.stateIn(managerScope, SharingStarted.Eagerly, emptyMap())
    private val _reasoningDurations = MutableStateFlow<Map<String, Long>>(emptyMap())
    val reasoningDurations: StateFlow<Map<String, Long>> = _reasoningDurations.asStateFlow()
    private val _requestQueueStates = MutableStateFlow<Map<String, RequestQueueState>>(emptyMap())
    val requestQueueStates: StateFlow<Map<String, RequestQueueState>> = _requestQueueStates.asStateFlow()
    private val _retryStates = MutableStateFlow<Map<String, RetryState?>>(emptyMap())
    val retryStates: StateFlow<Map<String, RetryState?>> = _retryStates.asStateFlow()
    private val _keySwitchStates = MutableStateFlow<Map<String, KeySwitchState?>>(emptyMap())
    val keySwitchStates: StateFlow<Map<String, KeySwitchState?>> = _keySwitchStates.asStateFlow()
    private val _llmCallEvents = MutableSharedFlow<LlmCallEvent>(extraBufferCapacity = 16)
    val llmCallEvents: SharedFlow<LlmCallEvent> = _llmCallEvents.asSharedFlow()
    private val _queuedRequests = MutableStateFlow<Map<String, List<QueuedRequest>>>(emptyMap())
    val queuedRequests: StateFlow<Map<String, List<QueuedRequest>>> = _queuedRequests.asStateFlow()
    private val _runningCommandSessions = MutableStateFlow<Set<String>>(emptySet())
    val runningCommandSessions: StateFlow<Set<String>> = _runningCommandSessions.asStateFlow()
    private val toolArgsByMsgId = mutableMapOf<String, String>()
    private val _preparingToolArguments = MutableStateFlow<Map<String, Map<String, PreparingToolPreviewSnapshot>>>(emptyMap())
    val preparingToolArguments: StateFlow<Map<String, Map<String, PreparingToolPreviewSnapshot>>> = _preparingToolArguments.asStateFlow()
    private val _toolExecutionStarts = MutableStateFlow<Map<String, Map<String, Long>>>(emptyMap())
    val toolExecutionStarts: StateFlow<Map<String, Map<String, Long>>> = _toolExecutionStarts.asStateFlow()
    private val turnStartedElapsed = mutableMapOf<String, Long>()
    private val externallyRecordedSubAgentStops = mutableSetOf<String>()
    private val _stoppingSessions = MutableStateFlow<Set<String>>(emptySet())
    val stoppingSessions: StateFlow<Set<String>> = _stoppingSessions.asStateFlow()
    private val deletedSessionIds = mutableSetOf<String>()
    private val _deletedSessions = MutableStateFlow<Set<String>>(emptySet())
    val deletedSessions: StateFlow<Set<String>> = _deletedSessions.asStateFlow()
    private val _subAgentWaitingSlots = MutableStateFlow<Set<String>>(emptySet())
    val subAgentWaitingSlots: StateFlow<Set<String>> = _subAgentWaitingSlots.asStateFlow()
    private val _resolvedSessions = MutableStateFlow<Map<String, String>>(emptyMap())
    val resolvedSessions: StateFlow<Map<String, String>> = _resolvedSessions.asStateFlow()

    val pendingToolPermission = toolPermissionManager.pendingRequest
    val awaitingPermissionSessionIds = toolPermissionManager.awaitingSessionIds
    val pendingUserQuestion = askUserQuestionManager.pendingQuestion
    val pendingPlanApproval = planApprovalManager.pendingPlan
    val awaitingPlanSessionIds = planApprovalManager.awaitingSessionIds
    val approvalSessionIds: StateFlow<Set<String>> = combine(
        awaitingPermissionSessionIds,
        pendingUserQuestion,
        awaitingPlanSessionIds
    ) { awaiting, question, plans ->
        buildSet {
            addAll(awaiting)
            addAll(plans)
            question?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }.stateIn(managerScope, SharingStarted.Eagerly, emptySet())

    fun start() {
        if (!started.compareAndSet(false, true)) return
        managerScope.launch {
            managerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                terminalSessionProvider.tabFinishedEvents.collect { event ->
                    consumeTerminalEvent(event)
                    terminalSessionProvider.pendingFinishedEvents().filter { it.deliveryId != event.deliveryId }
                        .forEach { consumeTerminalEvent(it) }
                }
            }
            managerScope.launch {
                if (awaitReady()) terminalSessionProvider.pendingFinishedEvents().forEach { consumeTerminalEvent(it) }
            }
            managerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                subAgentEventBus.events.collect { event ->
                    try {
                        consumeSubAgentEvent(event)
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        FileLogger.w(TAG, "Subagent event skipped: type=${event.type} error=${failure.javaClass.simpleName}")
                    } finally {
                        if (event.type == SubAgentEventType.SPAWNED) subAgentEventBus.releaseSpawn(event)
                    }
                }
            }
            managerScope.launch {
                rootAccessSettingsRepository.state.collect { state ->
                    if (!state.enabled) toolPermissionManager.rejectForTool("Root")
                }
            }
            managerScope.launch {
                approvalNotificationSettings.enabledFlow.collectLatest { enabled ->
                    if (!enabled) agentApprovalNotificationManager.dismiss()
                }
            }
            managerScope.launch {
                combine(
                    awaitingPermissionSessionIds,
                    askUserQuestionManager.pendingQuestion,
                    toolPermissionManager.pendingRequest,
                    planApprovalManager.awaitingSessionIds
                ) { awaiting, question, permission, plans ->
                    val labels = LinkedHashMap<String, Triple<Int, ApprovalKind, String?>>()
                    awaiting.forEach {
                        labels[it] = Triple(R.string.notification_approval_label_permission, ApprovalKind.PERMISSION,
                            permission?.takeIf { request -> request.sessionId == it }?.id)
                    }
                    question?.sessionId?.takeIf { it.isNotBlank() }?.let {
                        labels.putIfAbsent(it, Triple(R.string.notification_approval_label_question, ApprovalKind.QUESTION, null))
                    }
                    plans.forEach {
                        labels.putIfAbsent(it, Triple(R.string.plan_approval_waiting, ApprovalKind.PLAN, null))
                    }
                    labels
                }.collect { labels ->
                    if (!awaitReady()) return@collect
                    val pending = labels.mapNotNull { (sid, info) ->
                        val session = sessionUseCase.getSessionById(sid) ?: return@mapNotNull null
                        AgentApprovalNotificationManager.PendingApproval(
                            sessionId = sid,
                            sessionTitle = session.title.ifBlank { context.getString(R.string.chat_new_session_btn) },
                            label = context.getString(info.first),
                            kind = info.second,
                            requestId = info.third
                        )
                    }
                    agentApprovalNotificationManager.update(pending)
                }
            }
            managerScope.launch {
                combine(
                    _agentStates,
                    _runningTools,
                    _preparingTools,
                    _compactingSessions,
                    approvalSessionIds
                ) { states, tools, preparing, compacting, approvals ->
                    states.filterValues { it is AgentUIState.Loading || it is AgentUIState.Streaming }
                        .keys.associateWith { sid ->
                            val toolName = tools[sid]?.values?.lastOrNull()?.toolName?.takeIf { it.isNotBlank() }
                                ?: preparing[sid]
                            when {
                                sid in approvals -> context.getString(R.string.notification_approval_needed)
                                toolName != null -> context.getString(toolRunningLabelRes(toolName))
                                compacting[sid] == true -> context.getString(R.string.chat_compressing_context)
                                else -> context.getString(R.string.chat_status_thinking)
                            }
                        }
                }.distinctUntilChanged().collectLatest { statusMap ->
                    if (!awaitReady()) return@collectLatest
                    val running = statusMap.mapNotNull { (sid, label) ->
                        val session = sessionUseCase.getSessionById(sid) ?: return@mapNotNull null
                        if (session.parentId != null) return@mapNotNull null
                        AgentLiveNotificationManager.RunningSession(
                            sessionId = sid,
                            title = session.title.ifBlank { context.getString(R.string.chat_new_session_btn) },
                            statusLabel = label
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    agentLiveNotificationManager.update(running)
                }
            }
            try {
                withContext(initializationDispatcher) { sessionUseCase.initColdStartCleanup() }
                bootstrap.complete(true)
            } catch (cancelled: CancellationException) {
                bootstrap.complete(false)
                throw cancelled
            } catch (failure: Exception) {
                _startupError.value = failure.toUserMessage(context)
                FileLogger.e(TAG, "Agent runtime initialization failed", failure)
                bootstrap.complete(false)
            }
        }
    }

    internal suspend fun awaitReady(sessionId: String? = null): Boolean {
        start()
        val ready = bootstrap.await()
        if (!ready && sessionId != null) {
            setAgentState(sessionId, AgentUIState.Error(_startupError.value ?: context.getString(R.string.recovery_request_not_saved)))
        }
        return ready
    }

    internal suspend fun closeForTest() {
        ownerJob.cancelAndJoin()
    }

    fun isSessionRunning(sessionId: String): Boolean = sessionJobs[sessionId]?.isCompleted == false

    fun hasRunningSessions(ids: Set<String>): Boolean = ids.any { isSessionRunning(it) }

    fun resetIdle(sessionId: String) = managerScope.launch { setAgentState(sessionId, AgentUIState.Idle) }

    fun resetModelRuntime(sessionId: String) = managerScope.launch {
        agentWorkflow.discardCompactionCheckpoint(sessionId)
        clearContextUsage(sessionId)
        setGenerationSpeed(sessionId, null)
    }

    private fun setAgentState(sessionId: String, state: AgentUIState) {
        _agentStates.value = _agentStates.value + (sessionId to state)
    }

    private fun describeFailure(event: AgentEvent.Failed): String {
        val localized = when (event.reasonCode) {
            "refusal", "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII" -> context.getString(R.string.agent_stop_refusal)
            "model_context_window_exceeded" -> context.getString(R.string.agent_stop_context_exceeded)
            "input_budget_exceeded" -> context.getString(R.string.agent_input_budget_exceeded)
            "continuation_budget_exceeded" -> context.getString(R.string.recovery_continuation_limit)
            else -> null
        } ?: return event.error
        return if (event.error.isBlank()) localized else "$localized\n${event.error}"
    }

    private fun setRunningTool(sessionId: String, msgId: String, tool: RunningToolOutput) {
        val sessionTools = _runningTools.value[sessionId] ?: emptyMap()
        _runningTools.value = _runningTools.value + (sessionId to (sessionTools + (msgId to tool)))
    }

    private fun removeRunningTool(sessionId: String, msgId: String) {
        val sessionTools = _runningTools.value[sessionId] ?: return
        val updated = sessionTools - msgId
        _runningTools.value = if (updated.isEmpty()) _runningTools.value - sessionId
            else _runningTools.value + (sessionId to updated)
    }

    private fun setPreparingTool(sessionId: String, toolName: String?) {
        val current = _preparingTools.value
        if (toolName == null) {
            if (current.containsKey(sessionId)) _preparingTools.value = current - sessionId
        } else if (current[sessionId] != toolName) {
            _preparingTools.value = current + (sessionId to toolName)
        }
    }

    private fun setCompacting(sessionId: String, compacting: Boolean) {
        if (compacting) {
            _compactionProgress.value += sessionId to CompactionProgress()
            _compactingSessions.value += sessionId to true
        } else {
            compactionOwners.remove(sessionId)
            _compactionProgress.value -= sessionId
            _compactingSessions.value -= sessionId
        }
    }

    private fun acceptCompactionEvent(sessionId: String, owner: Job, event: AgentEvent): Boolean {
        if (sessionJobs[sessionId] !== owner || !owner.isActive || sessionId in managedSessions || sessionId in deletedSessionIds || sessionId in _stoppingSessions.value) return false
        if (event is AgentEvent.CompactionStarted) {
            advanceStatusGeneration(sessionId)
            compactionOwners[sessionId] = CompactionOwner(owner, event.attemptId)
            setCompacting(sessionId, true)
            return true
        }
        val attemptId = when (event) {
            is AgentEvent.CompactionProgress -> event.attemptId
            is AgentEvent.CompactionFinished -> event.attemptId
            is AgentEvent.CompactionFailed -> event.attemptId
            else -> return false
        }
        val active = compactionOwners[sessionId] ?: return false
        if (active.job !== owner || active.attemptId != attemptId) return false
        when (event) {
            is AgentEvent.CompactionProgress -> {
                if (active.phase in setOf(CompactionPhase.COMPLETED, CompactionPhase.UNCHANGED, CompactionPhase.FAILED, CompactionPhase.CANCELLED)) return false
                compactionOwners[sessionId] = active.copy(phase = event.progress.phase)
                val previous = _compactionProgress.value[sessionId]
                _compactionProgress.value += sessionId to event.progress.copy(
                    percent = maxOf(previous?.percent ?: 0, event.progress.percent),
                )
            }
            is AgentEvent.CompactionFinished -> {
                if (active.phase == CompactionPhase.COMPLETED) _contextUsages.value -= sessionId
                setCompacting(sessionId, false)
            }
            is AgentEvent.CompactionFailed -> setCompacting(sessionId, false)
            else -> return false
        }
        return true
    }

    private fun compactionFailureMessage(code: String, detail: CompactionFailureDetail? = null): String {
        val http = Regex("compaction_http_([45][0-9]{2})").matchEntire(code)?.groupValues?.get(1)?.toInt()
        val reason = when {
            detail != null && (http != null || code == "compaction_invalid_response") -> compactionDetailMessage(detail)
            http != null -> context.getString(when (http) {
                400, 422 -> R.string.compaction_error_bad_request
                401 -> R.string.compaction_error_authentication
                402 -> R.string.compaction_error_quota
                403 -> R.string.compaction_error_forbidden
                404 -> R.string.compaction_error_not_found
                408, 504, 524 -> R.string.compaction_error_timeout
                413 -> R.string.compaction_error_too_large
                429 -> R.string.compaction_error_rate_limit
                499 -> R.string.compaction_error_network
                in 400..499 -> R.string.compaction_error_request_rejected
                else -> R.string.compaction_error_service
            })
            else -> context.getString(when (code) {
                "compaction_total_timeout" -> R.string.compaction_error_total_timeout
                "compaction_first_chunk_timeout" -> R.string.compaction_error_first_content_timeout
                "compaction_idle_timeout" -> R.string.compaction_error_idle_timeout
                "compaction_no_final", "compaction_missing_stop" -> R.string.compaction_error_missing_terminal
                "compaction_timeout" -> R.string.compaction_error_timeout
                "compaction_io" -> R.string.compaction_error_network
                "compaction_upstream_interrupted" -> R.string.compaction_error_upstream_interrupted
                "compaction_ws_outcome_unknown" -> R.string.compaction_error_ws_unknown
                "compaction_truncated" -> R.string.compaction_error_truncated
                "compaction_attempt_limit", "compaction_block_limit", "compaction_budget_unreachable" -> R.string.compaction_error_budget
                "compaction_busy" -> R.string.compaction_error_busy
                else -> R.string.compaction_error_incomplete
            })
        }
        return if (http == null) reason else context.getString(R.string.compaction_error_http, http.toString(), reason)
    }

    private fun compactionDetailMessage(detail: CompactionFailureDetail): String = when (detail) {
        is CompactionFailureDetail.UnsupportedReasoningEffort -> {
            val reason = detail.rejected?.let { context.getString(R.string.compaction_error_unsupported_effort, it.apiValue) }
                ?: context.getString(R.string.compaction_error_unsupported_current_effort)
            if (detail.supported.isEmpty()) reason else context.getString(
                R.string.compaction_error_supported_efforts, reason, detail.supported.joinToString { it.apiValue }
            )
        }
        CompactionFailureDetail.ContentBlocked -> context.getString(R.string.compaction_error_content_blocked)
        CompactionFailureDetail.ContextLimit -> context.getString(R.string.compaction_error_context_limit)
        CompactionFailureDetail.ModelNotFound -> context.getString(R.string.compaction_error_model_not_found)
        CompactionFailureDetail.QuotaExceeded -> context.getString(R.string.compaction_error_quota)
    }

    private fun setGenerationSpeed(sessionId: String, speed: AgentEvent.GenerationSpeed?) {
        if (speed != null && speed.tokensPerSecond <= 0.0) return
        _generationSpeeds.value = if (speed == null) _generationSpeeds.value - sessionId
            else _generationSpeeds.value + (sessionId to speed)
    }

    private fun setRequestQueueState(sessionId: String, state: RequestQueueState?) {
        _requestQueueStates.update { current -> if (state == null) current - sessionId else current + (sessionId to state) }
    }

    private fun setRetryState(sessionId: String, state: RetryState?) {
        _retryStates.value = if (state == null) _retryStates.value - sessionId else _retryStates.value + (sessionId to state)
    }

    private fun setKeySwitchState(sessionId: String, state: KeySwitchState?) {
        _keySwitchStates.value = if (state == null) _keySwitchStates.value - sessionId else _keySwitchStates.value + (sessionId to state)
    }

    private fun protectJob(job: Job) {
        val owner = "agent:${UUID.randomUUID()}"
        TaskKeepaliveController.acquire(context, owner, cpu = true)
        job.invokeOnCompletion { TaskKeepaliveController.release(context, owner) }
    }

    private fun showAgentCompletedNotification(userRequest: String) {
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, AGENT_COMPLETE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(context.getString(R.string.agent_complete_notification_title))
            .setContentText(agentCompleteNotificationBody(userRequest))
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(AGENT_COMPLETE_NOTIFICATION_ID, notification)
        }.onFailure { FileLogger.e(TAG, "发送 agent 完成通知失败", it) }
    }

    private fun agentCompleteNotificationBody(userRequest: String): String {
        if (userRequest.startsWith(BACKGROUND_NOTIFICATION_PREFIX)) {
            val titles = TASK_NOTIFICATION_TITLE_REGEX.findAll(userRequest)
                .map { it.groupValues[1] }.filter { it.isNotBlank() }.toList()
            return when {
                titles.isEmpty() -> context.getString(R.string.agent_complete_notification_body)
                titles.size == 1 -> context.getString(R.string.agent_complete_notification_background_body, titles.first())
                else -> context.getString(R.string.agent_complete_notification_background_multi_body, titles.size)
            }
        }
        return userRequest.ifBlank { context.getString(R.string.agent_complete_notification_body) }
    }

    private fun markSubAgentRunning(subSessionId: String) {
        managerScope.launch {
            val session = runCatching { sessionUseCase.getSessionById(subSessionId) }.getOrNull()
            if (subSessionId !in subAgentEventBus.activeSubSessionIds.value) return@launch
            _subAgentCards.value = _subAgentCards.value + (
                subSessionId to SubAgentCardState(
                    subSessionId = subSessionId,
                    agentName = session?.subagentType?.takeIf { it.isNotBlank() && it != "subagent" },
                    title = session?.title.orEmpty(),
                    status = SubAgentCardStatus.RUNNING,
                    startedAt = System.currentTimeMillis()
                )
            )
        }
    }

    private fun markSubAgentFinished(
        subSessionId: String,
        status: SubAgentCardStatus,
        digest: SubAgentDigest? = null
    ) {
        val previous = _subAgentCards.value[subSessionId]
        val startedAt = previous?.startedAt ?: System.currentTimeMillis()
        _subAgentCards.value = _subAgentCards.value + (
            subSessionId to SubAgentCardState(
                subSessionId = subSessionId,
                agentName = previous?.agentName,
                title = previous?.title.orEmpty(),
                status = status,
                excerpt = digest?.excerpt ?: previous?.excerpt,
                changedFiles = digest?.changedFiles?.takeIf { it.isNotEmpty() } ?: previous?.changedFiles.orEmpty(),
                elapsedMs = System.currentTimeMillis() - startedAt,
                startedAt = startedAt
            )
        )
        if (_subAgentCards.value.size > MAX_SUBAGENT_CARDS) {
            _subAgentCards.value = _subAgentCards.value.entries.sortedByDescending { it.value.startedAt }
                .take(MAX_SUBAGENT_CARDS).associate { it.key to it.value }
        }
    }

    private suspend fun consumeSubAgentEvent(event: SubAgentEvent) {
        val id = event.subSessionId
        if (!awaitReady(id) || !isCurrentSubAgentEvent(event)) return
        when (event.type) {
            SubAgentEventType.SPAWNED -> spawnSubAgentWorkflow(event)
            SubAgentEventType.STOPPED, SubAgentEventType.INTERRUPTED -> {
                if (event.stoppedByParent) {
                    if (!subAgentEventBus.ownsStop(event)) return
                    markSubAgentFinished(id, SubAgentCardStatus.STOPPED)
                    subAgentEventBus.release(id)
                    stopAgentSession(id, queueAlreadyFenced = true)
                    return
                }
                if (event.runId == null || activeRecoveryRuns[id] == event.runId) {
                    if (sessionJobs[id]?.isCompleted == false) externallyRecordedSubAgentStops.add(id)
                    val queueAlreadyFenced = event.type == SubAgentEventType.STOPPED && event.runId != null &&
                        event.eventId == "terminal-${event.runId}" && rejectedPlanRuns[id] == event.runId
                    stopAgentSession(id, queueAlreadyFenced)
                }
                enqueueSubAgentNotification(event)
            }
            SubAgentEventType.DELETED -> {
                markSubAgentFinished(id, SubAgentCardStatus.STOPPED)
                clearSessionRuntimeState(id)
            }
            SubAgentEventType.COMPLETED, SubAgentEventType.FAILED -> enqueueSubAgentNotification(event)
            SubAgentEventType.MESSAGE_FROM_PARENT -> deliverMessageToSubAgent(event)
            SubAgentEventType.MESSAGE_FROM_SUB -> deliverMessageToParent(event)
            SubAgentEventType.STARTED, SubAgentEventType.INSTRUCTION_CANCELLED -> Unit
        }
    }

    private suspend fun isCurrentSubAgentEvent(event: SubAgentEvent): Boolean {
        val parent = sessionUseCase.getSessionById(event.parentSessionId) ?: return false
        if (event.parentGeneration != null && parent.executionGeneration != event.parentGeneration) return false
        val child = sessionUseCase.getSessionById(event.subSessionId)
        return if (child == null) event.type == SubAgentEventType.DELETED
        else child.isStoredChildOf(parent) && (event.generation == null || child.executionGeneration == event.generation)
    }

    private suspend fun spawnSubAgentWorkflow(event: SubAgentEvent) {
        val parentSession = sessionUseCase.getSessionById(event.parentSessionId)
        if (parentSession == null) {
            FileLogger.w(TAG, "子代理父会话不存在: ${event.parentSessionId}")
            return
        }
        if (sessionUseCase.getSessionById(event.subSessionId) == null) {
            FileLogger.w(TAG, "子代理会话已被删除，跳过启动: ${event.subSessionId}")
            return
        }
        if (sessionJobs[event.subSessionId]?.isCompleted == false || subAgentEventBus.spawnTarget(event) == null) return
        markSubAgentRunning(event.subSessionId)
        executeAgentRequestStream(
            request = event.detail,
            projectRoot = parentSession.workspacePath,
            targetSessionId = event.subSessionId,
            skipTitleUpdate = true,
            expectedSubAgentEvent = event
        )
    }

    private fun enqueueSubAgentNotification(event: SubAgentEvent) {
        managerScope.launch {
            val title = sessionUseCase.getSessionById(event.subSessionId)?.title ?: "子代理"
            val digest = if (event.type == SubAgentEventType.COMPLETED) {
                withContext(Dispatchers.IO) {
                    runCatching { SubAgentDigester.digestRun(
                        agentMessageDao.getMessagesBySessionOnce(event.subSessionId), event.sourceMessageId, event.runMessageIds
                    ) }.onFailure { FileLogger.w(TAG, "子代理结果摘要提取失败: ${event.subSessionId}", it) }.getOrNull()
                }
            } else null
            if (!isCurrentSubAgentEvent(event)) return@launch
            markSubAgentFinished(
                subSessionId = event.subSessionId,
                status = when (event.type) {
                    SubAgentEventType.FAILED -> SubAgentCardStatus.FAILED
                    SubAgentEventType.COMPLETED -> SubAgentCardStatus.COMPLETED
                    else -> SubAgentCardStatus.STOPPED
                },
                digest = digest
            )
            notifyParentSubAgentFinished(
                parentSessionId = event.parentSessionId,
                subSessionId = event.subSessionId,
                title = title,
                outcome = when (event.type) {
                    SubAgentEventType.FAILED -> NotificationOutcome.FAILED
                    SubAgentEventType.COMPLETED -> NotificationOutcome.COMPLETED
                    else -> NotificationOutcome.STOPPED
                },
                detail = event.detail.takeIf { it.isNotBlank() && event.type != SubAgentEventType.COMPLETED },
                resultExcerpt = digest?.excerpt,
                changedFiles = digest?.changedFiles.orEmpty(),
                eventId = event.eventId,
                generation = event.parentGeneration
            )
        }
    }

    private suspend fun deliverMessageToSubAgent(event: SubAgentEvent) {
        val senderTitle = sessionUseCase.getSessionById(event.parentSessionId)?.title ?: "主会话"
        deliverAgentMessage(event.subSessionId, event.parentSessionId, senderTitle, event.detail,
            fromParent = true, eventId = event.eventId, generation = event.generation)
    }

    private suspend fun deliverMessageToParent(event: SubAgentEvent) {
        val senderTitle = sessionUseCase.getSessionById(event.subSessionId)?.title ?: "子代理"
        deliverAgentMessage(event.parentSessionId, event.subSessionId, senderTitle, event.detail,
            fromParent = false, eventId = event.eventId, generation = event.parentGeneration)
    }

    private suspend fun deliverAgentMessage(
        recipientSessionId: String,
        senderSessionId: String,
        senderTitle: String,
        message: String,
        fromParent: Boolean,
        eventId: String,
        generation: Long?
    ) {
        if (message.isBlank()) return
        if (sessionUseCase.getSessionById(recipientSessionId) == null) return
        val item = PendingNotification(
            kind = AgentNotificationKind.AGENT_MESSAGE,
            sourceId = senderSessionId,
            title = senderTitle,
            outcome = NotificationOutcome.COMPLETED,
            message = message,
            fromParent = fromParent,
            eventId = eventId
        )
        deliverSystemEvent(recipientSessionId, item, generation)
    }

    private suspend fun notifyParentSubAgentFinished(
        parentSessionId: String,
        subSessionId: String,
        title: String,
        outcome: NotificationOutcome,
        detail: String?,
        resultExcerpt: String? = null,
        changedFiles: List<String> = emptyList(),
        eventId: String = UUID.randomUUID().toString(),
        generation: Long? = null
    ) {
        val item = PendingNotification(
            kind = AgentNotificationKind.SUBAGENT,
            sourceId = subSessionId,
            title = title,
            outcome = outcome,
            detail = detail,
            resultExcerpt = resultExcerpt,
            changedFiles = changedFiles,
            eventId = eventId
        )
        deliverSystemEvent(parentSessionId, item, generation)
    }

    private suspend fun consumeTerminalEvent(event: TabFinishedEvent) {
        if (event.sourceSessionId == null) {
            terminalSessionProvider.acknowledgeFinishedEvent(event)
            return
        }
        withSessionEvent(event.sourceSessionId) {
            terminalDelivery.withLock {
                if (!awaitReady(event.sourceSessionId)) return@withLock
                val session = sessionUseCase.getSessionById(event.sourceSessionId)
                if (session == null || (event.executionGeneration?.let { it != session.executionGeneration } ?: (session.executionGeneration != 0L))) {
                    terminalSessionProvider.acknowledgeFinishedEvent(event)
                    return@withLock
                }
                withContext(Dispatchers.IO) {
                    projectProgressTerminalTracker.finished(event.sourceSessionId, event.tabId, event.exitCode.takeIf { event.exitKnown },
                        event.sourceMode, event.channelGeneration)
                }
                val profile = event.localProfileId ?: session.workspaceRef?.profileId
                if (profile == null || profile == workspaceRepository?.currentWorkspaceRef()?.profileId) {
                    handleBackgroundCommandFinished(event)
                }
                terminalSessionProvider.acknowledgeFinishedEvent(event)
            }
        }
    }

    private suspend fun handleBackgroundCommandFinished(event: TabFinishedEvent) {
        val sessionId = event.sourceSessionId ?: return
        FileLogger.d(TAG, "handleBgFinished: eventSid=$sessionId jobPending=${sessionJobs[sessionId]?.isCompleted == false} state=${_agentStates.value[sessionId]}")
        val session = sessionUseCase.getSessionById(sessionId) ?: return
        val generation = event.executionGeneration ?: 0L.takeIf { session.executionGeneration == 0L } ?: return
        if (generation != session.executionGeneration) return
        deliverSystemEvent(sessionId, event.toPendingNotification(), generation)
    }

    private suspend fun deliverSystemEvent(sessionId: String, item: PendingNotification, generation: Long? = null) =
        withSessionEvent(sessionId) {
            val drainFence = queueDrainFence(sessionId).let {
                if (it.source != null) it else queueDrainFence(sessionId, captureSource())
            }
            if (!awaitReady(sessionId)) return@withSessionEvent
            val session = sessionUseCase.getSessionById(sessionId) ?: return@withSessionEvent
            val expectedGeneration = generation ?: 0L.takeIf { session.executionGeneration == 0L } ?: return@withSessionEvent
            if (expectedGeneration != session.executionGeneration) return@withSessionEvent
            if (agentNotificationCenter.enqueue(sessionId, item, expectedGeneration) <= 0) return@withSessionEvent
            flushPendingNotifications(sessionId, drainFence)
        }

    private fun TabFinishedEvent.toPendingNotification() = PendingNotification(
        kind = AgentNotificationKind.BACKGROUND_TASK,
        sourceId = tabId,
        title = title,
        outcome = when {
            !exitKnown -> NotificationOutcome.UNKNOWN
            exitCode == 0 -> NotificationOutcome.COMPLETED
            else -> NotificationOutcome.FAILED
        },
        command = command,
        exitCode = exitCode.takeIf { exitKnown },
        tailOutput = if (historyError == null) tailOutput else {
            val status = if (exitKnown) "this command exit status was observed" else "this command exit status is unknown"
            listOf("Task history could not be saved; $status.", tailOutput.orEmpty())
                .joinToString("\n")
        },
        eventId = deliveryId,
        localProfileId = localProfileId
    )

    private fun flushPendingNotifications(sessionId: String, drainFence: QueueMutationFence) {
        val dispatch = managerScope.launch(start = CoroutineStart.LAZY) {
            if (!awaitReady(sessionId)) return@launch
            notificationDispatch.withLock {
                if (pendingNotificationStops > 0 || sessionId in managedSessions || sessionId in deletedSessionIds || sessionId in planRejectedSessions || sessionId in _stoppingSessions.value) return@withLock
                val permit = pendingQueueDrain(sessionId, drainFence) ?: return@withLock
                if (!recoveryRepository.canDispatch(sessionId)) return@withLock
                if (!canStartRecovery(sessionId) || sessionId in _recoveryBusySessions.value ||
                    !_queuedRequests.value[sessionId].isNullOrEmpty()) {
                    deferQueueDrain(sessionId, permit)
                    return@withLock
                }
                val pending = recoveryRepository.unboundNotifications(sessionId, agentNotificationCenter.peek(sessionId))
                val session = if (pending.isEmpty()) null else sessionUseCase.getSessionById(sessionId)
                val source = permit.source?.getOrThrow() ?: return@withLock
                val profile = source.workspaceRef?.profileId
                val original = session?.workspaceRef?.profileId
                val items = pending.filter { it.matchesProfile(profile, original) }
                if (items.isEmpty()) {
                    if (_queuedRequests.value[sessionId].isNullOrEmpty()) consumeQueueDrain(sessionId)
                    return@withLock
                }
                if (session == null || !source.matchesChat(session)) return@withLock
                val root = session.workspacePath
                val payload = withContext(Dispatchers.Default) { AgentNotificationFormatter.buildBoundedPayload(items, root) }
                    ?: return@withLock
                synchronized(admissionLock) {
                    val currentPermit = pendingQueueDrain(sessionId, permit) ?: return@withLock
                    if (!canStartRecovery(sessionId) || sessionId in _recoveryBusySessions.value ||
                        !_queuedRequests.value[sessionId].isNullOrEmpty()) {
                        deferQueueDrain(sessionId, currentPermit)
                        return@withLock
                    }
                    consumeQueueDrain(sessionId)
                    executeAgentRequestStream(
                        request = payload.request,
                        modelRequest = payload.modelRequest,
                        projectRoot = root,
                        targetSessionId = sessionId,
                        notificationSeqs = payload.notificationSeqs
                    )
                }
            }
        }
        startForSource(dispatch, drainFence.source)
    }

    private fun canStartRecovery(sessionId: String, reservation: Job? = null): Boolean {
        val ownsReservation = reservation != null && synchronized(admissionLock) {
            admissionOwners[sessionId] === reservation && reservation.isActive
        }
        return sessionId !in managedSessions && sessionId !in deletedSessionIds && sessionId !in _stoppingSessions.value &&
            (ownsReservation || sessionId !in queueMutations && !isSessionBusy(sessionId)) &&
            sessionId !in _runningCommandSessions.value && sessionId !in _compactingSessions.value
    }

    fun continueRecovery(scope: RecoveryScope, targets: List<PendingRecoveryTarget>, unknownToolsVerified: Boolean = false) {
        if (!unknownToolsVerified && targets.any { it.unknownTools.isNotEmpty() }) return
        val source = captureSource()
        runRecoveryBatch(scope, targets.filter { canStartRecovery(it.sessionId) }, source, reserve = true) { target, epoch, reservation ->
            resumePendingRecovery(scope, target, source, epoch, unknownToolsVerified, requireNotNull(reservation))
        }
    }

    fun abandonRecovery(scope: RecoveryScope, targets: List<PendingRecoveryTarget>) {
        runRecoveryBatch(scope, targets, captureSource()) { target, _, _ ->
            if (recoveryRepository.abandonPending(scope, target, agentNotificationCenter,
                    context.getString(R.string.subagent_interaction_instruction_cancelled))) {
                consumeRecoveryTarget(target)
                val queue = _queuedRequests.value[target.sessionId].orEmpty()
                val removed = queue.filter { it.recoveryRequestId == target.requestId }
                if (removed.isNotEmpty()) {
                    queuedSources.remove(target.requestId)
                    _queuedRequests.value += target.sessionId to (queue - removed.toSet())
                }
            }
        }
    }

    private fun runRecoveryBatch(
        scope: RecoveryScope,
        targets: List<PendingRecoveryTarget>,
        source: Result<RunSource>,
        reserve: Boolean = false,
        action: suspend (PendingRecoveryTarget, Long, Job?) -> Unit
    ) { synchronized(admissionLock) {
        val batch = targets.distinctBy { it.sessionId }.sortedBy { it.sessionId != scope.sessionId }
        val sessions = batch.mapTo(mutableSetOf()) { it.sessionId }
        if (sessions.isEmpty() || sessions.any { it in managedSessions || it in _recoveryBusySessions.value }) return
        val epoch = acceptanceEpoch
        val drainFences = sessions.associateWith { queueDrainFence(it, source) }
        val managementFences = sessions.associateWith { managementRevisions.getOrDefault(it, 0) }
        val reservations = if (reserve) sessions.associateWith { Job(ownerJob) } else emptyMap()
        if (reserve && sessions.any { !canStartRecovery(it) }) {
            reservations.values.forEach { it.cancel() }
            return@synchronized
        }
        reservations.forEach { (sid, reservation) ->
            val ticket = batch.first { it.sessionId == sid }
            if (!admitSession(sid, reservation, source, epoch, stopTarget = SubAgentStopTarget(ticket.requestId))) {
                reservations.values.forEach { it.cancel() }
                return@synchronized
            }
        }
        _recoveryBusySessions.update { it + sessions }
        var entered = false
        val batchJob = managerScope.launch(start = CoroutineStart.LAZY) {
            entered = true
            var ready = false
            try {
                if (!awaitReady(scope.sessionId)) return@launch
                ready = true
                stopAllSettled.first { it }
                for (target in batch) {
                    if (epoch != acceptanceEpoch || !isSessionFenceCurrent(target.sessionId, managementFences.getValue(target.sessionId)) ||
                        scope.sessionId in managedSessions || scope.sessionId in deletedSessionIds) break
                    try {
                        val reservation = reservations[target.sessionId]
                        if (reservation == null) action(target, epoch, null)
                        else withContext(reservation) { action(target, epoch, reservation) }
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                    } catch (failure: Exception) {
                        FileLogger.w(TAG, "Recovery action failed for session ${target.sessionId}", failure)
                        if (epoch == acceptanceEpoch && isSessionFenceCurrent(target.sessionId, managementFences.getValue(target.sessionId)) &&
                            canStartRecovery(target.sessionId, reservations[target.sessionId])) {
                            setAgentState(target.sessionId, AgentUIState.Error(context.getString(R.string.recovery_continue_failed)))
                        }
                    }
                }
            } finally {
                reservations.values.forEach { it.complete() }
                _recoveryBusySessions.update { it - sessions }
                if (ready && stopAllSettled.value) {
                    for (target in batch) {
                        if (!recoveryRepository.isInScope(scope, target)) continue
                        val drainFence = drainFences.getValue(target.sessionId)
                        processNextInQueue(target.sessionId, drainFence)
                        flushPendingNotifications(target.sessionId, drainFence)
                    }
                }
            }
        }
        batchJob.invokeOnCompletion {
            if (!entered) {
                reservations.values.forEach { it.complete() }
                _recoveryBusySessions.update { it - sessions }
            }
        }
        startForSource(batchJob, source)
    } }

    private suspend fun resumePendingRecovery(
        scope: RecoveryScope,
        target: PendingRecoveryTarget,
        source: Result<RunSource>,
        epoch: Long,
        unknownToolsVerified: Boolean,
        reservation: Job
    ) {
        val sessionId = target.sessionId
        val drainFence = queueDrainFence(sessionId, source)
        var claimed: RecoveryRun? = null
        var releasedHold: String? = null
        var handedOff = false
        val stopTarget = subAgentEventBus.stopTarget(sessionId)
        try {
            if (!canStartRecovery(sessionId, reservation) || stopTarget.stopped) return
            val fixedSource = source.getOrThrow()
            checkSource(fixedSource)
            val item = recoveryRepository.observePending(sessionId).first()
                .firstOrNull { it.request.id == target.requestId } ?: return
            val payload = item.payload
            if (scope.workspacePath != payload.projectRoot || item.pendingTarget() != target) return
            val capturedEnvironment = projectMemoryIdentityResolver.capture(payload.projectRoot)?.let { freezeCapture(it, fixedSource) } ?: return
            val environment = recoveryCodec.encodeToString(capturedEnvironment.identity)
            if (environment != item.request.environment) return
            suspend fun assertScopeCurrent() {
                capturedEnvironment.assertCurrent()
                if (!recoveryRepository.isInScope(scope, target)) throw CancellationException("Recovery scope changed")
            }
            val capture = if (sessionId == scope.sessionId) capturedEnvironment else ProjectMemoryCapture(
                capturedEnvironment.identity, capturedEnvironment.channelGeneration, ::assertScopeCurrent
            )
            assertScopeCurrent()
            if (epoch != acceptanceEpoch || !canStartRecovery(sessionId, reservation) || stopTarget.stopped) return
            val run = withContext(NonCancellable) {
                recoveryRepository.claimPending(scope, target, environment, unknownToolsVerified)?.also {
                    claimed = it
                    stopTarget.runId = it.id
                    releasedHold = item.holdReason
                }
            } ?: return
            currentCoroutineContext().ensureActive()
            if (stopTarget.stopped) return
            consumeRecoveryTarget(target)
            val images = messagePersistenceUseCase.loadAttachmentImages(payload.inputAttachments)
            assertScopeCurrent()
            if (epoch != acceptanceEpoch || scope.sessionId in deletedSessionIds || !canStartRecovery(sessionId, reservation)) return
            val interruptedResults = (item.unknownTools + item.pendingTools).distinctBy { it.toolCallId }.map { tool ->
                val unknown = tool.status in setOf(RecoveryToolStatus.UNKNOWN, RecoveryToolStatus.STARTED)
                val text = if (unknown) "Execution outcome unknown after interruption. Do not replay this call; verify current state first."
                    else "This tool call was not executed before interruption. No previous approval is restored."
                AgentMessageEntity(
                    id = "tool_${tool.toolCallId}", sessionId = sessionId, role = MessageRole.TOOL.name,
                    content = com.aicode.feature.agent.domain.tool.ToolResult.Error(text, if (unknown) "RESULT_UNKNOWN" else "NOT_EXECUTED").toTransportString(),
                    timestamp = messagePersistenceUseCase.nextTimestamp(), toolCallId = tool.toolCallId, toolName = tool.toolName, isError = true
                )
            }
            if (interruptedResults.isNotEmpty()) {
                if (!recoveryRepository.commitScopedToolResults(scope, target, run.id, interruptedResults)) return
                messagePersistenceUseCase.invalidateHistory(sessionId)
            }
            val resume = run.resumeSnapshot?.let { it.stage != RecoveryStage.NOT_STARTED || it.inputMessageExists } == true
            assertScopeCurrent()
            if (epoch != acceptanceEpoch || scope.sessionId in deletedSessionIds || !canStartRecovery(sessionId, reservation)) return
            val childEvent = if (sessionId != scope.sessionId) SubAgentEvent(
                subSessionId = sessionId, parentSessionId = scope.sessionId, type = SubAgentEventType.STARTED,
                generation = target.generation, parentGeneration = scope.generation
            ) else null
            val execution = executeAdmittedRequest(
                request = if (resume) context.getString(R.string.recovery_continue_request) else payload.request,
                modelRequest = payload.modelRequest, currentFile = payload.currentFile, selectedCode = payload.selectedCode,
                projectRoot = payload.projectRoot, inputImages = images, inputAttachments = payload.inputAttachments,
                targetSessionId = sessionId, isAutoTrigger = false, persistUserMessage = true, skipTitleUpdate = childEvent != null,
                subAgentInstructionId = payload.subAgentInstructionId, acceptedRecoveryRun = run, acceptedCapture = capture,
                resuming = resume, notificationSeqs = payload.notificationSeqs, expectedSubAgentEvent = childEvent,
                allowSlashCommand = !resume &&
                    (payload.origin == RecoveryOrigin.USER || payload.origin == RecoveryOrigin.COMMAND) &&
                    !payload.isAutoTrigger && payload.persistUserMessage &&
                    payload.subAgentInstructionId == null && payload.notificationSeqs.isEmpty(),
                handoff = AdmissionHandoff(reservation, retainOwner = false),
                onAdmitted = { handedOff = true }
            )
            // The job can exit before entering the workflow's cleanup block. Finish only if this run still owns the row.
            execution.invokeOnCompletion {
                managerScope.launch {
                    if (recoveryRepository.finish(run.id, RecoveryStatus.INTERRUPTED, releasedHold) && recoveryRepository.isInScope(scope, target)) {
                        processNextInQueue(sessionId, drainFence)
                        flushPendingNotifications(sessionId, drainFence)
                    }
                }
            }
        } finally {
            if (!handedOff) withContext(NonCancellable + Dispatchers.IO) {
                claimed?.let { runCatching {
                    if (stopTarget.stopped) recoveryRepository.finish(it.id, RecoveryStatus.ABANDONED, releasedHold)
                    else recoveryRepository.finish(it.id, RecoveryStatus.INTERRUPTED, releasedHold)
                } }
            }
        }
    }

    private fun recoveryPayload(
        request: String, modelRequest: String, currentFile: String?, selectedCode: String?, projectRoot: String,
        inputAttachments: List<AgentAttachment>, isAutoTrigger: Boolean, persistUserMessage: Boolean, subAgentInstructionId: String?
    ) = RecoveryRequestPayload(request, projectRoot, modelRequest, currentFile, selectedCode, inputAttachments,
        when {
            subAgentInstructionId != null -> RecoveryOrigin.CARD
            isAutoTrigger && !persistUserMessage -> RecoveryOrigin.GOAL
            isAutoTrigger -> RecoveryOrigin.NOTIFICATION
            request.trimStart().startsWith('/') -> RecoveryOrigin.COMMAND
            else -> RecoveryOrigin.USER
        }, isAutoTrigger, persistUserMessage, subAgentInstructionId)

    private fun queueDrainFence(sessionId: String, source: Result<RunSource>? = null): QueueMutationFence {
        val ownerSource = activeQueueDrainFences[sessionId]?.takeIf {
            !it.first.isCompleted && (sessionJobs[sessionId] === it.first || commandOwners[sessionId] === it.first)
        }?.second?.source
        val acceptedSource = source ?: ownerSource ?: _queuedRequests.value[sessionId]?.firstOrNull()?.let {
            queuedSources[it.recoveryRequestId ?: it.id]
        }?.let { Result.success(it) }
        return QueueMutationFence(acceptanceEpoch, queueMutationRevisions.getOrDefault(sessionId, 0), acceptedSource)
    }

    private fun rememberQueueDrainFence(sessionId: String, owner: Job, source: Result<RunSource>, epoch: Long): QueueMutationFence =
        queueDrainFence(sessionId, source).copy(epoch = epoch).also {
            activeQueueDrainFences[sessionId] = owner to it
            owner.invokeOnCompletion { managerScope.launch { releaseQueueDrainFence(sessionId, owner) } }
        }

    private fun releaseQueueDrainFence(sessionId: String, owner: Job) {
        if (activeQueueDrainFences[sessionId]?.first === owner) activeQueueDrainFences.remove(sessionId)
    }

    private fun beginQueueMutation(sessionId: String, source: Result<RunSource>? = null): QueueMutationFence {
        queueMutations[sessionId] = queueMutations.getOrDefault(sessionId, 0) + 1
        _savingQueueSessions.update { it + sessionId }
        return queueDrainFence(sessionId, source)
    }

    private fun markPlanRejected(sessionId: String, runId: String?) {
        planRejectedSessions.add(sessionId)
        if (runId == null || rejectedPlanRuns[sessionId] != runId) {
            queueMutationRevisions[sessionId] = queueMutationRevisions.getOrDefault(sessionId, 0) + 1
            if (runId != null) rejectedPlanRuns[sessionId] = runId
        }
    }

    private fun canPublishQueueMutation(sessionId: String): Boolean = sessionId !in managedSessions && sessionId !in deletedSessionIds

    private fun isQueueMetadataCurrent(sessionId: String, fence: QueueMutationFence): Boolean =
        fence.epoch == acceptanceEpoch && canPublishQueueMutation(sessionId) &&
            fence.revision == queueMutationRevisions.getOrDefault(sessionId, 0)

    private fun isQueueMutationCurrent(sessionId: String, fence: QueueMutationFence): Boolean =
        isQueueMetadataCurrent(sessionId, fence) && fence.source?.let {
            runCatching { checkSource(it.getOrThrow()) }.isSuccess
        } == true

    private fun isQueueDrainCurrent(sessionId: String, fence: QueueMutationFence): Boolean =
        sessionId !in managedSessions && sessionId !in deletedSessionIds && sessionId !in planRejectedSessions && sessionId !in _stoppingSessions.value &&
            fence.revision == queueMutationRevisions.getOrDefault(sessionId, 0) && fence.source?.let {
                runCatching { checkSource(it.getOrThrow()) }.isSuccess
            } == true

    private fun pendingQueueDrain(sessionId: String, signal: QueueMutationFence): QueueMutationFence? {
        if (sessionId in managedSessions || sessionId in deletedSessionIds || sessionId in planRejectedSessions || sessionId in _stoppingSessions.value) return null
        queueDrainFences[sessionId]?.let {
            if (isQueueDrainCurrent(sessionId, it)) return it
            queueDrainFences.remove(sessionId)
        }
        deferredQueueDrains[sessionId]?.let {
            if (isQueueDrainCurrent(sessionId, it)) return it
            deferredQueueDrains.remove(sessionId)
        }
        return signal.takeIf { isQueueDrainCurrent(sessionId, it) }
    }

    private fun consumeQueueDrain(sessionId: String) {
        queueDrainFences.remove(sessionId)
        deferredQueueDrains.remove(sessionId)
    }

    private fun deferQueueDrain(sessionId: String, fence: QueueMutationFence) {
        if (isQueueDrainCurrent(sessionId, fence)) deferredQueueDrains[sessionId] = fence
    }

    private fun finishQueueMutation(sessionId: String, fence: QueueMutationFence) {
        if (isQueueMutationCurrent(sessionId, fence)) queueDrainFences[sessionId] = fence
        val remaining = queueMutations.getValue(sessionId) - 1
        if (remaining == 0) {
            queueMutations.remove(sessionId)
            try {
                pendingQueueDrain(sessionId, fence)?.let {
                    processNextInQueue(sessionId, it)
                    flushPendingNotifications(sessionId, it)
                }
            } finally {
                if (sessionId !in queueMutations) _savingQueueSessions.update { it - sessionId }
            }
        } else queueMutations[sessionId] = remaining
    }

    private class RequestAcceptanceObserver(private val callback: (String?) -> Unit) : (String?) -> Unit {
        private val settled = AtomicBoolean(false)
        private var owner: Job? = null

        override fun invoke(sessionId: String?) {
            if (settled.compareAndSet(false, true)) runCatching { callback(sessionId) }
        }

        @Synchronized
        fun observe(job: Job) {
            owner = job
            job.invokeOnCompletion {
                synchronized(this) {
                    if (owner === job) invoke(null)
                }
            }
        }
    }

    private inline fun <T> withRequestAcceptance(
        noinline onAcceptance: ((String?) -> Unit)?,
        dispatch: (RequestAcceptanceObserver?) -> T
    ): T {
        val acceptance = onAcceptance?.let { it as? RequestAcceptanceObserver ?: RequestAcceptanceObserver(it) }
        try {
            return dispatch(acceptance)
        } catch (failure: Throwable) {
            acceptance?.invoke(null)
            throw failure
        }
    }

    fun enqueueAgentRequest(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String,
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        isAutoTrigger: Boolean = false,
        persistUserMessage: Boolean = true,
        targetSessionId: String?,
        subAgentInstructionId: String? = null,
        onAcceptance: ((String?) -> Unit)? = null
    ): Unit = enqueueCapturedRequest(request, modelRequest, currentFile, selectedCode, projectRoot, inputImages,
        inputAttachments, isAutoTrigger, persistUserMessage, targetSessionId, subAgentInstructionId, onAcceptance)

    private fun enqueueCapturedRequest(
        request: String,
        modelRequest: String,
        currentFile: String?,
        selectedCode: String?,
        projectRoot: String,
        inputImages: List<AgentImage>,
        inputAttachments: List<AgentAttachment>,
        isAutoTrigger: Boolean,
        persistUserMessage: Boolean,
        targetSessionId: String?,
        subAgentInstructionId: String?,
        onAcceptance: ((String?) -> Unit)?,
        submission: QueueSubmissionFence? = null
    ): Unit = withRequestAcceptance(onAcceptance) { acceptance -> synchronized(admissionLock) {
        val images = inputImages.map { it.copy() }
        val attachments = inputAttachments.map { it.copy() }
        val source = submission?.source ?: captureSource()
        val sid = targetSessionId
        if (submission != null && (submission.epoch != acceptanceEpoch || sid == null ||
                !isSessionFenceCurrent(sid, submission.managementRevision) ||
                runCatching { checkSource(source.getOrThrow()) }.isFailure)) {
            acceptance?.invoke(null)
            return@withRequestAcceptance
        }
        if (sid != null && (sid in managedSessions || sid in deletedSessionIds)) {
            acceptance?.invoke(null)
            return@withRequestAcceptance
        }
        if (!isAutoTrigger && sid != null) planRejectedSessions.remove(sid)
        val pendingSpawn = sid?.let(subAgentEventBus::pendingSpawn)
        val isCurrentRunning = sid != null &&
            (pendingSpawn != null || isSessionBusy(sid) || sid in _runningCommandSessions.value || sid in _stoppingSessions.value ||
                sid in _recoveryBusySessions.value || sid in queueMutations || !_queuedRequests.value[sid].isNullOrEmpty())
        if (isCurrentRunning) {
            val queueSessionId = requireNotNull(sid)
            val epoch = submission?.epoch ?: acceptanceEpoch
            val initialFence = queueDrainFence(queueSessionId, source).copy(epoch = epoch)
            val registration = pendingSpawn?.spawnRegistration ?: pendingRequestRegistrations[queueSessionId]?.second
            val rewindAdmission = rewindAdmissionGates[queueSessionId]
            val submissionJob = managerScope.launch(start = CoroutineStart.LAZY) {
                beginQueueMutation(queueSessionId, source)
                val fence = initialFence
                fun isSubmissionCurrent(): Boolean = isQueueMutationCurrent(queueSessionId, fence) &&
                    (submission == null || isSessionFenceCurrent(queueSessionId, submission.managementRevision))
                var acceptedId: String? = null
                var queued = false
                try {
                    if (!awaitReady(queueSessionId)) return@launch
                    stopAllSettled.first { it }
                    if (rewindAdmission?.await() == false) return@launch
                    if (registration?.await() == false || pendingSpawn?.stopped == true) return@launch
                    requestAcceptance.withLock {
                        if (!isSubmissionCurrent()) return@withLock
                        val entity = sessionUseCase.getSessionById(queueSessionId) ?: return@withLock
                        if (!isSubmissionCurrent() || entity.workspacePath != projectRoot ||
                            entity.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING) return@withLock
                        val fixedSource = source.getOrThrow()
                        checkSessionSource(entity, fixedSource)
                        val capture = projectMemoryIdentityResolver.capture(entity.workspacePath)?.let { freezeCapture(it, fixedSource) } ?: return@withLock
                        capture.assertCurrent()
                        if (!isSubmissionCurrent()) return@withLock
                        if (!isAutoTrigger) {
                            planRejectedSessions.remove(queueSessionId)
                            recoveryRepository.clearExplicitHold(queueSessionId)
                        }
                        if (!isSubmissionCurrent()) return@withLock
                        val requestId = UUID.randomUUID().toString()
                        acceptedId = requestId
                        val accepted = recoveryRepository.enqueue(queueSessionId,
                            recoveryPayload(request, modelRequest, currentFile, selectedCode, entity.workspacePath,
                                attachments, isAutoTrigger, persistUserMessage, subAgentInstructionId),
                            recoveryCodec.encodeToString(capture.identity), requestId = requestId)
                        if (!isSubmissionCurrent()) {
                            recoveryRepository.abandon(accepted.id)
                            return@withLock
                        }
                        capture.assertCurrent()
                        if (!isSubmissionCurrent()) {
                            recoveryRepository.abandon(accepted.id)
                            return@withLock
                        }
                        currentCoroutineContext().ensureActive()
                        val req = QueuedRequest(
                            id = accepted.id,
                            request = request,
                            modelRequest = modelRequest,
                            currentFile = currentFile,
                            selectedCode = selectedCode,
                            projectRoot = entity.workspacePath,
                            inputImages = images,
                            inputAttachments = attachments,
                            isAutoTrigger = isAutoTrigger,
                            persistUserMessage = persistUserMessage,
                            subAgentInstructionId = subAgentInstructionId,
                            recoveryRequestId = accepted.id
                        )
                        val currentList = _queuedRequests.value[queueSessionId] ?: emptyList()
                        queuedSources[accepted.id] = fixedSource
                        _queuedRequests.value += queueSessionId to (currentList + req)
                        queued = true
                        acceptance?.invoke(queueSessionId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (isSubmissionCurrent() && queueSessionId !in _activeRequestSessions.value) {
                        setAgentState(queueSessionId, AgentUIState.Error(context.getString(R.string.recovery_request_not_saved)))
                    }
                } finally {
                    try {
                        if (!queued) withContext(NonCancellable + Dispatchers.IO) {
                            acceptedId?.let { recoveryRepository.awaitConfirmation(it) }
                        }
                    } finally {
                        finishQueueMutation(queueSessionId, fence)
                    }
                }
            }
            acceptance?.observe(submissionJob)
            startForSource(submissionJob, source)
        } else {
            executeAdmittedRequest(
                request = request,
                modelRequest = modelRequest,
                currentFile = currentFile,
                selectedCode = selectedCode,
                projectRoot = projectRoot,
                inputImages = images,
                inputAttachments = attachments,
                targetSessionId = sid,
                isAutoTrigger = isAutoTrigger,
                persistUserMessage = persistUserMessage,
                subAgentInstructionId = subAgentInstructionId,
                onAcceptance = acceptance,
                enqueueIfResolvedBusy = sid == null
            )
        }
        Unit
    } }

    fun removeQueuedRequest(sessionId: String, id: String) = managerScope.launch {
        val fence = beginQueueMutation(sessionId)
        try {
            if (!awaitReady(sessionId)) return@launch
            requestAcceptance.withLock {
                if (!isQueueMetadataCurrent(sessionId, fence)) return@withLock
                val queue = _queuedRequests.value[sessionId] ?: return@withLock
                val removed = queue.firstOrNull { it.id == id } ?: return@withLock
                removed.recoveryRequestId?.let { recoveryRepository.abandon(it) }
                if (!canPublishQueueMutation(sessionId)) return@withLock
                val current = _queuedRequests.value[sessionId] ?: return@withLock
                queuedSources.remove(removed.recoveryRequestId ?: removed.id)
                _queuedRequests.value += sessionId to current.filterNot { it.id == id }
                if (isQueueMetadataCurrent(sessionId, fence)) recordCancelledSubAgentInstructions(sessionId, listOf(removed))
            }
        } finally {
            finishQueueMutation(sessionId, fence)
        }
    }

    private fun recordCancelledSubAgentInstructions(sessionId: String, requests: List<QueuedRequest>) {
        val instructionIds = requests.mapNotNull { it.subAgentInstructionId }
        if (instructionIds.isEmpty()) return
        managerScope.launch {
            val parentId = sessionUseCase.getSessionById(sessionId)?.parentId ?: return@launch
            instructionIds.forEach { instructionId ->
                runCatching {
                    subAgentEventBus.recordForDisplay(SubAgentEvent(
                        sessionId, parentId, SubAgentEventType.INSTRUCTION_CANCELLED,
                        context.getString(R.string.subagent_interaction_instruction_cancelled), instructionId = instructionId
                    ))
                }.onFailure { FileLogger.w(TAG, "Could not record cancelled subagent instruction", it) }
            }
        }
    }

    fun moveQueuedRequest(sessionId: String, fromIndex: Int, toIndex: Int) = managerScope.launch {
        val fence = beginQueueMutation(sessionId)
        try {
            if (!awaitReady(sessionId)) return@launch
            requestAcceptance.withLock {
                if (!isQueueMetadataCurrent(sessionId, fence)) return@withLock
                val queue = _queuedRequests.value[sessionId] ?: return@withLock
                if (fromIndex !in queue.indices || toIndex !in queue.indices || fromIndex == toIndex) return@withLock
                val reordered = queue.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
                val ids = reordered.mapNotNull { it.recoveryRequestId }
                if (ids.size == reordered.size && !recoveryRepository.reorderQueued(sessionId, ids)) return@withLock
                if (!canPublishQueueMutation(sessionId)) return@withLock
                val current = _queuedRequests.value[sessionId] ?: return@withLock
                val order = reordered.mapIndexed { index, request -> request.id to index }.toMap()
                _queuedRequests.value += sessionId to current.sortedBy { order[it.id] ?: Int.MAX_VALUE }
            }
        } finally {
            finishQueueMutation(sessionId, fence)
        }
    }

    fun updateQueuedRequest(sessionId: String, id: String, newText: String) = managerScope.launch {
        val fence = beginQueueMutation(sessionId)
        try {
            if (!awaitReady(sessionId)) return@launch
            val text = newText.trim()
            if (text.isEmpty()) return@launch
            requestAcceptance.withLock {
                if (!isQueueMetadataCurrent(sessionId, fence)) return@withLock
                val queue = _queuedRequests.value[sessionId] ?: return@withLock
                val old = queue.firstOrNull { it.id == id && it.subAgentInstructionId == null } ?: return@withLock
                val updated = old.copy(request = text, modelRequest = syncQueuedModelRequest(old, text))
                val requestId = old.recoveryRequestId
                if (requestId != null && !recoveryRepository.updateQueued(requestId,
                        recoveryPayload(updated.request, updated.modelRequest, updated.currentFile, updated.selectedCode,
                            updated.projectRoot, updated.inputAttachments, updated.isAutoTrigger, updated.persistUserMessage, updated.subAgentInstructionId))) return@withLock
                if (!canPublishQueueMutation(sessionId)) return@withLock
                val current = _queuedRequests.value[sessionId] ?: return@withLock
                _queuedRequests.value += sessionId to current.map { if (it == old) updated else it }
            }
        } finally {
            finishQueueMutation(sessionId, fence)
        }
    }

    private fun syncQueuedModelRequest(req: QueuedRequest, newText: String): String {
        if (req.modelRequest == req.request) return newText
        val prefix = req.request.trimEnd()
        return if (req.modelRequest.startsWith(prefix)) newText.trimEnd() + req.modelRequest.removePrefix(prefix) else newText
    }

    fun interjectQueuedRequest(sessionId: String, id: String) = managerScope.launch {
        val source = _queuedRequests.value[sessionId]?.firstOrNull { it.id == id }?.let {
            queuedSources[it.recoveryRequestId ?: it.id]
        }?.let { Result.success(it) }
        val fence = beginQueueMutation(sessionId, source)
        try {
            if (!awaitReady(sessionId)) return@launch
            requestAcceptance.withLock {
                if (!isQueueMutationCurrent(sessionId, fence)) return@withLock
                val queue = _queuedRequests.value[sessionId] ?: return@withLock
                val req = queue.firstOrNull { it.id == id } ?: return@withLock
                if (req.subAgentInstructionId != null) return@withLock
                queuedSources[req.recoveryRequestId ?: req.id]?.let(::checkSource)
                val session = sessionUseCase.getSessionById(sessionId) ?: return@withLock
                if (!isQueueMutationCurrent(sessionId, fence)) return@withLock
                val requestId = req.recoveryRequestId ?: return@withLock
                val seq = recoveryRepository.interject(requestId, sessionId, session.executionGeneration, agentNotificationCenter)
                if (seq <= 0) return@withLock
                if (canPublishQueueMutation(sessionId)) {
                    queuedSources.remove(requestId)
                    _queuedRequests.update { all -> all + (sessionId to all[sessionId].orEmpty().filterNot { it.id == id }) }
                }
                if (isQueueMutationCurrent(sessionId, fence)) planRejectedSessions.remove(sessionId)
                else if (!canPublishQueueMutation(sessionId) || fence.revision != queueMutationRevisions.getOrDefault(sessionId, 0)) {
                    agentNotificationCenter.discard(sessionId, listOf(seq))
                }
            }
        } finally {
            finishQueueMutation(sessionId, fence)
        }
    }

    private fun processNextInQueue(sessionId: String, drainFence: QueueMutationFence) { synchronized(admissionLock) {
        if (sessionId in managedSessions || sessionId in planRejectedSessions || sessionId in _stoppingSessions.value || sessionId in deletedSessionIds) return
        val permit = pendingQueueDrain(sessionId, drainFence) ?: return
        if (sessionId in queueMutations || isSessionBusy(sessionId) || sessionId in _runningCommandSessions.value ||
            sessionId in _recoveryBusySessions.value) {
            deferQueueDrain(sessionId, permit)
            return
        }
        val queue = _queuedRequests.value[sessionId] ?: return
        val next = queue.firstOrNull() ?: return
        val dispatchSource = queuedSources[next.recoveryRequestId ?: next.id]
        executeAdmittedRequest(
            request = next.request,
            modelRequest = next.modelRequest,
            currentFile = next.currentFile,
            selectedCode = next.selectedCode,
            projectRoot = next.projectRoot,
            inputImages = next.inputImages,
            inputAttachments = next.inputAttachments,
            targetSessionId = sessionId,
            isAutoTrigger = next.isAutoTrigger,
            persistUserMessage = next.persistUserMessage,
            subAgentInstructionId = next.subAgentInstructionId,
            recoveryRequestId = next.recoveryRequestId,
            onAdmitted = {
                _queuedRequests.update { all ->
                    all + (sessionId to all[sessionId].orEmpty().filterNot { it.id == next.id })
                }
                queuedSources.remove(next.recoveryRequestId ?: next.id)
                if (dispatchSource == null || runCatching { checkSource(dispatchSource) }.isSuccess) consumeQueueDrain(sessionId)
            }
        )
    } }

    private fun runResolvedCommand(
        resolved: ResolvedCommand,
        input: String,
        sessionId: String,
        workspacePath: String,
        currentFile: String?,
        selectedCode: String?,
        acceptedSource: Result<RunSource>,
        acceptedRecoveryRun: RecoveryRun? = null,
        acceptedCapture: ProjectMemoryCapture? = null,
        recoveryRequestId: String? = null,
        acceptance: RequestAcceptanceObserver? = null,
        handoff: AdmissionHandoff? = null,
        onAdmitted: (() -> Unit)? = null
    ): Job {
        if (sessionId in managedSessions || sessionId in deletedSessionIds) {
            acceptance?.invoke(null)
            return Job().apply { cancel(CancellationException("Session is being managed")) }
        }
        val revision = managementRevisions.getOrDefault(sessionId, 0)
        val compress = resolved is ResolvedCommand.Action && resolved.name == "compress"
        val epoch = acceptanceEpoch
        val job = managerScope.launch(start = CoroutineStart.LAZY) {
            val owner = requireNotNull(coroutineContext[Job])
            val queueDrainFence = rememberQueueDrainFence(sessionId, owner, acceptedSource, epoch)
            protectJob(owner)
            var outcome = RecoveryStatus.INTERRUPTED
            var recoveryRun = acceptedRecoveryRun
            var delegated: Job? = null
            var commandCompaction: Job? = null
            var compactionOutcome: RecoveryStatus? = null
            var managementBinding: ChatSessionEntity? = null
            var managementBindingCaptured = false
            fun checkCommandOwner(allowStopping: Boolean = false) {
                if (epoch != acceptanceEpoch || !isSessionFenceCurrent(sessionId, revision) || commandOwners[sessionId] !== owner || !owner.isActive ||
                    sessionId in deletedSessionIds || (!allowStopping && sessionId in _stoppingSessions.value)) {
                    throw CancellationException("Command owner changed")
                }
            }
            suspend fun checkManagementOwner() {
                checkCommandOwner(allowStopping = true)
                val current = chatSessionDao.getById(sessionId)
                checkCommandOwner(allowStopping = true)
                if (current != null && (current.id != sessionId || current.workspacePath != workspacePath ||
                        current.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING ||
                        acceptedRecoveryRun != null && current.executionGeneration != acceptedRecoveryRun.generation)) {
                    throw CancellationException("Command session execution identity changed")
                }
                current?.let { checkSessionSource(it, acceptedSource.getOrThrow()) }
                if (!managementBindingCaptured) {
                    if (current == null && (workspaceRepository != null || acceptance != null || acceptedRecoveryRun != null || recoveryRequestId != null)) {
                        throw CancellationException("Command session no longer exists")
                    }
                    managementBinding = current
                    managementBindingCaptured = true
                } else if ((current == null) != (managementBinding == null) ||
                    current != null && current.executionGeneration != managementBinding?.executionGeneration) {
                    throw CancellationException("Command session execution identity changed")
                }
            }
            suspend fun checkAcceptanceOwner() {
                if (acceptance == null) return
                currentCoroutineContext().ensureActive()
                checkCommandOwner()
                if (compress && compressionCommandOwners[sessionId] !== owner) {
                    throw CancellationException("Compression command owner changed")
                }
            }
            suspend fun checkCommandState() {
                checkManagementOwner()
                checkAcceptanceOwner()
            }
            try {
                if (!awaitReady(sessionId)) return@launch
                stopAllSettled.first { it }
                checkCommandOwner(allowStopping = true)
                checkCommandState()
                val acceptanceSession = if (acceptance == null) null else {
                    val session = sessionUseCase.getSessionById(sessionId) ?: return@launch
                    checkCommandState()
                    if (session.id != sessionId || session.workspacePath != workspacePath) return@launch
                    session
                }
                val source = acceptedSource.getOrThrow()
                checkSource(source)
                val sourceCapture = (acceptedCapture ?: projectMemoryIdentityResolver.capture(workspacePath))
                    ?.let { freezeCapture(it, source) } ?: return@launch
                checkCommandState()
                val capture = ProjectMemoryCapture(sourceCapture.identity, sourceCapture.channelGeneration) {
                    checkManagementOwner()
                    sourceCapture.assertCurrent()
                    checkManagementOwner()
                }
                capture.assertCurrent()
                checkCommandState()
                val acceptedId = acceptedRecoveryRun?.requestId ?: recoveryRequestId
                val accepted = acceptedId?.let { recoveryRepository.request(it) ?: return@launch }
                checkCommandState()
                if (accepted != null) {
                    val session = sessionUseCase.getSessionById(sessionId) ?: return@launch
                    checkCommandState()
                    if (session.id != sessionId || accepted.sessionId != sessionId || accepted.generation != session.executionGeneration ||
                        session.workspacePath != workspacePath ||
                        accepted.environment != recoveryCodec.encodeToString(capture.identity)) {
                        throw CancellationException("Recovery command environment changed")
                    }
                    checkCommandOwner(allowStopping = true)
                    capture.assertCurrent()
                    checkCommandState()
                    if (recoveryRun == null) withContext(NonCancellable) {
                        recoveryRun = recoveryRepository.claim(accepted.id, accepted.environment)
                    }
                    checkCommandState()
                    val run = recoveryRun ?: return@launch
                    if (run.requestId != accepted.id || run.sessionId != sessionId || run.generation != accepted.generation ||
                        !recoveryRepository.isCurrent(run.id)) return@launch
                    checkCommandState()
                }
                checkCommandOwner(allowStopping = true)
                capture.assertCurrent()
                checkCommandState()
                val inputId = accepted?.inputMessageId ?: UUID.randomUUID().toString()
                // 压缩命令和失败提示仅用于界面与对账，不能改变重试时的原文指纹。
                messagePersistenceUseCase.persist(sessionId, MessageRole.USER, input, id = inputId,
                    isContextExcluded = compress, requireSession = compress, recoveryRunId = recoveryRun?.id)
                checkCommandState()
                sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
                checkCommandState()
                if (compress && (compressionCommandOwners[sessionId] !== owner || !owner.isActive ||
                        sessionId in deletedSessionIds || sessionId in _stoppingSessions.value)) return@launch
                checkCommandOwner(allowStopping = true)
                capture.assertCurrent()
                checkCommandState()
                if (acceptance != null) {
                    val session = sessionUseCase.getSessionById(sessionId) ?: return@launch
                    checkCommandState()
                    checkSource(source)
                    checkCommandState()
                    if (session.id != sessionId || session.workspacePath != workspacePath ||
                        session.executionGeneration != acceptanceSession?.executionGeneration) return@launch
                    acceptance(sessionId)
                }
                kotlinx.coroutines.coroutineScope {
                    val invocationScope = this
                    suspend fun delegate(prompt: String) {
                        checkCommandOwner()
                        capture.assertCurrent()
                        check(delegated == null) { "Command already delegated" }
                        if (acceptedId == null) {
                            recoveryRepository.clearExplicitHold(sessionId)
                            capture.assertCurrent()
                            planRejectedSessions.remove(sessionId)
                        }
                        val execution = executeAdmittedRequest(prompt, currentFile = currentFile, selectedCode = selectedCode,
                            projectRoot = workspacePath, targetSessionId = sessionId, isAutoTrigger = true,
                            acceptedRecoveryRun = recoveryRun, acceptedCapture = capture,
                            handoff = AdmissionHandoff(owner, retainOwner = true))
                        delegated = execution
                        execution.join()
                    }
                    val invocation = object : SlashCommandContext {
                        override fun compactCurrentSession() {
                            checkCommandOwner()
                            if (sessionId in _stoppingSessions.value) return
                            val compaction = startContextCompaction(sessionId, true, workspacePath, currentFile, selectedCode, sourceCapture,
                                onFinished = { compactionOutcome = it }, handoff = AdmissionHandoff(owner, retainOwner = true),
                                commandRunId = recoveryRun?.id)
                            commandCompaction = compaction
                            invocationScope.launch { compaction?.join() }
                        }
                        override fun showUsage() {
                            invocationScope.launch { showUsageNow(sessionId, source, recoveryRun?.id) }
                        }
                        override fun initProject(prompt: String) {
                            invocationScope.launch { delegate(prompt) }
                        }
                        override fun runSkill(skill: Skill, args: String) {
                            val fixedSkill = skill.copy(requiredTools = skill.requiredTools.toList())
                            invocationScope.launch { delegate(SlashCommandRegistry.buildSkillPrompt(fixedSkill, args)) }
                        }
                        override fun setSessionGoal(rawArgs: String) {
                            if (sessionId in _stoppingSessions.value) return
                            invocationScope.launch { setSessionGoalNow(sessionId, rawArgs, source) }
                        }
                    }
                    when (resolved) {
                        is ResolvedCommand.Action -> resolved.handler.execute(invocation, resolved.args)
                        is ResolvedCommand.SkillCommand -> invocation.runSkill(resolved.skill, resolved.args)
                    }
                }
                checkCommandOwner(allowStopping = true)
                capture.assertCurrent()
                if (delegated == null) {
                    outcome = if (compress && recoveryRun != null) compactionOutcome ?: RecoveryStatus.INTERRUPTED
                        else RecoveryStatus.COMPLETED
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                outcome = RecoveryStatus.FAILED
                if (commandOwners[sessionId] === owner && sessionId !in deletedSessionIds) {
                    setAgentState(sessionId, AgentUIState.Error(failure.toUserMessage(context)))
                }
            } finally {
                withContext(NonCancellable) {
                    // A delegated workflow owns its outcome; only finish a still-owned row left by an early exit.
                    delegated?.takeIf { !it.isCompleted }?.cancelAndJoin()
                    commandCompaction?.takeIf { !it.isCompleted }?.cancelAndJoin()
                    withContext(Dispatchers.IO) {
                        val run = recoveryRun
                        if (run != null) {
                            runCatching {
                                if (recoveryRepository.isCurrent(run.id)) recoveryRepository.finish(run.id, outcome)
                            }
                        } else if (recoveryRequestId != null) {
                            runCatching { recoveryRepository.awaitConfirmation(recoveryRequestId) }
                        }
                    }
                }
                releaseQueueDrainFence(sessionId, owner)
                if (commandOwners[sessionId] === owner) {
                    commandOwners.remove(sessionId)
                    if (compress && compressionCommandOwners[sessionId] === owner) compressionCommandOwners.remove(sessionId)
                    if (localCommandJobs[sessionId].orEmpty().none { !it.isCompleted }) _runningCommandSessions.update { it - sessionId }
                    flushPendingNotifications(sessionId, queueDrainFence)
                    processNextInQueue(sessionId, queueDrainFence)
                }
            }
        }
        acceptance?.observe(job)
        val commandTarget = acceptedRecoveryRun?.let { run ->
            subAgentEventBus.stopTarget(sessionId).takeIf { it.runId == run.id && it.requestId == run.requestId }
        } ?: SubAgentStopTarget(acceptedRecoveryRun?.requestId ?: recoveryRequestId, acceptedRecoveryRun?.id)
        if (!admitSession(sessionId, job, acceptedSource, epoch, handoff,
                reserveRequestOrder = acceptedRecoveryRun == null && recoveryRequestId == null,
                queuedRequestId = recoveryRequestId, stopTarget = commandTarget) {
                commandOwners[sessionId] = job
                if (handoff != null && sessionJobs[sessionId] === handoff.owner) sessionJobs.remove(sessionId)
                if (compress) compressionCommandOwners[sessionId] = job
                _runningCommandSessions.update { it + sessionId }
                onAdmitted?.invoke()
            }) {
            job.cancel()
            return rejectedAdmission(acceptance)
        }
        return job
    }

    fun executeAgentRequestStream(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String,
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        targetSessionId: String?,
        isAutoTrigger: Boolean = false,
        persistUserMessage: Boolean = true,
        skipTitleUpdate: Boolean = false,
        notificationSeqs: List<Long> = emptyList(),
        subAgentInstructionId: String? = null,
        recoveryRequestId: String? = null,
        acceptedRecoveryRun: RecoveryRun? = null,
        acceptedCapture: ProjectMemoryCapture? = null,
        resuming: Boolean = false,
        expectedSubAgentEvent: SubAgentEvent? = null,
        // Routing only: recovery confirmation must not turn an automatic body into a command.
        allowSlashCommand: Boolean = true,
        onAcceptance: ((String?) -> Unit)? = null
    ): Job = executeAdmittedRequest(request, modelRequest, currentFile, selectedCode, projectRoot, inputImages,
        inputAttachments, targetSessionId, isAutoTrigger, persistUserMessage, skipTitleUpdate, notificationSeqs,
        subAgentInstructionId, recoveryRequestId, acceptedRecoveryRun, acceptedCapture, resuming, expectedSubAgentEvent,
        allowSlashCommand, onAcceptance)

    private fun executeAdmittedRequest(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String,
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        targetSessionId: String?,
        isAutoTrigger: Boolean = false,
        persistUserMessage: Boolean = true,
        skipTitleUpdate: Boolean = false,
        notificationSeqs: List<Long> = emptyList(),
        subAgentInstructionId: String? = null,
        recoveryRequestId: String? = null,
        acceptedRecoveryRun: RecoveryRun? = null,
        acceptedCapture: ProjectMemoryCapture? = null,
        resuming: Boolean = false,
        expectedSubAgentEvent: SubAgentEvent? = null,
        allowSlashCommand: Boolean = true,
        onAcceptance: ((String?) -> Unit)? = null,
        handoff: AdmissionHandoff? = null,
        onAdmitted: (() -> Unit)? = null,
        enqueueIfResolvedBusy: Boolean = false,
        userInvokedPrompt: Boolean = false
    ): Job = withRequestAcceptance(onAcceptance) { acceptance ->
        if (targetSessionId != null && (targetSessionId in managedSessions || targetSessionId in deletedSessionIds)) {
            acceptance?.invoke(null)
            return@withRequestAcceptance Job().apply { cancel(CancellationException("Session is being managed")) }
        }
        val admissionRevision = targetSessionId?.let { managementRevisions.getOrDefault(it, 0) }
        val unresolvedRevisions = if (targetSessionId == null) managementRevisions.toMap() else emptyMap()
        val inputImages = inputImages.map { it.copy() }
        val inputAttachments = inputAttachments.map { it.copy() }
        val notificationSeqs = notificationSeqs.toList()
        val expectedSubAgentEvent = expectedSubAgentEvent?.copy(runMessageIds = expectedSubAgentEvent.runMessageIds.toSet())
        val source = recoveryRequestId?.let { queuedSources[it] }?.let { Result.success(it) } ?: captureSource()
        val slashCandidate = allowSlashCommand && !resuming && expectedSubAgentEvent?.type != SubAgentEventType.SPAWNED &&
            subAgentInstructionId == null && !isAutoTrigger && persistUserMessage && notificationSeqs.isEmpty() &&
            request.trimStart().startsWith('/')
        val resolved = if (slashCandidate) slashCommandRegistry.resolve(request) else null
        if (resolved != null && targetSessionId != null) {
            return@withRequestAcceptance runResolvedCommand(resolved, request, targetSessionId, projectRoot, currentFile, selectedCode, source,
                acceptedRecoveryRun, acceptedCapture, recoveryRequestId, acceptance, handoff, onAdmitted)
        }
        val epoch = acceptanceEpoch
        val explicitInput = !isAutoTrigger && persistUserMessage && notificationSeqs.isEmpty() &&
            acceptedRecoveryRun == null && expectedSubAgentEvent == null && !resuming
        val ordinarySlashInput = explicitInput && slashCandidate && resolved == null
        val stopTarget = if (expectedSubAgentEvent?.type == SubAgentEventType.SPAWNED) {
            subAgentEventBus.spawnTarget(expectedSubAgentEvent) ?: return@withRequestAcceptance rejectedAdmission(acceptance)
        } else acceptedRecoveryRun?.let { run ->
            subAgentEventBus.stopTarget(run.sessionId).takeIf { it.runId == run.id && it.requestId == run.requestId }
        } ?: SubAgentStopTarget(recoveryRequestId ?: acceptedRecoveryRun?.requestId ?: UUID.randomUUID().toString(), acceptedRecoveryRun?.id)

        // 每个请求独立持有跨阶段状态，避免取消处理区覆盖整个大协程的所有挂起点。
        class AdmittedTurn(
            private val sessionId: String,
            private val revision: Long,
            private val requestJob: Job,
            private val currentSession: ChatSessionEntity,
            private val queueDrainFence: QueueMutationFence,
            private val checkSessionIdentity: suspend () -> Unit
        ) {
            private val root = currentSession.workspacePath
            private val isSubSession = currentSession.parentId != null
            private var childStreamBinding: ChildStreamBinding? = null
            private var latestAssistantBodyId: String? = null
            private val runMessageIds = linkedSetOf<String>()
            private var terminalInteractionRecorded = false
            private var turnSucceeded = false
            private var sawCompleted = false
            private var failed = false
            private var planRejected = false
            private var goalActiveAtTurn = currentSession.goalStatus == GoalStatus.ACTIVE.name
            private var turnHadActivity = false
            private var localProfileChanged = false
            private var pendingTitleRequest: (() -> Unit)? = null
            private val hasCustomWorkflow = currentSession.workflowId?.let {
                it != com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID
            } == true
            private var workflowFinished = false
            private val isGoalTurn = !persistUserMessage
            private var recoveryRun = acceptedRecoveryRun
            private var acceptedRequestId = recoveryRequestId ?: acceptedRecoveryRun?.requestId
            private var progressCollector: ProjectProgressCollector? = null
            private var workflowInvocation: com.aicode.feature.plugin.runtime.PluginInvocationContext? = null
            private var workflowExecution: com.aicode.feature.workspace.domain.WorkspaceExecutionContext? = null
            private var pluginRecoveryStep: RecoveryStep? = null
            private var workflowAgentContext: AgentContext? = null
            private val pluginDeclaredTools = hashSetOf<String>()
            private var progressOutcome = "interrupted"
            private var recoveryOutcome = RecoveryStatus.INTERRUPTED

            private fun startPendingTitle() {
                if (hasCustomWorkflow && !workflowFinished) return
                val start = pendingTitleRequest ?: return
                pendingTitleRequest = null
                start()
            }

            suspend fun run() {
                try {
                    drive()
                } catch (e: CancellationException) {
                    onCancelled()
                    throw e
                } catch (e: Exception) {
                    onFailure(e)
                } finally {
                    cleanup()
                }
            }

            private suspend fun drive() {
                val fixedSource = source.getOrThrow()
                checkSessionSource(currentSession, fixedSource)
                val inheritedProject = currentSession.parentId?.let(projectMemoryRuntimeBindings::get)
                val previous = projectMemoryJournal.sessionIdentity(sessionId)
                val profile = fixedSource.workspaceRef?.profileId
                val expected = previous ?: inheritedProject?.identity
                    ?: currentSession.parentId?.let { projectMemoryJournal.sessionIdentity(it) }
                // 已排队的目标轮次还会按入队时冻结的来源及数据库中的执行环境校验。
                val queuedGoal = isGoalTurn && recoveryRequestId != null && acceptedRecoveryRun == null
                val newLocalTurn = profile != null && (explicitInput || userInvokedPrompt || queuedGoal)
                val executionCapture = acceptedCapture ?: projectMemoryIdentityResolver.capture(root,
                    if (newLocalTurn && expected?.mode == "local_proot") expected.copy(profileId = requireNotNull(profile)) else expected,
                    headless = (isAutoTrigger || isSubSession) && !newLocalTurn)
                if (profile != null) {
                    val identity = executionCapture?.identity ?: throw CancellationException("Local chat environment unavailable")
                    if (identity.mode != "local_proot" || identity.profileId != profile ||
                        previous != null && previous.copy(profileId = profile) != identity) {
                        throw CancellationException("Local chat environment changed")
                    }
                    localProfileChanged = (previous?.profileId ?: currentSession.workspaceRef?.profileId) != profile
                    if (localProfileChanged && !newLocalTurn && acceptedCapture == null && expected == null) {
                        throw CancellationException("Missing original chat environment")
                    }
                }
                checkSessionIdentity()
                val sourceCapture = executionCapture?.let { freezeCapture(it, fixedSource) }
                    ?: throw IllegalStateException(context.getString(R.string.recovery_request_not_saved))
                val frozenCapture = bindTurnCapture(sourceCapture, checkSessionIdentity,
                    expectedSubAgentEvent.takeIf { acceptedRecoveryRun == null })
                val accepted = claimRequest(frozenCapture, fixedSource) ?: return
                val ownedRun = requireNotNull(recoveryRun)
                if (isSubSession) startSubAgent(ownedRun, frozenCapture)
                val historyStartedNs = System.nanoTime()
                FileLogger.memoryCheckpoint(TAG, "history.start",
                    details = "operation=$historyStartedNs requestChars=${request.length} attachments=${inputAttachments.size}")
                val savedHistory = messagePersistenceUseCase.buildHistory(sessionId, SessionUseCase.PENDING_TOOL_MARKER)
                val history = if (resuming && !hasCustomWorkflow && savedHistory.any {
                        it is AgentMessage.ToolResultMessage && it.toolName == "viewImage"
                    }) withContext(Dispatchers.IO) {
                    val directory = try {
                        context.cacheDir?.canonicalFile ?: return@withContext savedHistory
                    } catch (_: java.io.IOException) {
                        return@withContext savedHistory
                    } catch (_: SecurityException) {
                        return@withContext savedHistory
                    }
                    recoveryRepository.restoreToolImages(accepted, savedHistory,
                        ToolPreviewImageCache(java.io.File(directory, ToolPreviewImageCache.DIRECTORY)))
                } else savedHistory
                FileLogger.memoryCheckpoint(TAG, "history.ready", elapsedMs = (System.nanoTime() - historyStartedNs) / 1_000_000,
                    details = "operation=$historyStartedNs messages=${history.size}")
                val isFirst = history.isEmpty()
                val userMsgId = if (resuming) "resume_${ownedRun.id}" else accepted.inputMessageId
                persistInput(accepted, ownedRun, userMsgId, isFirst, fixedSource, sourceCapture)
                val agentContext = prepareWorkflow(accepted, ownedRun, userMsgId, history, frozenCapture, fixedSource,
                    inheritedProject?.takeIf { it.identity == frozenCapture.identity }?.projectId)
                if (resuming) {
                    val snapshot = withContext(Dispatchers.Default) {
                        recoveryContinuationSnapshot(requireNotNull(ownedRun.resumeSnapshot),
                            requireNotNull(recoveryRepository.payload(accepted.id)), accepted.inputMessageId,
                            agentContext, todoItemDao.getBySessionOnce(sessionId).map { it.toDomain() })
                    }
                    frozenCapture.assertCurrent()
                    collectWorkflow(snapshot.content, agentContext.copy(projectMemoryContext = snapshot.projectMemoryContext,
                        inputImages = agentContext.inputImages.take(snapshot.imagePaths.size)), ownedRun, frozenCapture)
                } else collectWorkflow(modelRequest, agentContext, ownedRun, frozenCapture)
                finishTurn(ownedRun, frozenCapture)
            }

            private suspend fun claimRequest(frozenCapture: ProjectMemoryCapture, fixedSource: RunSource): RecoveryRequest? {
                frozenCapture.assertCurrent()
                val environment = recoveryCodec.encodeToString(frozenCapture.identity)
                if (epoch != acceptanceEpoch || sessionId in deletedSessionIds) throw CancellationException("Request acceptance changed")
                if (stopTarget.stopped) throw CancellationException("Subagent stopped by parent")
                if (explicitInput && recoveryRequestId == null) {
                    planRejectedSessions.remove(sessionId)
                    recoveryRepository.clearExplicitHold(sessionId)
                }
                val existingId = acceptedRequestId
                val accepted = if (existingId != null) {
                    recoveryRepository.request(existingId) ?: throw CancellationException("Recovery request is no longer present")
                } else {
                    // Room may commit before the suspended caller receives the row. Cleanup needs the ID in that window.
                    val requestId = requireNotNull(stopTarget.requestId)
                    acceptedRequestId = requestId
                    recoveryRepository.enqueue(sessionId,
                        recoveryPayload(request, modelRequest, currentFile, selectedCode, root, inputAttachments,
                            isAutoTrigger, persistUserMessage, subAgentInstructionId).let { payload ->
                            if (expectedSubAgentEvent?.type == SubAgentEventType.SPAWNED ||
                                notificationSeqs.isNotEmpty()
                            ) payload.copy(origin = RecoveryOrigin.NOTIFICATION)
                            else if (ordinarySlashInput) payload.copy(origin = RecoveryOrigin.USER)
                            else payload
                        }.copy(notificationSeqs = notificationSeqs), environment, requestId = requestId)
                }
                if (stopTarget.spawnId == null) finishRequestRegistration(sessionId, requestJob)
                if (stopTarget.stopped) throw CancellationException("Subagent stopped by parent")
                checkSessionIdentity()
                if (accepted.environment != environment || accepted.sessionId != sessionId ||
                    accepted.generation != currentSession.executionGeneration) throw CancellationException("Recovery environment changed")
                frozenCapture.assertCurrent()
                if (epoch != acceptanceEpoch || sessionId in deletedSessionIds || sessionJobs[sessionId] !== requestJob) {
                    throw CancellationException("Request acceptance changed")
                }
                if (ordinarySlashInput && recoveryRequestId != null && accepted.status == RecoveryStatus.QUEUED) {
                    // 入队时尚未解析命令；仅在出队判定为普通输入且载荷未变时修正来源。
                    val candidate = recoveryPayload(request, modelRequest, currentFile, selectedCode, root,
                        inputAttachments, isAutoTrigger, persistUserMessage, subAgentInstructionId)
                    if (recoveryRepository.payload(accepted.id) != candidate ||
                        !recoveryRepository.updateQueued(accepted.id, candidate.copy(origin = RecoveryOrigin.USER))) {
                        throw CancellationException("Queued command candidate changed")
                    }
                    frozenCapture.assertCurrent()
                }
                if (recoveryRun == null) withContext(NonCancellable) {
                    recoveryRun = recoveryRepository.claim(accepted.id, environment)
                }
                currentCoroutineContext().ensureActive()
                val ownedRun = recoveryRun
                if (ownedRun == null) {
                    recoveryRepository.awaitConfirmation(accepted.id)
                    if (sessionJobs[sessionId] === requestJob) setAgentState(sessionId, AgentUIState.Idle)
                    return null
                }
                stopTarget.runId = ownedRun.id
                if (stopTarget.stopped) throw CancellationException("Subagent stopped by parent")
                if (!recoveryRepository.isCurrent(ownedRun.id)) return null
                activeRecoveryRuns[sessionId] = ownedRun.id
                if (stopTarget.spawnId != null) finishRequestRegistration(sessionId, requestJob)
                if (fixedSource.workspaceRef?.backendKind == com.aicode.feature.workspace.domain.model.WorkspaceRef.BackendKind.PLUGIN) {
                    workflowExecution = workspaceExecutionContextFactory.freeze(frozenCapture,
                        runtimeOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId))
                }
                rejectedPlanRuns.remove(sessionId)
                if (acceptance != null) {
                    frozenCapture.assertCurrent()
                    if (epoch != acceptanceEpoch || sessionId in deletedSessionIds || sessionJobs[sessionId] !== requestJob ||
                        !requestJob.isActive) throw CancellationException("Request acceptance changed")
                    acceptance(sessionId)
                }
                if (resuming || localProfileChanged) fileVersions.beginRecovery(sessionId)
                if (localProfileChanged) {
                    checkpointManager.setActiveCheckpointId(sessionId, null)
                    agentWorkflow.discardCompactionCheckpoint(sessionId)
                    if (goalActiveAtTurn && !isGoalTurn && acceptedRecoveryRun == null) {
                        sessionUseCase.updateGoalStatus(sessionId, GoalStatus.PAUSED)
                        goalActiveAtTurn = false
                    }
                    val workflow = currentSession.workflowId
                    if (workflow != null && currentSession.workflowState != null && !sessionUseCase.updateWorkflowState(
                            sessionId, requireNotNull(currentSession.workspaceRef), ownedRun.generation, workflow, null
                        )) throw CancellationException("Workflow state binding changed")
                    frozenCapture.assertCurrent()
                }
                return accepted
            }

            private suspend fun startSubAgent(ownedRun: RecoveryRun, frozenCapture: ProjectMemoryCapture) {
                val parentId = requireNotNull(currentSession.parentId)
                if (!subAgentEventBus.tryMarkStarted(sessionId)) {
                    _subAgentWaitingSlots.value += sessionId
                    try {
                        while (!subAgentEventBus.tryMarkStarted(sessionId)) {
                            delay(100)
                            if (acceptedRecoveryRun != null) frozenCapture.assertCurrent()
                        }
                    } finally {
                        _subAgentWaitingSlots.value -= sessionId
                    }
                }
                frozenCapture.assertCurrent()
                if (stopTarget.stopped || !recoveryRepository.isCurrent(ownedRun.id)) throw CancellationException("Subagent no longer current")
                val start = subAgentEventBus.recordForDisplay(SubAgentEvent(
                    subSessionId = sessionId,
                    parentSessionId = parentId,
                    type = SubAgentEventType.STARTED,
                    instructionId = subAgentInstructionId,
                    runId = ownedRun.id,
                    generation = ownedRun.generation,
                    parentGeneration = expectedSubAgentEvent?.parentGeneration
                )) ?: return
                val spawn = expectedSubAgentEvent?.takeIf { it.type == SubAgentEventType.SPAWNED }
                if (explicitInput || (spawn != null && spawn.spawnChannelGeneration == frozenCapture.channelGeneration &&
                        acceptedRecoveryRun == null && !resuming && !isAutoTrigger && persistUserMessage &&
                        notificationSeqs.isEmpty() && subAgentInstructionId == null)) {
                    childStreamBinding = ChildStreamBinding(start.id, spawn?.eventId)
                }
            }

            private suspend fun persistInput(
                accepted: RecoveryRequest, ownedRun: RecoveryRun, userMsgId: String, isFirst: Boolean,
                fixedSource: RunSource, sourceCapture: ProjectMemoryCapture
            ) {
                val persistedRequest = if (notificationSeqs.isNotEmpty() && !resuming) modelRequest else request
                if (!persistUserMessage) {
                    Unit
                } else if (!isAutoTrigger) {
                    if (notificationSeqs.isEmpty()) {
                        messagePersistenceUseCase.persist(sessionId, MessageRole.USER, persistedRequest, id = userMsgId, attachments = inputAttachments,
                            recoveryRunId = ownedRun.id, continuationOfMessageId = accepted.inputMessageId.takeIf { resuming })
                    } else {
                        withContext(NonCancellable) {
                            messagePersistenceUseCase.persist(sessionId, MessageRole.USER, persistedRequest, id = userMsgId, attachments = inputAttachments,
                                recoveryRunId = ownedRun.id, continuationOfMessageId = accepted.inputMessageId.takeIf { resuming }, notificationSeqs = notificationSeqs)
                        }
                    }
                    if (workflowExecution != null) {
                        if (workspaceRepository?.selection?.value?.workspace?.canGit != false) {
                            withContext(requireNotNull(workflowExecution)) { checkpointManager.createCheckpoint(sessionId, userMsgId, request) }
                        }
                    } else checkpointManager.createCheckpoint(sessionId, userMsgId, request)
                    if (isFirst && !skipTitleUpdate) {
                        sessionUseCase.updateTitle(sessionId, sessionUseCase.deriveTitle(request))
                        pendingTitleRequest = {
                            // This job can outlive the turn, or be requested by its non-cancellable cleanup.
                            val titleJob = managerScope.launch(start = CoroutineStart.LAZY) {
                                checkSource(fixedSource)
                                requireSessionFence(sessionId, revision, currentSession.workspacePath, currentSession.executionGeneration)
                                var titleInvocation: com.aicode.feature.plugin.runtime.PluginInvocationContext? = null
                                try {
                                    val base = workflowAgentContext ?: AgentContext(null, null, currentSession.workspacePath, null, sessionId = sessionId)
                                    val bound = base.turn
                                    if (hasCustomWorkflow && bound == null) return@launch
                                    val titleContext = if (bound == null) base else {
                                        val original = requireNotNull(bound.pluginContext).capture
                                        original.checkActive()
                                        val memory = projectMemoryIdentityResolver.capture(root, sourceCapture.identity, headless = isAutoTrigger || isSubSession)
                                            ?: return@launch
                                        val titleCapture = freezeCapture(memory, fixedSource)
                                        titleCapture.assertCurrent()
                                        val latest = requireSessionFence(sessionId, revision, root, currentSession.executionGeneration)
                                        if (latest.workflowId != currentSession.workflowId || latest.workspaceRef != currentSession.workspaceRef) {
                                            throw CancellationException("Title workflow binding changed")
                                        }
                                        val titleExecution = workspaceExecutionContextFactory.freeze(titleCapture,
                                            runtimeOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId))
                                        val titleBase = base.copy(projectMemoryCapture = titleCapture, projectMemoryIdentity = titleCapture.identity,
                                            recoveryRunId = null)
                                        val captured = requireNotNull(pluginGateway).get().captureContext(original, sessionId, root, titleBase)
                                        titleInvocation = captured
                                        titleBase.copy(turn = bound.copy(runId = UUID.randomUUID().toString(), pluginContext = captured,
                                            targetBackendCapture = titleExecution, checkCurrent = {
                                                checkSource(fixedSource)
                                                if (!isSessionFenceCurrent(sessionId, revision)) throw CancellationException("Title session source changed")
                                            }))
                                    }
                                    agentWorkflow.generateTitle(titleContext, request)?.let { title ->
                                        val latest = requireSessionFence(sessionId, revision, currentSession.workspacePath, currentSession.executionGeneration)
                                        if (latest.workflowId != currentSession.workflowId || latest.workspaceRef != currentSession.workspaceRef) {
                                            throw CancellationException("Title workflow binding changed")
                                        }
                                        currentCoroutineContext().ensureActive()
                                        checkSource(fixedSource)
                                        sessionUseCase.updateTitle(sessionId, title)
                                    }
                                } finally { titleInvocation?.close() }
                            }
                            startForSource(titleJob, source)
                        }
                    }
                } else {
                    messagePersistenceUseCase.persist(sessionId, MessageRole.USER, modelRequest, id = userMsgId,
                        attachments = inputAttachments, recoveryRunId = ownedRun.id)
                }
                messagePersistenceUseCase.invalidateHistory(sessionId)
                sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
            }

            private suspend fun prepareWorkflow(
                accepted: RecoveryRequest, ownedRun: RecoveryRun, userMsgId: String, history: List<AgentMessage>,
                frozenCapture: ProjectMemoryCapture, fixedSource: RunSource, inheritedProjectId: String?
            ): AgentContext {
                val sessionEntity = sessionUseCase.getSessionById(sessionId)
                val sessionDomain = sessionEntity?.toDomain()
                val agentDefinition = withContext(Dispatchers.IO) {
                    sessionEntity?.takeIf { it.parentId != null }?.subagentType?.let { agentDefinitionRepository.findIncludingDisabled(it) }
                }
                val projectSelection = withContext(Dispatchers.IO) {
                    frozenCapture.assertCurrent()
                    projectMemoryJournal.recoverProgress()
                    projectMemoryJournal.rememberSessionIdentity(sessionId, frozenCapture.identity)
                    projectMemorySessionCoordinator.resolve(sessionId, frozenCapture.identity,
                        if (resuming) recoveryRepository.payload(accepted.id)?.request.orEmpty() else request,
                        explicitRequest = !isAutoTrigger && persistUserMessage && !isSubSession,
                        inheritedProjectId = inheritedProjectId)
                }
                frozenCapture.assertCurrent()
                val resumeContext = projectSelection.context
                projectMemoryRuntimeBindings.remember(sessionId, frozenCapture.identity, resumeContext, projectSelection.projectId, frozenCapture)
                val turnOverride = com.aicode.feature.agent.domain.memory.ProjectMemoryTurnOverride(sessionId, userMsgId)
                progressCollector = ProjectProgressCollector(projectMemoryJournal, frozenCapture.identity, "$sessionId:$userMsgId",
                    true, projectSelection.projectId, projectSelection.allowUnboundDiscovery,
                    projectMemoryPathResolver.freeze(frozenCapture.identity), sourceSessionId = sessionId,
                    channelGeneration = frozenCapture.channelGeneration, turnOverride = turnOverride)
                    .also { projectProgressTerminalTracker.register(sessionId, it) }
                val streamInput = if (isSubSession) childStreamBinding != null else explicitInput
                var agentContext = AgentContext(
                    currentFile = currentFile,
                    selectedCode = selectedCode,
                    projectRoot = root,
                    language = currentFile?.let { detectLanguage(it) },
                    history = history,
                    inputImages = if (resuming) {
                        val previous = history.filterIsInstance<AgentMessage.UserMessage>()
                            .firstOrNull { it.id == accepted.inputMessageId }?.images.orEmpty()
                        inputImages.filterNot { image -> previous.any { it.path == image.path && it.path.isNotEmpty() } }
                    } else inputImages,
                    sessionId = sessionId,
                    inputMessageId = userMsgId,
                    lastInputTokens = sessionEntity?.lastInputTokens ?: 0,
                    goal = sessionDomain?.goal,
                    goalStatus = sessionDomain?.goalStatus,
                    reasoningEffort = sessionDomain?.reasoningEffort?.apiValue,
                    agentDefinition = agentDefinition,
                    isSubagent = isSubSession,
                    recoveryRunId = ownedRun.id,
                    requireFreshFileRead = resuming || localProfileChanged,
                    allowStreamRecovery = streamInput && !hasCustomWorkflow && sessionDomain?.goalStatus != GoalStatus.ACTIVE &&
                        fixedSource.workspaceRef?.backendKind != com.aicode.feature.workspace.domain.model.WorkspaceRef.BackendKind.PLUGIN,
                    childStreamBinding = childStreamBinding,
                    projectMemoryIdentity = frozenCapture.identity,
                    projectMemoryContext = resumeContext,
                    projectMemoryProjectId = projectSelection.projectId,
                    projectMemoryCapture = frozenCapture,
                    projectMemoryTurnOverride = turnOverride,
                    persistInputSnapshot = persistUserMessage,
                    transientInput = !persistUserMessage,
                    originalUserRequest = request,
                    browserWorkspaceToken = workspaceRepository?.browserWorkspaceToken?.value
                )
                val selectedWorkflowId = sessionEntity?.workflowId?.takeUnless {
                    it == com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID
                }
                if (selectedWorkflowId != null) {
                    val descriptor = workflowRegistry?.findDescriptor(selectedWorkflowId)
                        ?: throw com.aicode.feature.agent.domain.workflow.WorkflowNotFoundException(selectedWorkflowId)
                    val workflowPluginId = descriptor.pluginId
                        ?: throw com.aicode.feature.agent.domain.workflow.WorkflowNotFoundException(selectedWorkflowId)
                    val contribution = requireNotNull(pluginManager).get().workflows().firstOrNull {
                        it.value.key == selectedWorkflowId && it.capture.id == workflowPluginId
                    } ?: throw com.aicode.feature.agent.domain.workflow.WorkflowNotFoundException(selectedWorkflowId)
                    workflowExecution = workflowExecution ?: workspaceExecutionContextFactory.freeze(frozenCapture,
                        runtimeOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId))
                    val invocation = requireNotNull(pluginGateway).get().captureContext(contribution.capture, sessionId, root, agentContext)
                    workflowInvocation = invocation
                    val boundRef = requireNotNull(sessionEntity.workspaceRef)
                    val sink = object : com.aicode.feature.agent.domain.workflow.TurnPersistence {
                        override suspend fun persistWorkflowState(state: String?) {
                            checkSessionIdentity()
                            invocation.checkCurrent()
                            frozenCapture.assertCurrent()
                            if (!sessionUseCase.updateWorkflowState(sessionId, boundRef, ownedRun.generation, selectedWorkflowId, state)) {
                                throw CancellationException("Workflow state binding changed")
                            }
                            checkSessionIdentity()
                            invocation.checkCurrent()
                        }
                    }
                    val turn = com.aicode.feature.agent.domain.workflow.WorkflowTurnContext(
                        runId = ownedRun.id,
                        sessionRef = com.aicode.feature.agent.domain.workflow.SessionRef.Room(sessionId),
                        providerId = sessionEntity.providerId, model = sessionEntity.model,
                        workflowState = sessionEntity.workflowState, persistence = sink, workflowId = selectedWorkflowId,
                        pluginContext = invocation, targetBackendCapture = workflowExecution,
                        checkCurrent = {
                            if (!isSessionFenceCurrent(sessionId, revision) || sessionJobs[sessionId] !== requestJob || !requestJob.isActive) {
                                throw CancellationException("Workflow turn owner changed")
                            }
                            checkSource(fixedSource)
                        }
                    )
                    agentContext = agentContext.copy(turn = turn)
                }
                if (pendingTitleRequest != null) workflowAgentContext = agentContext
                goalActiveAtTurn = sessionDomain?.goalStatus == GoalStatus.ACTIVE
                return agentContext
            }

            private suspend fun collectWorkflow(
                preparedModelRequest: String, agentContext: AgentContext, ownedRun: RecoveryRun, frozenCapture: ProjectMemoryCapture
            ) {
                val isSub = isSubSession
                val tools = effectiveSessionTools(agentContext.agentDefinition, isSub, goalActiveAtTurn)
                var currentReasoningStart: Long? = null
                var currentReasoningEnd: Long? = null
                fun finishReasoning() {
                    val start = currentReasoningStart ?: return
                    if (currentReasoningEnd == null) {
                        val end = System.currentTimeMillis()
                        currentReasoningEnd = end
                        assistantStreams.active(sessionId)?.let { frame ->
                            assistantStreams.update(sessionId, frame.streamId) { it.copy(timing = start to end) }
                        }
                    }
                }
                agentWorkflow.executeEvents(
                    userRequest = preparedModelRequest,
                    context = agentContext,
                    tools = tools
                ).flowOn(Dispatchers.Default + SessionExecutionGeneration(sessionId, ownedRun.generation)).collect { event ->
                    if (sessionJobs[sessionId] !== requestJob || !requestJob.isActive ||
                        !isSessionFenceCurrent(sessionId, revision) || sessionId in managedSessions ||
                        sessionId in deletedSessionIds || sessionId in _stoppingSessions.value) return@collect
                    frozenCapture.assertCurrent()
                    if (!planRejected && !recoveryRepository.isCurrent(ownedRun.id)) throw CancellationException("Recovery run changed")
                    when (event) {
                        is AgentEvent.AssistantDelta -> {
                            if (workflowInvocation != null) {
                                val step = pluginRecoveryStep ?: recoveryRepository.beginStep(ownedRun.id)
                                    ?.also { pluginRecoveryStep = it }
                                    ?: throw CancellationException("Workflow draft is no longer current")
                                recoveryRepository.saveDraft(ownedRun.id, step, event.accumulated)
                            }
                            startPendingTitle()
                            if (event.accumulated.hasVisibleContent()) {
                                finishReasoning()
                                turnHadActivity = true
                            }
                            setRetryState(sessionId, null)
                            setKeySwitchState(sessionId, null)
                            setRequestQueueState(sessionId, null)
                            assistantStreams.update(sessionId, event.messageId) { it.copy(content = event.accumulated) }
                        }
                        is AgentEvent.ReasoningDelta -> {
                            startPendingTitle()
                            setRetryState(sessionId, null)
                            setKeySwitchState(sessionId, null)
                            setRequestQueueState(sessionId, null)
                            if (currentReasoningStart == null) {
                                currentReasoningStart = System.currentTimeMillis()
                                currentReasoningEnd = null
                            }
                            assistantStreams.update(sessionId, event.messageId) {
                                it.copy(reasoning = event.accumulated, timing = requireNotNull(currentReasoningStart) to currentReasoningEnd)
                            }
                        }
                        is AgentEvent.ToolCallPreparing -> {
                            if (_retryStates.value[sessionId]?.recovery != null) setRetryState(sessionId, null)
                            startPendingTitle()
                            finishReasoning()
                            setPreparingTool(sessionId, event.toolName)
                        }
                        is AgentEvent.RequestQueued -> {
                            if (sessionJobs[sessionId] === requestJob) {
                                setRequestQueueState(sessionId, RequestQueueState(event.requestsAhead))
                            }
                        }
                        AgentEvent.RequestStarted -> {
                            if (sessionJobs[sessionId] === requestJob) setRequestQueueState(sessionId, null)
                        }
                        AgentEvent.GenerationStarted -> {
                            advanceStatusGeneration(sessionId)
                            _preparingToolArguments.value -= sessionId
                            setRequestQueueState(sessionId, null)
                        }
                        is AgentEvent.GenerationSpeed -> setGenerationSpeed(sessionId, event)
                        is AgentEvent.Retrying -> {
                            _preparingToolArguments.value -= sessionId
                            currentReasoningStart = null
                            currentReasoningEnd = null
                            if (event.recovery == AgentEvent.StreamRecovery.CONTINUING ||
                                event.recovery == AgentEvent.StreamRecovery.SILENT) fileVersions.beginRecovery(sessionId)
                            setRetryState(sessionId, if (event.recovery == AgentEvent.StreamRecovery.SILENT) null else
                                RetryState(event.attempt, event.maxRetries, event.error, event.recovery))
                            assistantStreams.clearCurrent(sessionId)
                            setKeySwitchState(sessionId, null)
                            setRequestQueueState(sessionId, null)
                        }
                        is AgentEvent.KeySwitched -> {
                            _preparingToolArguments.value -= sessionId
                            currentReasoningStart = null
                            currentReasoningEnd = null
                            setKeySwitchState(sessionId, KeySwitchState(event.newIndex, event.total))
                            assistantStreams.clearCurrent(sessionId)
                        }
                        is AgentEvent.CompactionStarted -> {
                            if (!acceptCompactionEvent(sessionId, requestJob, event)) return@collect
                            currentReasoningStart = null
                            currentReasoningEnd = null
                            setRetryState(sessionId, null)
                            setKeySwitchState(sessionId, null)
                            setRequestQueueState(sessionId, null)
                            assistantStreams.clearCurrent(sessionId)
                        }
                        is AgentEvent.CompactionProgress, is AgentEvent.CompactionFinished -> acceptCompactionEvent(sessionId, requestJob, event)
                        is AgentEvent.ContextUsage -> _contextUsages.value += sessionId to event
                        is AgentEvent.CompactionFailed -> {
                            if (!acceptCompactionEvent(sessionId, requestJob, event)) return@collect
                            messagePersistenceUseCase.persist(sessionId, MessageRole.TOOL, compactionFailureMessage(event.reason, event.detail),
                                toolName = COMPACTION_FAILURE_TOOL_NAME, isError = true, isContextExcluded = true, requireSession = true)
                        }
                        is AgentEvent.AssistantText -> {
                            if (_retryStates.value[sessionId]?.recovery != null) setRetryState(sessionId, null)
                            startPendingTitle()
                            finishReasoning()
                            val reasoningDuration = currentReasoningStart?.let { start -> currentReasoningEnd?.minus(start) }
                            currentReasoningStart = null
                            currentReasoningEnd = null
                            if (event.toolCalls.isEmpty()) setPreparingTool(sessionId, null)
                            val normalized = if (event.content.hasVisibleContent()) event.content else ""
                            val reasoning = event.reasoning.takeIf { it.hasVisibleContent() }
                            val msgId = event.messageId
                            val frame = assistantStreams.settle(sessionId, msgId, normalized, reasoning)
                            if (reasoningDuration != null && reasoningDuration > 0) _reasoningDurations.value += msgId to reasoningDuration
                            messagePersistenceUseCase.persist(
                                sessionId,
                                MessageRole.ASSISTANT,
                                normalized,
                                id = msgId,
                                toolCalls = event.toolCalls,
                                reasoning = reasoning,
                                signature = event.signature.ifEmpty { null },
                                thinkingBlocksJson = event.thinkingBlocksJson.ifEmpty { null },
                                attachments = event.attachments,
                                inputTokens = event.inputTokens,
                                outputTokens = event.outputTokens,
                                cachedInputTokens = event.cachedInputTokens,
                                ttfbMillis = event.ttfbMillis,
                                generationWindowMillis = event.generationWindowMillis,
                                contextInputTokens = event.contextUsage?.inputTokens,
                                contextInputBudget = event.contextUsage?.inputBudget,
                                contextEstimated = event.contextUsage?.estimated ?: true,
                                contextBreakdown = event.contextBreakdown,
                                recoveryRunId = ownedRun.id,
                                finalAnswer = !hasCustomWorkflow && event.finalAnswer,
                                recoveryStep = event.recoveryStep ?: if (workflowInvocation != null) {
                                    val step = pluginRecoveryStep ?: recoveryRepository.beginStep(ownedRun.id)
                                        ?: throw CancellationException("Workflow response is no longer current")
                                    pluginRecoveryStep = null
                                    step
                                } else null
                            )
                            assistantStreams.persisted(frame, messagePersistenceUseCase.latestAssignedTimestamp)
                            if (event.inputTokens > 0 || event.outputTokens > 0) {
                                _llmCallEvents.tryEmit(LlmCallEvent(sessionId, event.inputTokens, event.outputTokens, event.cachedInputTokens))
                                runCatching {
                                    chatSessionDao.addTokenUsage(sessionId, event.inputTokens, event.outputTokens)
                                    if (event.inputTokens > 0) chatSessionDao.updateLastInputTokens(sessionId, event.inputTokens)
                                }
                            } else _llmCallEvents.tryEmit(LlmCallEvent(sessionId, 0, 0, 0))
                            if (workflowInvocation != null) pluginDeclaredTools += event.toolCalls.map { it.id }
                            runMessageIds += msgId
                            if (normalized.hasVisibleContent()) latestAssistantBodyId = msgId
                            event.persisted?.complete(Unit)
                        }
                        is AgentEvent.ToolCallArgumentsPreview -> {
                            val previews = _preparingToolArguments.value[sessionId].orEmpty()
                            _preparingToolArguments.value += sessionId to (previews +
                                (event.id to PreparingToolPreviewSnapshot("tool_${event.id}", event.toolName, event.accumulated)))
                                .entries.toList().takeLast(32).associate { it.toPair() }
                        }
                        is AgentEvent.ToolExecutionStarted -> {
                            frozenCapture.assertCurrent()
                            withContext(Dispatchers.IO) { progressCollector?.recordStarted(event.id, _runningTools.value[sessionId]?.get("tool_${event.id}")?.toolName.orEmpty()) }
                            if (workflowInvocation != null && !recoveryRepository.markToolStarted(ownedRun.id, event.id)) {
                                throw CancellationException("Workflow tool start is no longer current")
                            }
                            recoveryRepository.updateToolTiming(ownedRun.id, event.id, event.startedAtMs, null)
                            _toolExecutionStarts.value += sessionId to (_toolExecutionStarts.value[sessionId].orEmpty() + ("tool_${event.id}" to event.startedElapsedMs))
                        }
                        is AgentEvent.TurnFinished -> {
                            val duration = turnStartedElapsed[sessionId]?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) } ?: event.durationMs
                            event.messageId?.let { recoveryRepository.updateTurnDuration(ownedRun.id, it, duration) }
                        }
                        is AgentEvent.ToolCallStarted -> {
                            if (workflowInvocation != null && pluginDeclaredTools.add(event.id)) {
                                val arguments = recoveryCodec.parseToJsonElement(event.argsPreview.ifBlank { "{}" }) as? kotlinx.serialization.json.JsonObject
                                    ?: throw IllegalArgumentException("Workflow tool arguments must be a JSON object")
                                val step = pluginRecoveryStep ?: recoveryRepository.beginStep(ownedRun.id)
                                    ?: throw CancellationException("Workflow tool declaration is no longer current")
                                pluginRecoveryStep = null
                                val declarationId = "workflow_call_${ownedRun.id}_${event.id}"
                                messagePersistenceUseCase.persist(sessionId, MessageRole.ASSISTANT, "", id = declarationId,
                                    toolCalls = listOf(com.aicode.feature.agent.domain.tool.ToolCall(event.id, event.toolName, arguments)),
                                    recoveryRunId = ownedRun.id, recoveryStep = step)
                                runMessageIds += declarationId
                            }
                            turnHadActivity = true
                            val msgId = "tool_${event.id}"
                            runMessageIds += msgId
                            assistantStreams.clearCurrent(sessionId)
                            setPreparingTool(sessionId, null)
                            toolArgsByMsgId[msgId] = event.argsPreview
                            messagePersistenceUseCase.persist(sessionId, MessageRole.TOOL,
                                "${SessionUseCase.PENDING_TOOL_MARKER} ${context.getString(R.string.agent_tool_executing, event.toolName)}",
                                id = msgId, toolCallId = event.id, toolName = event.toolName,
                                toolArgs = event.argsPreview, isError = false, toolActionTitle = event.actionTitle,
                                recoveryRunId = ownedRun.id, recoveryPlaceholder = true)
                            setRunningTool(sessionId, msgId, RunningToolOutput(msgId, "", event.toolName, event.argsPreview))
                            _preparingToolArguments.value += sessionId to (_preparingToolArguments.value[sessionId].orEmpty() - event.id)
                        }
                        is AgentEvent.ToolCallProgress -> {
                            val msgId = "tool_${event.id}"
                            setRunningTool(sessionId, msgId, RunningToolOutput(msgId, event.accumulated, event.toolName, toolArgsByMsgId[msgId] ?: ""))
                        }
                        is AgentEvent.ToolCallFinished -> {
                            val msgId = "tool_${event.id}"
                            runMessageIds += msgId
                            messagePersistenceUseCase.persist(
                                sessionId,
                                MessageRole.TOOL,
                                event.result,
                                id = msgId,
                                toolCallId = event.id,
                                toolName = event.toolName,
                                toolArgs = event.argsPreview ?: toolArgsByMsgId[msgId],
                                isError = event.isError,
                                attachments = event.attachments,
                                toolActionTitle = event.actionTitle,
                                toolStartedAtMs = event.startedAtMs,
                                toolDurationMs = event.durationMs,
                                recoveryRunId = ownedRun.id,
                                notificationSeqs = event.notificationSeqs
                            )
                            withContext(Dispatchers.IO) {
                                frozenCapture.assertCurrent()
                                progressCollector?.let { collector ->
                                    collector.recordFinished(event.id, event.isError)
                                    collector.recordOutcome(event.isError, event.result)
                                    collector.record(event.toolName, ProjectProgressCollector.projectArguments(event.toolName, event.argsPreview), event.isError, event.id)
                                    if (event.toolName == "terminal") projectProgressTerminalTracker.started(sessionId, collector, event.argsPreview, event.result, event.isError)
                                }
                            }
                            toolArgsByMsgId.remove(msgId)
                            _toolExecutionStarts.value += sessionId to (_toolExecutionStarts.value[sessionId].orEmpty() - msgId)
                            _preparingToolArguments.value += sessionId to (_preparingToolArguments.value[sessionId].orEmpty() - event.id)
                            removeRunningTool(sessionId, msgId)
                            event.persisted?.complete(Unit)
                        }
                        is AgentEvent.Failed -> {
                            if (sessionJobs[sessionId] !== requestJob) return@collect
                            agentLiveNotificationManager.markCompletionOutcome(sessionId, failed = true)
                            failed = true
                            progressOutcome = "failed"
                            recoveryOutcome = RecoveryStatus.FAILED
                            if (goalActiveAtTurn) sessionUseCase.updateGoalStatus(sessionId, GoalStatus.BLOCKED)
                            setCompacting(sessionId, false)
                            setAgentState(sessionId, AgentUIState.Error(describeFailure(event)))
                            if (isSub) {
                                sessionUseCase.getSessionById(sessionId)?.parentId?.let { parentId ->
                                    subAgentEventBus.emit(SubAgentEvent(
                                        subSessionId = sessionId, parentSessionId = parentId,
                                        type = SubAgentEventType.FAILED, detail = event.error,
                                        eventId = "terminal-${ownedRun.id}", runId = ownedRun.id, generation = ownedRun.generation,
                                        parentGeneration = expectedSubAgentEvent?.parentGeneration
                                    ), finish = { recoveryRepository.finish(ownedRun.id, RecoveryStatus.FAILED) })
                                    terminalInteractionRecorded = true
                                }
                            }
                        }
                        AgentEvent.PlanRejected -> {
                            planRejected = true
                            progressOutcome = "interrupted"
                            recoveryOutcome = RecoveryStatus.ABANDONED
                            markPlanRejected(sessionId, ownedRun.id)
                            val parentId = currentSession.parentId
                            if (parentId != null) {
                                subAgentEventBus.emit(SubAgentEvent(
                                    subSessionId = sessionId, parentSessionId = parentId, type = SubAgentEventType.STOPPED,
                                    detail = context.getString(R.string.plan_approval_stopped), eventId = "terminal-${ownedRun.id}",
                                    runId = ownedRun.id, generation = ownedRun.generation,
                                    parentGeneration = expectedSubAgentEvent?.parentGeneration
                                ), finish = { recoveryRepository.finish(ownedRun.id, RecoveryStatus.ABANDONED, "PLAN_REJECTED") })
                                terminalInteractionRecorded = true
                            } else recoveryRepository.finish(ownedRun.id, RecoveryStatus.ABANDONED, "PLAN_REJECTED")
                            setAgentState(sessionId, AgentUIState.Idle)
                            _completedSessions.value -= sessionId
                            val session = sessionUseCase.getSessionById(sessionId)
                            if (session?.goalStatus == GoalStatus.ACTIVE.name) sessionUseCase.updateGoalStatus(sessionId, GoalStatus.PAUSED)
                        }
                        AgentEvent.Completed -> {
                            if (sessionJobs[sessionId] !== requestJob) return@collect
                            sawCompleted = true
                            setRetryState(sessionId, null)
                            setKeySwitchState(sessionId, null)
                            setRequestQueueState(sessionId, null)
                            setCompacting(sessionId, false)
                            if (planRejected || failed) return@collect
                            val inForeground = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                            if (!inForeground && agentSoundSettings.isEnabled()) showAgentCompletedNotification(modelRequest)
                        }
                    }
                }
            }

            private suspend fun finishTurn(ownedRun: RecoveryRun, frozenCapture: ProjectMemoryCapture) {
                if (sessionJobs[sessionId] !== requestJob || !requestJob.isActive || sessionId in deletedSessionIds) return
                turnSucceeded = sawCompleted && !failed && !planRejected
                if (turnSucceeded) {
                    if (acceptedRecoveryRun != null) frozenCapture.assertCurrent()
                    val parentId = currentSession.parentId
                    if (parentId != null) {
                        subAgentEventBus.emit(SubAgentEvent(
                            subSessionId = sessionId, parentSessionId = parentId, type = SubAgentEventType.COMPLETED,
                            eventId = "terminal-${ownedRun.id}", sourceMessageId = latestAssistantBodyId,
                            runMessageIds = runMessageIds.toSet(), runId = ownedRun.id, generation = ownedRun.generation,
                            parentGeneration = expectedSubAgentEvent?.parentGeneration
                        ), finish = { recoveryRepository.finish(ownedRun.id, RecoveryStatus.COMPLETED) })
                        terminalInteractionRecorded = true
                    } else if (!recoveryRepository.finish(ownedRun.id, RecoveryStatus.COMPLETED)) {
                        throw CancellationException("Recovery final state was not committed")
                    }
                    progressOutcome = "completed"
                    recoveryOutcome = RecoveryStatus.COMPLETED
                }
                sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
                if (sessionJobs[sessionId] !== requestJob || !requestJob.isActive || sessionId in deletedSessionIds) return
                val finishedState = _agentStates.value[sessionId]
                if (!failed && !planRejected && (finishedState is AgentUIState.Loading || finishedState is AgentUIState.Streaming)) {
                    agentLiveNotificationManager.markCompletionOutcome(sessionId, failed = false)
                    setAgentState(sessionId, AgentUIState.Result(WorkflowStatus.SUCCESS))
                    _completedSessions.value += sessionId
                }
                assistantStreams.clearCurrent(sessionId)
            }

            private suspend fun onCancelled() {
                val cancelledState = _agentStates.value[sessionId]
                val isOwnJob = sessionJobs[sessionId] === requestJob
                val recordedStop = externallyRecordedSubAgentStops.remove(sessionId)
                val rejected = recoveryRun?.id?.let { rejectedPlanRuns[sessionId] == it } == true
                if (isSubSession && !terminalInteractionRecorded && !recordedStop && !stopTarget.stopped && !rejected) {
                    withContext(NonCancellable) {
                        runCatching {
                            currentSession.parentId?.let { parentId ->
                                subAgentEventBus.recordForDisplay(SubAgentEvent(
                                    sessionId, parentId, SubAgentEventType.STOPPED,
                                    context.getString(R.string.agent_stopped_by_user),
                                    eventId = recoveryRun?.let { "terminal-${it.id}" } ?: UUID.randomUUID().toString(),
                                    runId = recoveryRun?.id, generation = recoveryRun?.generation,
                                    parentGeneration = expectedSubAgentEvent?.parentGeneration
                                ), finish = { recoveryRun?.let { recoveryRepository.finish(it.id, RecoveryStatus.INTERRUPTED) } ?: true })
                            }
                        }.onFailure { FileLogger.w(TAG, "Could not record interrupted subagent", it) }
                    }
                }
                FileLogger.d(TAG, "stream cancelled: sid=$sessionId isOwnJob=$isOwnJob state=$cancelledState")
                if (sessionJobs[sessionId] === requestJob && (cancelledState is AgentUIState.Loading || cancelledState is AgentUIState.Streaming)) {
                    setAgentState(sessionId, AgentUIState.Idle)
                    _completedSessions.value -= sessionId
                }
                if (goalActiveAtTurn) withContext(NonCancellable) {
                    runCatching {
                        val latest = sessionUseCase.getSessionById(sessionId)
                        if (latest != null && latest.executionGeneration == currentSession.executionGeneration &&
                            latest.goal == currentSession.goal && latest.goalStatus == GoalStatus.ACTIVE.name &&
                            isSessionFenceCurrent(sessionId, revision)) sessionUseCase.updateGoalStatus(sessionId, GoalStatus.PAUSED)
                    }.onFailure { FileLogger.w(TAG, "Could not pause stopped goal", it) }
                }
            }

            private suspend fun onFailure(e: Exception) {
                progressOutcome = "failed"
                recoveryOutcome = RecoveryStatus.FAILED
                if (goalActiveAtTurn && sessionJobs[sessionId] === requestJob) sessionUseCase.updateGoalStatus(sessionId, GoalStatus.BLOCKED)
                FileLogger.e(TAG, "executeAgentRequestStream 失败", e)
                if (sessionJobs[sessionId] === requestJob && sessionId !in deletedSessionIds) {
                    agentLiveNotificationManager.markCompletionOutcome(sessionId, failed = true)
                    setAgentState(sessionId, AgentUIState.Error(e.toUserMessage(context)))
                    _completedSessions.value -= sessionId
                }
                if (isSubSession) {
                    sessionUseCase.getSessionById(sessionId)?.parentId?.let { parentId ->
                        subAgentEventBus.emit(SubAgentEvent(
                            subSessionId = sessionId, parentSessionId = parentId, type = SubAgentEventType.FAILED,
                            detail = e.toUserMessage(context), eventId = recoveryRun?.let { "terminal-${it.id}" } ?: UUID.randomUUID().toString(),
                            runId = recoveryRun?.id, generation = recoveryRun?.generation,
                            parentGeneration = expectedSubAgentEvent?.parentGeneration
                        ), finish = { recoveryRun?.let { recoveryRepository.finish(it.id, RecoveryStatus.FAILED) } ?: true })
                    }
                }
            }

            private suspend fun cleanup() {
                withContext(NonCancellable) {
                    workflowFinished = true
                    startPendingTitle()
                    workflowInvocation?.close()
                    val rejected = recoveryRun?.id?.let { rejectedPlanRuns[sessionId] == it } == true
                    withContext(Dispatchers.IO) {
                        if (recoveryRun == null) acceptedRequestId?.let { id -> runCatching {
                            if (stopTarget.stopped) recoveryRepository.abandon(id) else recoveryRepository.awaitConfirmation(id)
                        } }
                        recoveryRun?.let { run -> runCatching {
                            when {
                                rejected -> recoveryRepository.finish(run.id, RecoveryStatus.ABANDONED, "PLAN_REJECTED")
                                stopTarget.stopped -> recoveryRepository.finish(run.id, RecoveryStatus.ABANDONED)
                                else -> recoveryRepository.finish(run.id, recoveryOutcome)
                            }
                        } }
                        progressCollector?.let { collector ->
                            runCatching { collector.save(progressOutcome) }
                            projectProgressTerminalTracker.release(sessionId, collector)
                        }
                    }
                    releaseQueueDrainFence(sessionId, requestJob)
                    val isOwnJob = sessionJobs[sessionId] === requestJob
                    FileLogger.d(TAG, "stream finally: sid=$sessionId isOwnJob=$isOwnJob state=${_agentStates.value[sessionId]}")
                    if (isOwnJob) {
                        if (isSubSession) subAgentEventBus.release(sessionId)
                        sessionJobs.remove(sessionId)
                        activeRecoveryRuns.remove(sessionId)
                        _runningTools.value -= sessionId
                        _preparingToolArguments.value -= sessionId
                        _toolExecutionStarts.value -= sessionId
                        assistantStreams.clearCurrent(sessionId)
                        setPreparingTool(sessionId, null)
                        setCompacting(sessionId, false)
                        setRetryState(sessionId, null)
                        setKeySwitchState(sessionId, null)
                        setRequestQueueState(sessionId, null)
                        if (sessionId !in _stoppingSessions.value && sessionId !in deletedSessionIds) {
                            if (planRejected) processNextInQueue(sessionId, queueDrainFence)
                            if (notificationSeqs.isEmpty() || agentNotificationCenter.peek(sessionId).none { it.seq in notificationSeqs }) flushPendingNotifications(sessionId, queueDrainFence)
                            val currentState = _agentStates.value[sessionId]
                            if (currentState !is AgentUIState.Error && currentState !is AgentUIState.Loading && currentState !is AgentUIState.Streaming) setAgentState(sessionId, AgentUIState.Idle)
                            if (currentState !is AgentUIState.Loading && currentState !is AgentUIState.Streaming) {
                                if (turnSucceeded) runCatching { maybeQueueGoalContinuation(sessionId, isGoalTurn, turnHadActivity, source.getOrThrow()) }
                                processNextInQueue(sessionId, queueDrainFence)
                            }
                        }
                    }
                }
            }
        }

        val job = managerScope.launch(start = CoroutineStart.LAZY) {
            if (!awaitReady(targetSessionId)) return@launch
            stopAllSettled.first { it }
            if (epoch != acceptanceEpoch) return@launch
            val sessionId = targetSessionId ?: requestAcceptance.withLock { ensureSession(projectRoot, source) }
            if (sessionId.isBlank()) {
                FileLogger.w(TAG, "工作区未就绪，跳过请求")
                return@launch
            }
            val revision = admissionRevision ?: unresolvedRevisions.getOrDefault(sessionId, 0)
            if (!isSessionFenceCurrent(sessionId, revision)) return@launch
            val requestJob = requireNotNull(coroutineContext[Job])
            if (targetSessionId == null && !admitSession(sessionId, requestJob, source, epoch,
                    reserveRequestOrder = acceptedRecoveryRun == null && recoveryRequestId == null, stopTarget = stopTarget) {
                    sessionJobs[sessionId] = requestJob
                }) {
                synchronized(admissionLock) {
                    if (enqueueIfResolvedBusy && requestJob.isActive && epoch == acceptanceEpoch &&
                        isSessionFenceCurrent(sessionId, revision) &&
                        runCatching { checkSource(source.getOrThrow()) }.isSuccess && isSessionBusy(sessionId)) {
                        enqueueCapturedRequest(request, modelRequest, currentFile, selectedCode, projectRoot, inputImages,
                            inputAttachments, isAutoTrigger, persistUserMessage, sessionId, subAgentInstructionId, acceptance,
                            QueueSubmissionFence(source, epoch, revision))
                    } else acceptance?.invoke(null)
                }
                return@launch
            }
            if (resolved != null) {
                requireSessionFence(sessionId, revision, projectRoot)
                val command = runResolvedCommand(resolved, request, sessionId, projectRoot, currentFile, selectedCode, source,
                    acceptedRecoveryRun, acceptedCapture, recoveryRequestId, acceptance,
                    AdmissionHandoff(requestJob, retainOwner = false))
                try {
                    command.join()
                } finally {
                    withContext(NonCancellable) { if (!command.isCompleted) command.cancelAndJoin() }
                }
                return@launch
            }
            if (sessionJobs[sessionId] !== requestJob) return@launch
            val queueDrainFence = rememberQueueDrainFence(sessionId, requestJob, source, epoch)
            val currentSession = sessionUseCase.getSessionById(sessionId)
            if (acceptedRecoveryRun == null && recoveryRequestId == null && !resuming && notificationSeqs.isNotEmpty()) {
                val profile = source.getOrThrow().workspaceRef?.profileId
                val original = currentSession?.workspaceRef?.profileId
                val available = recoveryRepository.unboundNotifications(sessionId, agentNotificationCenter.peek(sessionId))
                    .filter { it.matchesProfile(profile, original) }
                if (!available.map { it.seq }.containsAll(notificationSeqs)) return@launch
            }
            if (currentSession == null || currentSession.id != sessionId || currentSession.workspacePath != projectRoot ||
                acceptedRecoveryRun != null && currentSession.executionGeneration != acceptedRecoveryRun.generation ||
                epoch != acceptanceEpoch || sessionJobs[sessionId] !== requestJob) return@launch
            requireSessionFence(sessionId, revision, currentSession.workspacePath, currentSession.executionGeneration)
            suspend fun checkSessionIdentity() {
                val latest = requireSessionFence(sessionId, revision, currentSession.workspacePath, currentSession.executionGeneration)
                if (latest.workspaceRef != currentSession.workspaceRef || latest.workflowId != currentSession.workflowId) {
                    throw CancellationException("Session workflow or workspace binding changed")
                }
                checkSessionSource(latest, source.getOrThrow())
                if (sessionJobs[sessionId] !== requestJob || !requestJob.isActive) throw CancellationException("Session run owner changed")
            }
            if (expectedSubAgentEvent != null && !isCurrentSubAgentEvent(expectedSubAgentEvent)) {
                subAgentEventBus.release(sessionId)
                return@launch
            }
            if (currentSession.providerId.isNullOrBlank() || currentSession.model.isNullOrBlank()) {
                val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
                val defaultModel = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
                checkSessionIdentity()
                if (defaultProviderId != null && defaultModel != null) {
                    sessionUseCase.updateProviderModel(sessionId, defaultProviderId, defaultModel)
                    checkSessionIdentity()
                }
            }
            checkSessionIdentity()
            if (sessionJobs[sessionId] !== requestJob || epoch != acceptanceEpoch) return@launch
            FileLogger.d(TAG, "stream start: sid=$sessionId prevState=${_agentStates.value[sessionId]} isAutoTrigger=$isAutoTrigger")
            agentLiveNotificationManager.markSessionStarted(sessionId)
            setAgentState(sessionId, AgentUIState.Streaming)
            protectJob(requestJob)
            if (explicitInput) {
                turnStartedElapsed[sessionId] = SystemClock.elapsedRealtime()
            } else {
                turnStartedElapsed.putIfAbsent(sessionId, SystemClock.elapsedRealtime())
            }
            AdmittedTurn(sessionId, revision, requestJob, currentSession, queueDrainFence, ::checkSessionIdentity).run()
        }
        acceptance?.observe(job)
        if (targetSessionId == null) {
            startForSource(job, source)
        } else if (!admitSession(targetSessionId, job, source, epoch, handoff, notificationSeqs,
                reserveRequestOrder = acceptedRecoveryRun == null && recoveryRequestId == null,
                queuedRequestId = recoveryRequestId, stopTarget = stopTarget) {
                sessionJobs[targetSessionId] = job
                onAdmitted?.invoke()
            }) {
            job.cancel()
            return@withRequestAcceptance rejectedAdmission(acceptance)
        }
        job
    }

    // 项目记忆绑定可能长于本轮任务，校验闭包不能持有整个 AdmittedTurn 和历史消息。
    private fun bindTurnCapture(
        sourceCapture: ProjectMemoryCapture, checkSessionIdentity: suspend () -> Unit, parentEvent: SubAgentEvent?
    ): ProjectMemoryCapture {
        val baseCapture = ProjectMemoryCapture(sourceCapture.identity, sourceCapture.channelGeneration) {
            checkSessionIdentity()
            sourceCapture.assertCurrent()
            checkSessionIdentity()
        }
        if (parentEvent == null) return baseCapture
        return ProjectMemoryCapture(baseCapture.identity, baseCapture.channelGeneration) {
            baseCapture.assertCurrent()
            if (!isCurrentSubAgentEvent(parentEvent)) throw CancellationException("Subagent parent execution changed")
        }
    }

    fun resolveToolPermission(id: String, choice: PermissionChoice) {
        toolPermissionManager.resolve(id, choice)
    }

    fun resolveUserQuestion(id: String, answer: UserQuestionAnswer) {
        askUserQuestionManager.resolve(id, answer)
    }

    fun resolvePlanApproval(id: String, approved: Boolean, feedback: String = "") {
        val rejectedSession = if (approved) null else planApprovalManager.awaitingSessionIds.value.firstOrNull {
            planApprovalManager.pendingForSession(it)?.id == id
        }
        val rejectedRun = rejectedSession?.let(activeRecoveryRuns::get)
        if (planApprovalManager.resolve(id, PlanApprovalDecision(approved, if (approved) "" else feedback)) && rejectedSession != null) {
            markPlanRejected(rejectedSession, rejectedRun)
        }
    }

    suspend fun retireBackend(publication: ExecutionBackendRegistry.Publication, action: suspend () -> Unit) {
        backendJobFence.retire(publication, action)
    }

    fun stopAllAndCloseTerminal() {
        stopAllAgents()
        terminalSessionManager.tabs.value.map { it.id }.forEach { terminalSessionManager.closeTab(it) }
    }

    fun stopAllAgents() {
        acceptanceEpoch++
        val queueSessions = (queueMutations.keys + queueDrainFences.keys + deferredQueueDrains.keys + activeQueueDrainFences.keys).toSet()
        queueSessions.forEach { queueMutationRevisions[it] = queueMutationRevisions.getOrDefault(it, 0) + 1 }
        queueDrainFences.clear()
        deferredQueueDrains.clear()
        activeQueueDrainFences.clear()
        val jobs = synchronized(admissionLock) {
            (admissionOwners.values + sessionJobs.values + compressionCommandOwners.values + commandOwners.values +
                localCommandJobs.values.flatMap { it.toList() }).distinct().filter { !it.isCompleted }
        }
        compressionCommandOwners.clear()
        commandOwners.clear()
        val stoppedWorkspace = workspaceRepository?.currentWorkspaceRef()
        val stoppedPath = workspaceRepository?.currentWorkspacePath()
        val stoppedSessions = (sessionJobs.keys + _activeRequestSessions.value + _runningCommandSessions.value +
            _queuedRequests.value.filterValues { it.isNotEmpty() }.keys + queueMutations.keys +
            planApprovalManager.awaitingSessionIds.value + _recoveryBusySessions.value).toSet()
        val newlyStopping = synchronized(admissionLock) {
            (stoppedSessions - _stoppingSessions.value).also { next -> _stoppingSessions.update { it + next } }
        }
        planRejectedSessions.addAll(stoppedSessions)
        pendingNotificationStops++
        stopAllSettled.value = false
        managerScope.launch {
            try {
                if (!awaitReady()) return@launch
                val parents = stoppedSessions.mapNotNull { sessionUseCase.getSessionById(it)?.parentId }
                val affected = stoppedSessions + parents
                val recipients = affected.toMutableSet()
                if (workspaceRepository != null) {
                    recipients.clear()
                    if (stoppedWorkspace != null) for (id in affected + agentNotificationCenter.pendingRecipientIds()) {
                        val session = sessionUseCase.getSessionById(id) ?: continue
                        if (session.workspacePath != stoppedPath || !session.belongsToChatWorkspace(stoppedWorkspace)) continue
                        val original = session.workspaceRef?.profileId
                        if (id in affected || agentNotificationCenter.peek(id).any { it.matchesProfile(stoppedWorkspace.profileId, original) }) {
                            recipients.add(id)
                        }
                    }
                }
                planRejectedSessions.addAll(recipients)
                jobs.forEach { it.join() }
                for (id in recipients) {
                    recoveryRepository.holdSession(id, "USER_STOPPED")
                    recoveryRepository.discardUnboundNotifications(id, agentNotificationCenter, stoppedWorkspace?.profileId,
                        sessionUseCase.getSessionById(id)?.workspaceRef?.profileId)
                }
            } finally {
                pendingNotificationStops--
                synchronized(admissionLock) { _stoppingSessions.update { it - newlyStopping } }
                if (pendingNotificationStops == 0) stopAllSettled.value = true
            }
        }
        _queuedRequests.value.forEach { (id, requests) ->
            recordCancelledSubAgentInstructions(id, requests)
            requests.mapNotNull { it.recoveryRequestId }.forEach { requestId ->
                managerScope.launch { recoveryRepository.abandon(requestId) }
            }
        }
        _queuedRequests.value = emptyMap()
        queuedSources.clear()
        goalEmptyTurnCounts.clear()
        val activeSubIds = subAgentEventBus.activeSubSessionIds.value.toList()
        activeSubIds.forEach { subAgentEventBus.release(it) }
        activeSubIds.forEach { id ->
            if (_subAgentCards.value.containsKey(id)) markSubAgentFinished(id, SubAgentCardStatus.STOPPED)
        }
        jobs.forEach { it.cancel() }
        sessionJobs.clear()
        _runningCommandSessions.value = emptySet()
        _agentStates.value = _agentStates.value.mapValues { AgentUIState.Idle }
        assistantStreams.clearAll()
        _runningTools.value = emptyMap()
        _retryStates.value = emptyMap()
        _requestQueueStates.value = emptyMap()
        compactionOwners.clear()
        _compactionProgress.value = emptyMap()
        _compactingSessions.value = emptyMap()
    }

    internal fun stopOwnedSubAgent(parentId: String, childId: String, stillSelected: () -> Boolean) {
        val target = subAgentEventBus.stopTarget(childId)
        managerScope.launch {
            val parent = sessionUseCase.getSessionById(parentId) ?: return@launch
            val child = sessionUseCase.getSessionById(childId) ?: return@launch
            if (!stillSelected() || !child.isStoredChildOf(parent)) return@launch
            subAgentEventBus.emit(SubAgentEvent(childId, parentId, SubAgentEventType.STOPPED,
                context.getString(R.string.agent_stopped_by_user), origin = "PARENT", stopTarget = target,
                generation = child.executionGeneration, parentGeneration = parent.executionGeneration))
        }
    }

    fun stopAgentSession(sessionId: String) = stopAgentSession(sessionId, queueAlreadyFenced = false)

    private fun stopAgentSession(sessionId: String, queueAlreadyFenced: Boolean) {
        if (sessionId in _stoppingSessions.value) return
        if (!queueAlreadyFenced) queueMutationRevisions[sessionId] = queueMutationRevisions.getOrDefault(sessionId, 0) + 1
        if (!queueAlreadyFenced && sessionId in queueMutations) planRejectedSessions.add(sessionId)
        synchronized(admissionLock) {
            if (subAgentEventBus.pendingSpawn(sessionId) != null) {
                subAgentEventBus.release(sessionId)
                return
            }
        }
        val commandJob = commandOwners[sessionId]
        val controls = localCommandJobs[sessionId].orEmpty().toList()
        val job = sessionJobs[sessionId] ?: compressionCommandOwners[sessionId] ?: commandJob ?: controls.firstOrNull { !it.isCompleted }
            ?: synchronized(admissionLock) { admissionOwners[sessionId] } ?: return
        if (job.isCompleted) return
        synchronized(admissionLock) {
            if (sessionId in _stoppingSessions.value) return
            _stoppingSessions.update { it + sessionId }
        }
        setRequestQueueState(sessionId, null)
        if (planApprovalManager.pendingForSession(sessionId) != null) planRejectedSessions.add(sessionId)
        val stopDrainFence = queueDrainFence(sessionId).let {
            if (it.source != null) it else queueDrainFence(sessionId, captureSource())
        }
        subAgentEventBus.release(sessionId)
        val runningTools = _runningTools.value[sessionId]?.values?.toList() ?: emptyList()
        val toolStartsAtStop = _toolExecutionStarts.value[sessionId].orEmpty()
        val stoppedElapsed = SystemClock.elapsedRealtime()
        val partialReply = assistantStreams.active(sessionId)
        val pendingPermission = toolPermissionManager.pendingForSession(sessionId)
        val recoveryAtStop = activeRecoveryRuns[sessionId]
        val stoppedText = context.getString(R.string.agent_stopped_by_user)
        FileLogger.d(TAG, "stopAgent: sid=$sessionId runningTools=${runningTools.size} pendingPerm=${pendingPermission?.id} state=${_agentStates.value[sessionId]}")
        job.cancel()
        if (commandJob !== job) commandJob?.cancel()
        controls.forEach { it.cancel() }
        managerScope.launch {
            var sessionExists = false
            try {
                job.join()
                commandJob?.join()
                controls.forEach { it.join() }
                sessionExists = sessionUseCase.getSessionById(sessionId) != null
                if (!sessionExists) return@launch
                if (recoveryAtStop == null && runningTools.isNotEmpty()) {
                    runningTools.forEach { running ->
                        val partial = running.text.trimEnd()
                        val content = if (partial.isNotEmpty()) "$partial\n\n$stoppedText" else stoppedText
                        messagePersistenceUseCase.persist(
                            sessionId = sessionId,
                            role = MessageRole.TOOL,
                            content = content,
                            id = running.messageId,
                            toolCallId = running.messageId.removePrefix("tool_"),
                            toolName = running.toolName.ifBlank { null },
                            toolArgs = running.toolArgs.ifBlank { toolArgsByMsgId[running.messageId] },
                            isError = true,
                            toolDurationMs = toolStartsAtStop[running.messageId]?.let { (stoppedElapsed - it).coerceAtLeast(0L) }
                        )
                        toolArgsByMsgId.remove(running.messageId)
                    }
                } else if (recoveryAtStop == null && partialReply != null &&
                    (!partialReply.content.isNullOrEmpty() || !partialReply.reasoning.isNullOrEmpty())) {
                    val partial = partialReply.content.orEmpty().trimEnd()
                    val content = if (partial.isNotEmpty()) "$partial\n\n$stoppedText" else stoppedText
                    messagePersistenceUseCase.persist(sessionId = sessionId, role = MessageRole.ASSISTANT,
                        id = partialReply.streamId, content = content, reasoning = partialReply.reasoning?.takeIf { it.hasVisibleContent() })
                }
                if (recoveryAtStop == null && pendingPermission != null) {
                    messagePersistenceUseCase.persist(
                        sessionId = sessionId,
                        role = MessageRole.TOOL,
                        content = stoppedText,
                        id = "tool_${pendingPermission.id}",
                        toolCallId = pendingPermission.id,
                        toolName = pendingPermission.toolName,
                        isError = true
                    )
                }
            } finally {
                if (sessionExists && sessionJobs[sessionId]?.isCompleted != false) {
                    setAgentState(sessionId, AgentUIState.Idle)
                    _runningTools.value -= sessionId
                    assistantStreams.clearCurrent(sessionId)
                    setCompacting(sessionId, false)
                    setRetryState(sessionId, null)
                }
                synchronized(admissionLock) { _stoppingSessions.update { it - sessionId } }
                if (sessionExists) {
                    val drainFence = stopDrainFence.copy(source = queueDrainFence(sessionId).source ?: stopDrainFence.source)
                    processNextInQueue(sessionId, drainFence)
                    flushPendingNotifications(sessionId, drainFence)
                }
            }
        }
    }

    private fun clearSessionRuntimeState(sessionId: String) {
        acceptanceEpoch++
        deletedSessionIds.add(sessionId)
        queueMutationRevisions.remove(sessionId)
        rejectedPlanRuns.remove(sessionId)
        consumeQueueDrain(sessionId)
        activeQueueDrainFences.remove(sessionId)
        messagePersistenceUseCase.releaseSessionCache(sessionId)
        activeRecoveryRuns.remove(sessionId)
        _consumedRecoveryTargets.value = _consumedRecoveryTargets.value.filterValues { it.sessionId != sessionId }
        projectMemoryRuntimeBindings.release(sessionId)
        managerScope.launch(Dispatchers.IO) { projectMemoryJournal.clearSession(sessionId) }
        projectProgressTerminalTracker.clearSession(sessionId)
        compressionCommandOwners.remove(sessionId)?.cancel()
        commandOwners.remove(sessionId)?.cancel()
        localCommandJobs[sessionId].orEmpty().forEach { it.cancel() }
        _runningCommandSessions.value -= sessionId
        setCompacting(sessionId, false)
        _preparingToolArguments.value -= sessionId
        _toolExecutionStarts.value -= sessionId
        _subAgentWaitingSlots.value -= sessionId
        turnStartedElapsed.remove(sessionId)
        subAgentEventBus.release(sessionId)
        if (sessionJobs[sessionId]?.isCompleted == false) externallyRecordedSubAgentStops.add(sessionId)
        managerScope.launch { agentNotificationCenter.clear(sessionId) }
        _queuedRequests.value[sessionId].orEmpty().forEach { queuedSources.remove(it.recoveryRequestId ?: it.id) }
        _queuedRequests.value -= sessionId
        sessionJobs[sessionId]?.cancel()
        sessionJobs.remove(sessionId)
        _agentStates.value -= sessionId
        assistantStreams.clearSession(sessionId)
        _runningTools.value -= sessionId
        _retryStates.value -= sessionId
        setRequestQueueState(sessionId, null)
        setGenerationSpeed(sessionId, null)
        _deletedSessions.value += sessionId
    }

    private fun assertManagementIdle(ids: Set<String>) {
        val busy = ids.filterTo(linkedSetOf()) { id ->
            sessionJobs[id]?.isCompleted == false || commandOwners[id]?.isCompleted == false ||
                localCommandJobs[id].orEmpty().any { !it.isCompleted } ||
                compressionCommandOwners[id]?.isCompleted == false || compactionOwners[id]?.job?.isCompleted == false ||
                id in _compactingSessions.value || id in _runningCommandSessions.value || id in _recoveryBusySessions.value ||
                id in activeRecoveryRuns || id in _stoppingSessions.value || id in queueMutations ||
                !_queuedRequests.value[id].isNullOrEmpty() || pendingSessionEvents.getOrDefault(id, 0) != 0 || id in managementEventConflicts ||
                id in toolPermissionManager.awaitingSessionIds.value || toolPermissionManager.pendingForSession(id) != null ||
                id in planApprovalManager.awaitingSessionIds.value || planApprovalManager.pendingForSession(id) != null ||
                askUserQuestionManager.pendingQuestion.value?.sessionId == id || id in _subAgentWaitingSlots.value ||
                id in subAgentEventBus.activeSubSessionIds.value ||
                terminalSessionProvider.listAllOwnedTabs(RuntimeOwner(RuntimeOwnerKind.AGENT, id)).isNotEmpty()
        }
        if (busy.isNotEmpty() || !stopAllSettled.value) throw SessionManagementException(SessionManagementFailure.BUSY, busy.ifEmpty { ids })
    }

    private suspend fun manageSessions(
        ids: Set<String>,
        action: suspend (SessionManagementSnapshot) -> Set<String>
    ): Set<String> = withContext(managerScope.coroutineContext.minusKey(Job)) {
        if (!awaitReady()) throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, ids)
        val snapshot = managementMutex.withLock {
            val selected = sessionUseCase.managementSnapshot(ids.toSet())
            if (selected.ids.any { it in managedSessions }) throw SessionManagementException(SessionManagementFailure.BUSY, selected.ids)
            assertManagementIdle(selected.ids)
            managedSessions += selected.ids
            selected.ids.forEach { id ->
                managementRevisions[id] = managementRevisions.getOrDefault(id, 0) + 1
                queueMutationRevisions[id] = queueMutationRevisions.getOrDefault(id, 0) + 1
                consumeQueueDrain(id)
            }
            selected
        }
        try {
            currentCoroutineContext().ensureActive()
            assertManagementIdle(snapshot.ids)
            action(snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SessionManagementException) {
            throw failure
        } catch (failure: Exception) {
            throw SessionManagementException(SessionManagementFailure.STORAGE_FAILURE, snapshot.ids, failure)
        } finally {
            managedSessions -= snapshot.ids
            managementEventConflicts -= snapshot.ids
        }
    }

    suspend fun setSessionWorkflow(sessionId: String, workflowId: String?): Boolean {
        val source = captureSource().getOrThrow()
        val selected = workflowId?.takeUnless { it == com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID }
        if (selected != null && workflowRegistry?.findDescriptor(selected) == null) return false
        var changed = false
        manageSessions(setOf(sessionId)) { snapshot ->
            checkSource(source)
            sessionUseCase.checkManagementReady(snapshot)
            val session = snapshot.sessions.singleOrNull { it.id == sessionId } ?: return@manageSessions emptySet()
            val ref = session.workspaceRef
            if (ref == null || !source.matchesChat(session)) {
                return@manageSessions emptySet()
            }
            if (selected != null && workflowRegistry?.findDescriptor(selected) == null) return@manageSessions emptySet()
            changed = sessionUseCase.updateWorkflow(sessionId, ref, session.executionGeneration, selected, null)
            if (changed) {
                sessionUseCase.revokeManagementPermissions(snapshot.ids)
                snapshot.ids.forEach { releaseManagedRuntimeState(it, deleted = false) }
            }
            checkSource(source)
            if (changed) snapshot.ids else emptySet()
        }
        return changed
    }

    suspend fun associateLegacySession(sessionId: String): Boolean {
        val source = captureSource().getOrThrow()
        val ref = source.workspaceRef ?: return false
        var changed = false
        manageSessions(setOf(sessionId)) { snapshot ->
            checkSource(source)
            if (snapshot.sessions.any { it.hasInvalidWorkspaceIdentity || it.workspaceRef != null }) return@manageSessions emptySet()
            val root = snapshot.sessions.singleOrNull { it.id == sessionId } ?: return@manageSessions emptySet()
            if (source.workspaceSelection?.workspace?.path != root.workspacePath) return@manageSessions emptySet()
            val capture = if (snapshot.ids.any { chatSessionDao.hasPendingRecovery(it) }) {
                projectMemoryIdentityResolver.capture(root.workspacePath)?.let { freezeCapture(it, source) }
            } else null
            val associated = sessionUseCase.associateLegacySessionsForManagement(snapshot, ref, capture) {
                checkSource(source)
                assertManagementIdle(snapshot.ids)
            }
            changed = associated.isNotEmpty()
            if (changed) {
                sessionUseCase.revokeManagementPermissions(snapshot.ids)
                snapshot.ids.forEach { releaseManagedRuntimeState(it, deleted = false) }
            }
            checkSource(source)
            associated.toSet()
        }
        return changed
    }

    suspend fun moveSessionsForManagement(
        ids: Set<String>, targetWorkspacePath: String, validateTarget: () -> Unit
    ): Set<String> = moveSessionsForManagement(ids, targetWorkspacePath, null, validateTarget)

    suspend fun moveSessionsForManagement(
        ids: Set<String>, targetWorkspacePath: String,
        targetWorkspaceRef: com.aicode.feature.workspace.domain.model.WorkspaceRef?, validateTarget: () -> Unit
    ): Set<String> = manageSessions(ids) { snapshot ->
        if (targetWorkspacePath.isBlank() || snapshot.sessions.any {
                it.hasInvalidWorkspaceIdentity || if (targetWorkspaceRef == null) it.workspacePath == targetWorkspacePath
                    else it.belongsToChatWorkspace(targetWorkspaceRef)
            }) {
            throw SessionManagementException(SessionManagementFailure.INVALID_TARGET, snapshot.ids)
        }
        val operationJob = currentCoroutineContext()[Job]
        fun validate() {
            assertManagementIdle(snapshot.ids)
            try {
                validateTarget()
            } catch (failure: Exception) {
                if (failure is CancellationException && operationJob?.isActive == false) throw failure
                throw SessionManagementException(SessionManagementFailure.INVALID_TARGET, snapshot.ids, failure)
            }
        }
        validate()
        if (targetWorkspaceRef == null) sessionUseCase.moveForManagement(snapshot, targetWorkspacePath, ::validate)
        else sessionUseCase.moveForManagement(snapshot, targetWorkspacePath, targetWorkspaceRef, ::validate)
        val moved = snapshot.copy(sessions = snapshot.sessions.map {
            it.copy(workspacePath = targetWorkspacePath, executionGeneration = it.executionGeneration + 1,
                backendInstanceId = targetWorkspaceRef?.backendInstanceId ?: it.backendInstanceId,
                workspaceId = targetWorkspaceRef?.workspaceId ?: it.workspaceId,
                autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING)
        })
        try {
            validate()
            cleanManagedBindings(moved)
            sessionUseCase.finishMoveForManagement(moved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw SessionManagementException(SessionManagementFailure.CLEANUP_PENDING, moved.ids, failure)
        }
        moved.ids
    }

    suspend fun retryPendingWorkspaceMoveForManagement(ids: Set<String>): Set<String> = manageSessions(ids) { snapshot ->
        if (snapshot.sessions.any { it.autoDispatchBlockedReason != WORKSPACE_MOVE_PENDING }) {
            throw SessionManagementException(SessionManagementFailure.CHANGED, snapshot.ids)
        }
        try {
            cleanManagedBindings(snapshot)
            sessionUseCase.finishMoveForManagement(snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw SessionManagementException(SessionManagementFailure.CLEANUP_PENDING, snapshot.ids, failure)
        }
        snapshot.ids
    }

    private suspend fun cleanManagedBindings(snapshot: SessionManagementSnapshot) {
        assertManagementIdle(snapshot.ids)
        sessionUseCase.checkManagementReady(snapshot, pendingMove = true)
        sessionUseCase.revokeManagementPermissions(snapshot.ids)
        withContext(Dispatchers.IO) {
            for (id in snapshot.ids) {
                currentCoroutineContext().ensureActive()
                projectMemoryJournal.clearSession(id)
            }
        }
        currentCoroutineContext().ensureActive()
        assertManagementIdle(snapshot.ids)
        snapshot.ids.forEach { id ->
            checkpointManager.setActiveCheckpointId(id, null)
            releaseManagedRuntimeState(id, deleted = false)
        }
    }

    private fun releaseManagedRuntimeState(id: String, deleted: Boolean) {
        consumeQueueDrain(id)
        activeQueueDrainFences.remove(id)
        messagePersistenceUseCase.releaseSessionCache(id)
        fileVersions.clearSession(id)
        projectMemoryRuntimeBindings.release(id)
        projectProgressTerminalTracker.clearSession(id, permanently = deleted)
        agentWorkflow.discardCompactionCheckpoint(id)
        activeRecoveryRuns.remove(id)
        _consumedRecoveryTargets.value = _consumedRecoveryTargets.value.filterValues { it.sessionId != id }
        planRejectedSessions.remove(id)
        rejectedPlanRuns.remove(id)
        goalEmptyTurnCounts.remove(id)
        _resolvedSessions.value = _resolvedSessions.value.filterValues { it != id }
        _agentStates.value -= id
        _completedSessions.value -= id
        _subAgentCards.value -= id
        clearContextUsage(id)
        _statusGenerations.update { it - id }
        _preparingToolArguments.value -= id
        _toolExecutionStarts.value -= id
        _preparingTools.value -= id
        _runningTools.value -= id
        assistantStreams.clearSession(id)
        _reasoningDurations.value -= id
        _retryStates.value -= id
        _keySwitchStates.value -= id
        _requestQueueStates.value -= id
        _generationSpeeds.value -= id
        turnStartedElapsed.remove(id)
        if (deleted) {
            deletedSessionIds.add(id)
            _deletedSessions.value += id
            subAgentEventBus.release(id)
        }
    }

    suspend fun deleteSessionsForManagement(ids: Set<String>): Set<String> = manageSessions(ids) { snapshot ->
        sessionUseCase.checkManagementReady(snapshot)
        sessionUseCase.revokeManagementPermissions(snapshot.ids)
        sessionUseCase.deleteForManagement(snapshot) { assertManagementIdle(snapshot.ids) }
        withContext(NonCancellable) {
            snapshot.ids.forEach { releaseManagedRuntimeState(it, deleted = true) }
            withContext(Dispatchers.IO) {
                for (id in snapshot.ids) {
                    projectMemoryJournal.clearSession(id)
                    checkpointManager.clearSessionCheckpoints(id)
                }
            }
        }
        snapshot.ids
    }

    suspend fun deleteSessions(ids: Set<String>, notifyParent: Boolean = false): Set<String> {
        val fixedIds = ids.toSet()
        return managerScope.async {
            if (fixedIds.isEmpty() || !awaitReady()) return@async emptySet()
            if (fixedIds.any { it in managedSessions }) throw SessionManagementException(SessionManagementFailure.BUSY, fixedIds)
            val allDeletedIds = mutableSetOf<String>()
            fixedIds.forEach { id ->
                if (notifyParent) {
                    allDeletedIds += deleteSessionNow(id)
                } else {
                    deletedSessionIds.add(id)
                    val deletedSession = sessionUseCase.getSessionById(id)
                    if (deletedSession?.parentId != null) subAgentEventBus.release(id)
                    allDeletedIds.addAll(deleteSessionRecords(id))
                }
            }
            if (!notifyParent) allDeletedIds.forEach { clearSessionRuntimeState(it) }
            allDeletedIds.toSet()
        }.await()
    }

    suspend fun deleteSession(id: String): Set<String> = managerScope.async {
        if (!awaitReady(id)) return@async emptySet()
        if (id in managedSessions) throw SessionManagementException(SessionManagementFailure.BUSY, setOf(id))
        deleteSessionNow(id)
    }.await()

    private suspend fun deleteSessionRecords(id: String): Set<String> {
        val deleted = try {
            sessionUseCase.deleteSession(id).toSet()
        } catch (failure: SessionManagementException) {
            if (failure.failure != SessionManagementFailure.CHANGED) throw failure
            emptySet()
        }
        if (id !in deleted) {
            deletedSessionIds.remove(id)
            setAgentState(id, AgentUIState.Error(context.getString(R.string.session_mgmt_operation_failed)))
        } else {
            deleted.forEach { checkpointManager.clearSessionCheckpoints(it) }
        }
        return deleted
    }

    private suspend fun deleteSessionNow(id: String): Set<String> {
        deletedSessionIds.add(id)
        val deletedSession = sessionUseCase.getSessionById(id)
        deletedSession?.parentId?.let { parentId ->
            subAgentEventBus.recordForDisplay(SubAgentEvent(
                id, parentId, SubAgentEventType.DELETED,
                context.getString(R.string.subagent_interaction_deleted_notice), origin = "USER"
            ))
        }
        val stoppedSubAgent = deletedSession?.takeIf { it.parentId != null && subAgentEventBus.release(id) }
        val deletedIds = deleteSessionRecords(id)
        if (deletedIds.isEmpty()) return emptySet()
        deletedIds.forEach { clearSessionRuntimeState(it) }
        stoppedSubAgent?.let { sub ->
            notifyParentSubAgentFinished(
                parentSessionId = sub.parentId!!,
                subSessionId = sub.id,
                title = sub.title,
                outcome = NotificationOutcome.STOPPED,
                detail = "用户删除了这个子代理会话，任务未完成，其对话记录已不可读取。"
            )
        }
        return deletedIds
    }

    suspend fun rewind(sessionId: String, messageId: String, option: RewindOption): RewindResult? {
        val revision = managementRevisions.getOrDefault(sessionId, 0)
        val source = captureSource()
        val admission = CompletableDeferred<Boolean>()
        val jobs = synchronized(admissionLock) {
            if (sessionId in managedSessions || sessionId in deletedSessionIds || sessionId in _stoppingSessions.value) return null
            rewindAdmissionGates[sessionId] = admission
            _stoppingSessions.update { it + sessionId }
            acceptanceEpoch++
            queueMutationRevisions[sessionId] = queueMutationRevisions.getOrDefault(sessionId, 0) + 1
            _queuedRequests.value[sessionId].orEmpty().forEach { queuedSources.remove(it.recoveryRequestId ?: it.id) }
            _queuedRequests.value += sessionId to emptyList()
            listOfNotNull(admissionOwners[sessionId], sessionJobs[sessionId], compressionCommandOwners[sessionId], commandOwners[sessionId])
                .plus(localCommandJobs[sessionId].orEmpty()).distinct()
        }
        return managerScope.async(start = CoroutineStart.UNDISPATCHED) {
            var completed = false
            val drainFence = queueDrainFence(sessionId, source)
            try {
                if (!trackSource(requireNotNull(coroutineContext[Job]), source)) return@async null
                jobs.forEach { it.cancel() }
                val expected = try {
                    if (!awaitReady(sessionId)) return@async null
                    requireSessionFence(sessionId, revision).also { checkSessionSource(it, source.getOrThrow()) }
                } finally {
                    withContext(NonCancellable) { jobs.forEach { it.join() } }
                }
                val fixed = source.getOrThrow()
                val current = requireSessionFence(sessionId, revision, expected.workspacePath, expected.executionGeneration)
                checkSessionSource(current, fixed)
                val profile = fixed.workspaceRef?.profileId
                if (profile != null && option != RewindOption.RESTORE_CONVERSATION) {
                    val environments = checkpointDao.restoreEnvironments(sessionId, messageId)
                    checkSessionSource(current, fixed)
                    val expected = ProjectMemoryIdentity("local_proot", projectRoot = current.workspacePath, profileId = profile)
                    if (environments.any { saved ->
                            if (saved.isEmpty()) current.workspaceRef != fixed.workspaceRef
                            else runCatching { recoveryCodec.decodeFromString<ProjectMemoryIdentity>(saved) }.getOrNull() != expected
                        }) {
                        setAgentState(sessionId, AgentUIState.Error(context.getString(R.string.checkpoint_container_mismatch)))
                        return@async null
                    }
                }
                agentNotificationCenter.clear(sessionId)
                if (!recoveryRepository.invalidateSession(sessionId, "rewind")) throw CancellationException("Session no longer exists")
                val invalidated = requireSessionFence(sessionId, revision, expected.workspacePath, expected.executionGeneration + 1)
                    .also { checkSessionSource(it, fixed) }
                agentWorkflow.discardCompactionCheckpoint(sessionId)
                projectMemoryRuntimeBindings.release(sessionId)
                projectProgressTerminalTracker.clearSession(sessionId)
                _runningCommandSessions.value -= sessionId
                sessionJobs.remove(sessionId)
                setAgentState(sessionId, AgentUIState.Idle)
                _runningTools.value -= sessionId
                assistantStreams.clearSession(sessionId)
                setCompacting(sessionId, false)
                clearContextUsage(sessionId)
                setGenerationSpeed(sessionId, null)
                setRetryState(sessionId, null)
                checkpointManager.setActiveCheckpointId(sessionId, null)
                val checkpoint = checkpointDao.getCheckpointBySessionAndMessage(sessionId, messageId)
                val targetMsgEntity = agentMessageDao.getMessageById(messageId) ?: return@async null
                if (targetMsgEntity.sessionId != sessionId || targetMsgEntity.isCompactionMarker || targetMsgEntity.isContextSummary) return@async null
                val attachments = targetMsgEntity.toUIMessage().attachments.map { it.copy() }
                var conflicts = emptyList<String>()
                var fillPrompt: String? = null
                val fixedSource = source.getOrThrow()
                checkSource(fixedSource)
                val entity = requireSessionFence(sessionId, revision, invalidated.workspacePath, invalidated.executionGeneration)
                checkSessionSource(entity, fixedSource)
                val capture = projectMemoryIdentityResolver.capture(entity.workspacePath)?.let { freezeCapture(it, fixedSource) } ?: return@async null
                capture.assertCurrent()
                if (option != RewindOption.RESTORE_CONVERSATION && checkpoint != null) {
                    val execution = workspaceExecutionContextFactory.freeze(
                        capture,
                        RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId),
                        checkSource = { checkSource(fixedSource) }
                    )
                    capture.assertCurrent()
                    withContext(execution) {
                        conflicts = checkpointManager.restoreCodeToCheckpoint(sessionId, checkpoint.id).skipped.toList()
                    }
                }
                capture.assertCurrent()
                checkSessionSource(requireSessionFence(sessionId, revision, entity.workspacePath, entity.executionGeneration), fixedSource)
                if (option != RewindOption.RESTORE_CODE) {
                    messagePersistenceUseCase.rewindConversation(sessionId, targetMsgEntity.timestamp)
                    estimateRewoundContext(entity, fixedSource, revision)
                    fillPrompt = targetMsgEntity.content
                }
                checkSessionSource(requireSessionFence(sessionId, revision, entity.workspacePath, entity.executionGeneration), fixedSource)
                completed = true
                admission.complete(true)
                RewindResult(fillPrompt, attachments, conflicts)
            } finally {
                synchronized(admissionLock) {
                    rewindAdmissionGates.remove(sessionId)
                    _stoppingSessions.update { it - sessionId }
                }
                admission.complete(false)
                if (completed) {
                    processNextInQueue(sessionId, drainFence)
                    flushPendingNotifications(sessionId, drainFence)
                }
            }
        }.await()
    }

    private suspend fun estimateRewoundContext(session: ChatSessionEntity, source: RunSource, revision: Long) {
        val sid = session.id
        val calculating = RewindContextUsage.Calculating()
        _rewindContextUsages.update { it + (sid to calculating) }
        try {
            checkSessionSource(session, source)
            val before = agentMessageDao.getMessagesBySessionOnce(sid)
            val history = messagePersistenceUseCase.buildHistory(sid, SessionUseCase.PENDING_TOOL_MARKER)
            val domain = session.toDomain()
            val definition = session.takeIf { it.parentId != null }?.subagentType?.let {
                withContext(Dispatchers.IO) { agentDefinitionRepository.findIncludingDisabled(it) }
            }
            val snapshot = AgentContext(null, null, session.workspacePath, null, history = history, sessionId = sid,
                goal = domain.goal, goalStatus = domain.goalStatus, reasoningEffort = domain.reasoningEffort?.apiValue,
                agentDefinition = definition, isSubagent = session.parentId != null)
            val workflow = workflowRegistry?.resolve(session.workflowId, agentWorkflow) ?: agentWorkflow
            val estimate = workflow.estimateContextUsage(snapshot,
                effectiveSessionTools(definition, session.parentId != null, domain.goalStatus == GoalStatus.ACTIVE)) ?: return
            // The history read can suspend across a source change, including an A → B → A round trip.
            val unchanged = agentMessageDao.getMessagesBySessionOnce(sid) == before
            val current = requireSessionFence(sid, revision, session.workspacePath, session.executionGeneration)
            currentCoroutineContext().ensureActive()
            checkSessionSource(current, source)
            if (!unchanged || current.providerId != session.providerId || current.model != session.model ||
                current.workflowId != session.workflowId || current.workspaceRef != session.workspaceRef) return
            val ready = RewindContextUsage.Ready(estimate, session.workspaceRef, session.workspacePath, session.executionGeneration)
            _rewindContextUsages.update { if (it[sid] === calculating) it + (sid to ready) else it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            FileLogger.w(TAG, "Context usage estimate after rewind is unavailable", failure)
        } finally {
            _rewindContextUsages.update { if (it[sid] === calculating) it - sid else it }
        }
    }

    fun initProject(
        sessionId: String?, workspacePath: String, prompt: String,
        currentFile: String? = null, selectedCode: String? = null
    ): Job = executeAdmittedRequest(request = prompt, currentFile = currentFile, selectedCode = selectedCode,
        projectRoot = workspacePath, targetSessionId = sessionId, isAutoTrigger = true, userInvokedPrompt = true)

    fun runSkill(
        sessionId: String?, workspacePath: String, skill: Skill, args: String,
        currentFile: String? = null, selectedCode: String? = null
    ): Job = executeAdmittedRequest(request = SlashCommandRegistry.buildSkillPrompt(skill.copy(requiredTools = skill.requiredTools.toList()), args),
        currentFile = currentFile, selectedCode = selectedCode, projectRoot = workspacePath, targetSessionId = sessionId,
        isAutoTrigger = true, userInvokedPrompt = true)

    fun showUsage(sessionId: String?, workspacePath: String): Job = launchLocalCommand(sessionId, workspacePath) { sid, source -> showUsageNow(sid, source) }

    fun setSessionGoal(sid: String, rawArgs: String): Job = launchLocalCommand(sid, null) { id, source -> setSessionGoalNow(id, rawArgs, source) }

    fun setGoalPaused(sid: String, paused: Boolean): Job = launchLocalCommand(sid, null) { id, source -> if (paused) pauseGoal(id, source) else resumeGoal(id, source) }

    fun clearGoal(sid: String): Job = launchLocalCommand(sid, null) { id, source -> clearGoalNow(id, source) }

    private fun launchLocalCommand(sessionId: String?, workspacePath: String?, action: suspend (String, RunSource) -> Unit): Job {
        if (sessionId != null && (sessionId in managedSessions || sessionId in deletedSessionIds)) {
            return Job().apply { cancel(CancellationException("Session is being managed")) }
        }
        val revision = sessionId?.let { managementRevisions.getOrDefault(it, 0) }
        val unresolvedRevisions = if (sessionId == null) managementRevisions.toMap() else emptyMap()
        val epoch = acceptanceEpoch
        val source = captureSource()
        val job = managerScope.launch(start = CoroutineStart.LAZY) {
            var sid = sessionId
            var drainFence = sessionId?.let { queueDrainFence(it, source).copy(epoch = epoch) }
            val owner = requireNotNull(coroutineContext[Job])
            protectJob(owner)
            try {
                if (!awaitReady(sid)) return@launch
                stopAllSettled.first { it }
                if (epoch != acceptanceEpoch) return@launch
                sid = sid ?: requestAcceptance.withLock { ensureSession(workspacePath.orEmpty(), source) }
                if (sid.isBlank() || sid in managedSessions || sid in deletedSessionIds) return@launch
                val expectedRevision = revision ?: unresolvedRevisions.getOrDefault(sid, 0)
                val expected = requireSessionFence(sid, expectedRevision, workspacePath)
                if (sessionId == null && !registerLocalCommand(sid, owner, source, epoch)) return@launch
                if (owner !in localCommandJobs[sid].orEmpty()) return@launch
                drainFence = queueDrainFence(sid, source).copy(epoch = epoch)
                val fixedSource = source.getOrThrow()
                checkSource(fixedSource)
                checkSessionSource(expected, fixedSource)
                requireSessionFence(sid, expectedRevision, expected.workspacePath, expected.executionGeneration)
                action(sid, fixedSource)
                requireSessionFence(sid, expectedRevision, expected.workspacePath, expected.executionGeneration)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                sid?.let { setAgentState(it, AgentUIState.Error(failure.toUserMessage(context))) }
            } finally {
                sid?.let { id ->
                    releaseQueueDrainFence(id, owner)
                    if (owner in localCommandJobs[id].orEmpty()) {
                        drainFence?.let {
                            flushPendingNotifications(id, it)
                            processNextInQueue(id, it)
                        }
                    }
                }
            }
        }
        if (sessionId == null) {
            startForSource(job, source)
            return job
        }
        if (!registerLocalCommand(sessionId, job, source, epoch)) {
            job.cancel()
            return job
        }
        job.start()
        return job
    }

    private fun registerLocalCommand(sid: String, job: Job, source: Result<RunSource>, epoch: Long): Boolean = synchronized(admissionLock) {
        if (job.isCancelled || job.isCompleted || sid in managedSessions || sid in deletedSessionIds || sid in _stoppingSessions.value || epoch != acceptanceEpoch) return@synchronized false
        if (!trackSource(job, source)) return@synchronized false
        localCommandJobs.getOrPut(sid) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(job)
        _runningCommandSessions.update { it + sid }
        val fence = queueDrainFence(sid, source).copy(epoch = epoch)
        job.invokeOnCompletion {
            synchronized(admissionLock) {
                localCommandJobs[sid]?.let { jobs ->
                    jobs.remove(job)
                    if (jobs.isEmpty()) localCommandJobs.remove(sid, jobs)
                }
                if (commandOwners[sid]?.isCompleted != false && localCommandJobs[sid].isNullOrEmpty()) {
                    _runningCommandSessions.update { it - sid }
                }
            }
            managerScope.launch {
                processNextInQueue(sid, fence)
                flushPendingNotifications(sid, fence)
            }
        }
        true
    }

    private suspend fun showUsageNow(sid: String, source: RunSource, commandRunId: String? = null) {
        val now = System.currentTimeMillis()
        val todayStart = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val today = loadUsageSummary(todayStart)
        val allTime = loadUsageSummary(0L)
        val table = buildString {
            appendLine("| 项目 | 今日 | 累计 |")
            appendLine("|---|---|---|")
            appendLine("| 调用次数 | ${today.calls} | ${allTime.calls} |")
            appendLine("| 输入 tokens | ${formatTokenCount(today.inputTokens)} | ${formatTokenCount(allTime.inputTokens)} |")
            appendLine("| 输出 tokens | ${formatTokenCount(today.outputTokens)} | ${formatTokenCount(allTime.outputTokens)} |")
            appendLine("| 缓存命中 tokens | ${formatTokenCount(today.cachedInputTokens)} | ${formatTokenCount(allTime.cachedInputTokens)} |")
            appendLine("| 预估费用 | ${formatCostUsd(today.costUsd)} | ${formatCostUsd(allTime.costUsd)} |")
        }
        checkSource(source)
        sessionUseCase.touch(sid, messagePersistenceUseCase.nextTimestamp())
        checkSource(source)
        suspend fun save() = messagePersistenceUseCase.persist(sid, MessageRole.ASSISTANT, table.trimEnd(), isContextExcluded = true)
        if (commandRunId == null) save() else recoveryRepository.commitCommandResult(commandRunId, sid) { save() }
    }

    private suspend fun setSessionGoalNow(sid: String, rawArgs: String, source: RunSource) {
        val session = sessionUseCase.getSessionById(sid) ?: return
        checkSource(source)
        val arg = rawArgs.trim()
        when {
            arg.isEmpty() -> persistGoalNotice(sid, goalSummary(session))
            arg.equals("clear", ignoreCase = true) || arg.equals("off", ignoreCase = true) -> clearGoalNow(sid, source)
            arg.equals("pause", ignoreCase = true) -> pauseGoal(sid, source)
            arg.equals("resume", ignoreCase = true) -> resumeGoal(sid, source)
            else -> setGoalText(sid, session, arg, source)
        }
    }

    private fun goalSummary(session: ChatSessionEntity): String {
        val goal = session.goal?.takeIf { it.isNotBlank() }
            ?: return "当前会话未设定目标。用 `/goal <目标>` 设定后，AI 会自主循环推进直到达成、受阻或预算耗尽。"
        val status = session.goalStatus?.let { runCatching { GoalStatus.valueOf(it) }.getOrNull() } ?: GoalStatus.ACTIVE
        val statusLabel = when (status) {
            GoalStatus.ACTIVE -> "进行中"
            GoalStatus.PAUSED -> "已暂停"
            GoalStatus.COMPLETED -> "已完成"
            GoalStatus.BLOCKED -> "受阻"
            GoalStatus.EXHAUSTED -> "预算耗尽"
        }
        return "当前目标（$statusLabel，已续跑 ${session.goalTurnCount} 轮）：\n$goal"
    }

    private suspend fun setGoalText(sid: String, session: ChatSessionEntity, text: String, source: RunSource) {
        checkSource(source)
        val goalText = text.trim().take(MAX_GOAL_CHARS)
        if (goalText.isEmpty()) return
        goalEmptyTurnCounts.remove(sid)
        sessionUseCase.setGoal(sid, goalText, session.totalInputTokens, session.totalOutputTokens)
        persistGoalNotice(sid, "已设定目标：$goalText\nAI 将自主循环推进，直到达成、受阻或预算耗尽。" + "可随时 `/goal pause` / `/goal resume` / `/goal clear`。")
        checkSource(source)
        enqueueGoalTurn(sid, session.workspacePath, buildGoalPrompt(goalText, 1))
    }

    private suspend fun clearGoalNow(sid: String, source: RunSource) {
        checkSource(source)
        goalEmptyTurnCounts.remove(sid)
        sessionUseCase.setGoal(sid, null, 0, 0)
        persistGoalNotice(sid, "已清除当前目标。")
    }

    private suspend fun pauseGoal(sid: String, source: RunSource) {
        val session = sessionUseCase.getSessionById(sid) ?: return
        checkSource(source)
        if (session.goal.isNullOrBlank()) {
            persistGoalNotice(sid, "当前会话未设定目标。")
            return
        }
        sessionUseCase.updateGoalStatus(sid, GoalStatus.PAUSED)
        persistGoalNotice(sid, "目标已暂停。用 `/goal resume` 继续。")
    }

    private suspend fun resumeGoal(sid: String, source: RunSource) {
        val session = sessionUseCase.getSessionById(sid) ?: return
        checkSource(source)
        val goal = session.goal?.takeIf { it.isNotBlank() }
        if (goal == null) {
            persistGoalNotice(sid, "当前会话未设定目标。")
            return
        }
        planRejectedSessions.remove(sid)
        recoveryRepository.clearExplicitHold(sid)
        sessionUseCase.updateGoalStatus(sid, GoalStatus.ACTIVE)
        persistGoalNotice(sid, "目标已恢复，继续自主循环。")
        checkSource(source)
        enqueueGoalTurn(sid, session.workspacePath, buildGoalPrompt(goal, session.goalTurnCount + 1))
    }

    private suspend fun maybeQueueGoalContinuation(sessionId: String, isGoalTurn: Boolean, hadActivity: Boolean, source: RunSource) {
        val session = sessionUseCase.getSessionById(sessionId) ?: return
        checkSource(source)
        val goal = session.goal?.takeIf { it.isNotBlank() } ?: return
        if (session.goalStatus != GoalStatus.ACTIVE.name) return
        if (!_queuedRequests.value[sessionId].isNullOrEmpty()) return
        if (isGoalTurn) {
            if (hadActivity) goalEmptyTurnCounts.remove(sessionId) else {
                val n = (goalEmptyTurnCounts[sessionId] ?: 0) + 1
                if (n >= MAX_GOAL_EMPTY_TURNS) {
                    goalEmptyTurnCounts.remove(sessionId)
                    sessionUseCase.updateGoalStatus(sessionId, GoalStatus.BLOCKED)
                    persistGoalNotice(sessionId, "目标自主循环连续 $MAX_GOAL_EMPTY_TURNS 轮无进展，已置为「受阻」并停止。可 `/goal resume` 继续或 `/goal clear` 清除。")
                    return
                }
                goalEmptyTurnCounts[sessionId] = n
            }
        }
        val maxTurns = generalSettingsRepository.goalMaxTurns()
        val maxTokens = generalSettingsRepository.goalMaxTokens()
        val usedTokens = (session.totalInputTokens - session.goalStartInputTokens).coerceAtLeast(0) +
            (session.totalOutputTokens - session.goalStartOutputTokens).coerceAtLeast(0)
        if (session.goalTurnCount >= maxTurns || usedTokens >= maxTokens) {
            sessionUseCase.updateGoalStatus(sessionId, GoalStatus.EXHAUSTED)
            persistGoalNotice(sessionId, "目标自主循环已达预算上限（轮次上限 $maxTurns 轮 / token 预算 $maxTokens），已停止。" + "可 `/goal resume` 继续或 `/goal clear` 清除。")
            return
        }
        sessionUseCase.incrementGoalTurn(sessionId)
        checkSource(source)
        enqueueGoalTurn(sessionId, session.workspacePath, buildGoalPrompt(goal, session.goalTurnCount + 1))
    }

    private fun enqueueGoalTurn(sessionId: String, workspacePath: String, prompt: String) {
        enqueueAgentRequest(request = prompt, modelRequest = prompt, projectRoot = workspacePath,
            isAutoTrigger = true, persistUserMessage = false, targetSessionId = sessionId)
    }

    private fun buildGoalPrompt(goal: String, turn: Int): String =
        "【目标自主循环 · 第 $turn 轮】继续推进目标：$goal\n" + "按系统提示中的完成审计与受阻审计规则决定是否调用 goalStatus；未达成则直接继续下一步。"

    private suspend fun persistGoalNotice(sid: String, text: String) {
        sessionUseCase.touch(sid, messagePersistenceUseCase.nextTimestamp())
        messagePersistenceUseCase.persist(sid, MessageRole.ASSISTANT, text, isContextExcluded = true)
    }

    private data class UsageSummary(val calls: Int, val inputTokens: Long, val outputTokens: Long, val cachedInputTokens: Long, val costUsd: Double)

    private suspend fun loadUsageSummary(start: Long): UsageSummary = withContext(Dispatchers.IO) {
        val summary = llmCallRecordDao.getSummary(start).first()
        val providerTypes = aiProviderRepository.getAllProviders().first().associate { it.id to it.type }
        val cost = llmCallRecordDao.getModelProviderCostStats(start).first().sumOf { stat ->
            val model = stat.model ?: return@sumOf 0.0
            modelCostCalculator.costUsd(
                providerId = stat.providerId.orEmpty(),
                providerType = stat.providerId?.let { providerTypes[it] } ?: ProviderType.OPENAI,
                model = model,
                inputTokens = stat.inputTokens,
                cachedInputTokens = stat.cachedInputTokens,
                outputTokens = stat.outputTokens,
                cacheCreationTokens = stat.cacheCreationTokens
            ) ?: 0.0
        }
        UsageSummary(summary.calls, summary.inputTokens, summary.outputTokens, summary.cachedInputTokens, cost)
    }

    fun compactSession(sid: String, workspacePath: String, currentFile: String? = null, selectedCode: String? = null): Job? =
        startContextCompaction(sid, false, workspacePath, currentFile, selectedCode)

    private fun effectiveSessionTools(definition: AgentDefinition?, isSub: Boolean, goalActive: Boolean): List<com.aicode.feature.agent.domain.tool.AgentTool> {
        val workspace = workspaceRepository?.selection?.value?.workspace
        val native = workspace?.available == true && workspaceRepository?.currentWorkspaceRef()?.backendKind in
            setOf(WorkspaceRef.BackendKind.NATIVE_LOCAL, WorkspaceRef.BackendKind.NATIVE_SSH)
        val all = toolRegistry.getAvailableTools().filter { tool ->
            when (tool.name) {
                "gitStatus", "gitDiff" -> native && workspace?.canGit == true
                in engineeringReads, in engineeringWrites, "runTests" -> native
                in com.aicode.feature.devicedebug.domain.DeviceToolsCatalog.names -> native
                else -> true
            }
        }
        return when {
            definition != null -> {
                val allowed = definition.filterToolNames(all.map { it.name }).toSet()
                all.filter { it.name in allowed }
            }
            isSub -> all.filterNot { it.name == AgentDefinition.NESTED_TOOL }
            else -> all.filterNot { it.name == AgentDefinition.PARENT_MESSAGE_TOOL }
        }.let { if (goalActive) it else it.filterNot { tool -> tool.name == "goalStatus" } }
    }

    private fun startContextCompaction(
        sid: String, allowCommand: Boolean, expectedWorkspace: String, currentFile: String? = null, selectedCode: String? = null,
        acceptedCapture: ProjectMemoryCapture? = null,
        onFinished: ((RecoveryStatus) -> Unit)? = null,
        handoff: AdmissionHandoff? = null,
        commandRunId: String? = null
    ): Job? {
        if (sid in managedSessions || sid in deletedSessionIds || sid in _stoppingSessions.value || sid in approvalSessionIds.value ||
            (!allowCommand && (sid in _runningCommandSessions.value || sid in _recoveryBusySessions.value)) ||
            _compactingSessions.value[sid] == true || sessionJobs[sid]?.isCompleted == false) return null
        val revision = managementRevisions.getOrDefault(sid, 0)
        val epoch = acceptanceEpoch
        val source = captureSource()
        val job = managerScope.launch(start = CoroutineStart.LAZY) {
            val owner = requireNotNull(coroutineContext[Job])
            val drainFence = rememberQueueDrainFence(sid, owner, source, epoch)
            protectJob(owner)
            var failed = false
            var outcome = RecoveryStatus.INTERRUPTED
            var expectedGeneration: Long? = null
            var compactionInvocation: com.aicode.feature.plugin.runtime.PluginInvocationContext? = null
            suspend fun writable(): Boolean {
                if (sessionJobs[sid] !== owner || !owner.isActive || !isSessionFenceCurrent(sid, revision) || sid in _stoppingSessions.value) return false
                val current = sessionUseCase.getSessionById(sid) ?: return false
                return sessionJobs[sid] === owner && owner.isActive && isSessionFenceCurrent(sid, revision) &&
                    current.id == sid && current.workspacePath == expectedWorkspace && current.autoDispatchBlockedReason != WORKSPACE_MOVE_PENDING &&
                    (expectedGeneration == null || current.executionGeneration == expectedGeneration)
            }
            try {
                if (!awaitReady(sid)) return@launch
                stopAllSettled.first { it }
                if (epoch != acceptanceEpoch || !writable()) return@launch
                setCompacting(sid, true)
                val fixedSource = source.getOrThrow()
                checkSource(fixedSource)
                val entity = sessionUseCase.getSessionById(sid) ?: return@launch
                if (entity.workspacePath != expectedWorkspace || !isSessionFenceCurrent(sid, revision) ||
                    entity.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING) return@launch
                checkSessionSource(entity, fixedSource)
                expectedGeneration = entity.executionGeneration
                val sourceCapture = (acceptedCapture ?: projectMemoryIdentityResolver.capture(entity.workspacePath))?.let { freezeCapture(it, fixedSource) } ?: return@launch
                val capture = ProjectMemoryCapture(sourceCapture.identity, sourceCapture.channelGeneration) {
                    requireSessionFence(sid, revision, expectedWorkspace, expectedGeneration)
                    sourceCapture.assertCurrent()
                    requireSessionFence(sid, revision, expectedWorkspace, expectedGeneration)
                }
                capture.assertCurrent()
                val domain = entity.toDomain()
                val definition = withContext(Dispatchers.IO) {
                    entity.subagentType?.takeIf { entity.parentId != null }?.let { agentDefinitionRepository.findIncludingDisabled(it) }
                }
                if (!writable()) return@launch
                capture.assertCurrent()
                var snapshot = AgentContext(currentFile = currentFile, selectedCode = selectedCode,
                    language = currentFile?.let { detectLanguage(it) }, projectRoot = entity.workspacePath,
                    sessionId = sid, goal = domain.goal, goalStatus = domain.goalStatus,
                    reasoningEffort = domain.reasoningEffort?.apiValue, agentDefinition = definition,
                    isSubagent = entity.parentId != null,
                    projectMemoryCapture = capture, projectMemoryIdentity = capture.identity)
                val customWorkflowId = entity.workflowId?.takeUnless {
                    it == com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID
                }
                if (customWorkflowId == null && commandRunId != null) snapshot = snapshot.copy(recoveryRunId = commandRunId)
                if (customWorkflowId != null) {
                    val profile = fixedSource.workspaceRef?.profileId
                    if (profile != null && profile != (projectMemoryJournal.sessionIdentity(sid)?.profileId ?: entity.workspaceRef?.profileId)) {
                        throw CancellationException("Workflow compaction environment changed")
                    }
                    val contribution = requireNotNull(pluginManager).get().workflows().firstOrNull { it.value.key == customWorkflowId }
                        ?: throw com.aicode.feature.agent.domain.workflow.WorkflowNotFoundException(customWorkflowId)
                    val execution = workspaceExecutionContextFactory.freeze(capture, runtimeOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, sid))
                    val invocation = requireNotNull(pluginGateway).get().captureContext(contribution.capture, sid, expectedWorkspace, snapshot)
                    compactionInvocation = invocation
                    val ref = requireNotNull(entity.workspaceRef)
                    val sink = object : com.aicode.feature.agent.domain.workflow.TurnPersistence {
                        override suspend fun persistWorkflowState(state: String?) {
                            capture.assertCurrent()
                            if (!writable() || !sessionUseCase.updateWorkflowState(sid, ref, entity.executionGeneration, customWorkflowId, state)) {
                                throw CancellationException("Compaction workflow binding changed")
                            }
                            capture.assertCurrent()
                        }
                    }
                    snapshot = snapshot.copy(turn = com.aicode.feature.agent.domain.workflow.WorkflowTurnContext(
                        UUID.randomUUID().toString(), com.aicode.feature.agent.domain.workflow.SessionRef.Room(sid),
                        entity.providerId, entity.model, entity.workflowState, sink, customWorkflowId, invocation, execution,
                        checkCurrent = {
                            checkSource(fixedSource)
                            if (!isSessionFenceCurrent(sid, revision) || sessionJobs[sid] !== owner || !owner.isActive) {
                                throw CancellationException("Compaction workflow owner changed")
                            }
                        }))
                }
                val tools = effectiveSessionTools(definition, entity.parentId != null, domain.goalStatus == GoalStatus.ACTIVE)
                val changed = agentWorkflow.compactSession(sid, snapshot, tools) { event ->
                    if (sessionJobs[sid] !== owner || !owner.isActive ||
                        !isSessionFenceCurrent(sid, revision) || sid in managedSessions ||
                        sid in deletedSessionIds || sid in _stoppingSessions.value) return@compactSession
                    capture.assertCurrent()
                    if (!acceptCompactionEvent(sid, owner, event)) return@compactSession
                    if (event is AgentEvent.CompactionFailed) {
                        failed = true
                        if (writable()) messagePersistenceUseCase.persist(sessionId = sid, role = MessageRole.TOOL,
                            content = compactionFailureMessage(event.reason, event.detail), toolName = COMPACTION_FAILURE_TOOL_NAME,
                            isError = true, isContextExcluded = true, requireSession = true)
                    }
                }
                capture.assertCurrent()
                if (!failed && !changed && writable()) {
                    suspend fun save() = messagePersistenceUseCase.persist(sessionId = sid, role = MessageRole.ASSISTANT,
                        content = context.getString(R.string.agent_context_no_compaction), requireSession = true)
                    if (commandRunId == null || customWorkflowId != null) save()
                    else recoveryRepository.commitCommandResult(commandRunId, sid) { save() }
                }
                outcome = if (failed) RecoveryStatus.FAILED else RecoveryStatus.COMPLETED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outcome = RecoveryStatus.FAILED
                FileLogger.w(TAG, "手动压缩未完成: session=$sid")
                if (writable()) messagePersistenceUseCase.persist(sessionId = sid, role = MessageRole.ASSISTANT,
                    content = context.getString(R.string.agent_compaction_failed, compactionFailureMessage("compaction_failed")), requireSession = true)
            } finally {
                compactionInvocation?.close()
                onFinished?.invoke(outcome)
                releaseQueueDrainFence(sid, owner)
                if (sessionJobs[sid] === owner) {
                    setCompacting(sid, false)
                    sessionJobs.remove(sid)
                    if (sid !in deletedSessionIds && sid !in _stoppingSessions.value) {
                        flushPendingNotifications(sid, drainFence)
                        processNextInQueue(sid, drainFence)
                    }
                }
            }
        }
        if (!admitSession(sid, job, source, epoch, handoff) { sessionJobs[sid] = job }) {
            job.cancel()
            return null
        }
        return job
    }

    private suspend fun ensureSession(workspacePath: String, source: Result<RunSource>): String {
        if (workspacePath.isBlank()) return ""
        val captured = source.getOrThrow()
        checkSource(captured)
        val ref = captured.workspaceRef
        if (workspaceRepository != null && ref == null) throw CancellationException("A workspace reference must be selected")
        val existing = if (ref == null) sessionUseCase.getFirstSessionOfWorkspace(workspacePath)
            else sessionUseCase.getFirstSessionOfWorkspace(ref)
        checkSource(captured)
        val id = existing?.id ?: createAndUpsertSession(workspacePath, captured)
        checkSource(captured)
        _resolvedSessions.value += (ref?.chatKey ?: workspacePath) to id
        return id
    }

    private suspend fun createAndUpsertSession(workspacePath: String, source: RunSource): String {
        val session = createSession(workspacePath, source.workspaceRef)
        checkSource(source)
        sessionUseCase.upsertSession(session)
        checkSource(source)
        return session.id
    }

    private suspend fun createSession(workspacePath: String, ref: com.aicode.feature.workspace.domain.model.WorkspaceRef?): ChatSessionEntity {
        val providerId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val model = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val effort = if (providerId != null && model != null) modelReasoningEffortRepository.get(providerId, model) ?: ReasoningEffort.MEDIUM.name
            else ReasoningEffort.MEDIUM.name
        return if (ref == null) sessionUseCase.newSessionEntity(workspacePath = workspacePath, providerId = providerId, model = model, reasoningEffort = effort)
        else sessionUseCase.newSessionEntity(ref, workspacePath, providerId, model, effort)
    }

    private fun detectLanguage(filePath: String): String = when (filePath.substringAfterLast(".").lowercase()) {
        "kt", "kotlin" -> "kotlin"
        "java" -> "java"
        "dart" -> "dart"
        "py" -> "python"
        "js", "jsx" -> "javascript"
        "ts", "tsx" -> "typescript"
        "go" -> "go"
        "rs" -> "rust"
        else -> "text"
    }

    private companion object {
        const val TAG = "AgentRunManager"
        const val AGENT_COMPLETE_CHANNEL = "agent_complete"
        const val AGENT_COMPLETE_NOTIFICATION_ID = 100
        const val MAX_SUBAGENT_CARDS = 50
        val TASK_NOTIFICATION_TITLE_REGEX = Regex("<title>([^<]+)</title>")
        const val MAX_GOAL_CHARS = 2000
        const val MAX_GOAL_EMPTY_TURNS = 3
    }
}
