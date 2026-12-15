package com.aicode.feature.agent.presentation

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.aicode.core.watch.FileChangeHub
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.command.ActionCommandHandler
import com.aicode.feature.agent.domain.command.SlashCommandRegistry
import com.aicode.feature.agent.domain.container.ContainerInitState
import com.aicode.feature.agent.domain.container.ContainerOsDetector
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentityResolver
import com.aicode.feature.agent.domain.memory.ProjectMemoryJournal
import com.aicode.feature.agent.domain.memory.ProjectMemoryPathResolver
import com.aicode.feature.agent.domain.memory.ProjectMemoryRuntimeBindings
import com.aicode.feature.agent.domain.memory.ProjectMemorySessionCoordinator
import com.aicode.feature.agent.domain.memory.ProjectProgressTerminalTracker
import com.aicode.feature.agent.domain.mention.FileMentionRepository
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequest
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryRun
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.SessionSelectionStore
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.belongsToChatWorkspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.data.local.entity.SubAgentInteractionEntity
import com.aicode.feature.agent.domain.subagent.SubAgentInteractionJournal
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.plan.PlanApprovalManager
import com.aicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.aicode.feature.agent.domain.workflow.AgentWorkflow
import com.aicode.feature.agent.presentation.draft.AttachmentDraftSource
import com.aicode.feature.agent.presentation.draft.AttachmentDraftSourceResolver
import com.aicode.feature.agent.presentation.draft.AttachmentDraftStore
import com.aicode.feature.agent.presentation.runtime.AgentRunDependencies
import com.aicode.feature.agent.presentation.runtime.AgentRunManager
import com.aicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.RootAccessSettingsRepository
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.terminal.domain.TerminalSessionProvider
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.LocalFolderSnapshot
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

@OptIn(ExperimentalCoroutinesApi::class)
internal class SubAgentViewModelQueueFixture(
    private val context: Context,
    recovery: RecoveryRepository? = null,
    permissionManager: ToolPermissionManager? = null,
    runtimeContext: CoroutineContext? = null,
    dependencyOverrides: ((AgentRunDependencies) -> AgentRunDependencies)? = null,
    configureBeforeStart: SubAgentViewModelQueueFixture.() -> Unit = {}
) : AutoCloseable {
    val sessionRows = mutableMapOf(
        PARENT to ChatSessionEntity(PARENT, "Parent", 1, 1, workspacePath = "/work", providerId = "provider", model = "model"),
        CHILD to ChatSessionEntity(CHILD, "Child", 1, 1, workspacePath = "/work", providerId = "provider", model = "model", parentId = PARENT)
    )
    val sessions = mockk<SessionUseCase>(relaxed = true)
    val chatSessions = mockk<ChatSessionDao>(relaxed = true)
    val generalSettings = mockk<GeneralSettingsRepository>(relaxed = true)
    val selectionStore = mockk<SessionSelectionStore>()
    val savedSelections = mutableMapOf<String, String>()
    val recoveryRepository = recovery ?: mockk<RecoveryRepository>(relaxed = true)
    val projectJournal = mockk<ProjectMemoryJournal>(relaxed = true)
    val projectIdentityResolver = mockk<ProjectMemoryIdentityResolver>(relaxed = true)
    val projectCoordinator = mockk<ProjectMemorySessionCoordinator>(relaxed = true)
    val projectBindings = ProjectMemoryRuntimeBindings()
    val projectPaths = ProjectMemoryPathResolver()
    val projectTracker = ProjectProgressTerminalTracker()
    val projectIdentity = ProjectMemoryIdentity("local_proot", projectRoot = "/work", profileId = "test")
    val projectCapture = ProjectMemoryCapture(projectIdentity) {}
    val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    val workflow = mockk<AgentWorkflow>(relaxed = true)
    val tools = mockk<ToolRegistry>(relaxed = true)
    val agentDefinitions = mockk<AgentDefinitionRepository>(relaxed = true)
    val messages = mockk<AgentMessageDao>(relaxed = true)
    val commands = mockk<SlashCommandRegistry>(relaxed = true)
    var fileMentionRepository: FileMentionRepository? = null
    val journal = mockk<SubAgentInteractionJournal>(relaxed = true)
    val interactionReader = mockk<SubAgentInteractionReader>(relaxed = true)
    val events = SubAgentEventBus(journal)
    val notifications = AgentNotificationCenter()
    val plans = PlanApprovalManager()
    val executionModeHolder = ExecutionModeHolder()
    val browseFileAccess = mockk<FileAccessProvider>(relaxed = true)
    val executionFactory = mockk<WorkspaceExecutionContextFactory>()
    val attachmentDraftStore = AttachmentDraftStore(java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "test-attachment-drafts-").toFile())
    val attachmentDraftSources = mockk<AttachmentDraftSourceResolver>()
    val attachmentDraftSourceChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    var attachmentDraftSourceIdentity = "fixture-source"
    val fileChangeHub = mockk<FileChangeHub>(relaxed = true)
    val localFolderSnapshots = MutableStateFlow(LocalFolderSnapshot.EMPTY)
    private val localFolderRevisions = MutableStateFlow(0L)
    val permissions = permissionManager ?: mockk<ToolPermissionManager>(relaxed = true)
    val terminalEvents = MutableSharedFlow<com.aicode.feature.terminal.domain.TabFinishedEvent>()
    private val container = mockk<LinuxContainerEngine>(relaxed = true)
    private val containerSettings = mockk<ContainerSettingsRepository>(relaxed = true)
    private val containerConfigurationRevisions = MutableStateFlow(0L)
    private val osDetector = mockk<ContainerOsDetector>(relaxed = true)
    private val rootSettings = mockk<RootAccessSettingsRepository>(relaxed = true)
    private val approvalSettings = mockk<ApprovalNotificationSettingsRepository>(relaxed = true)
    private val terminals = mockk<TerminalSessionProvider>(relaxed = true)
    private val previewFileAccess = mockk<ToolPreviewFileAccessAdapter>(relaxed = true)
    private val localFolders = mockk<com.aicode.feature.workspace.domain.LocalFolderGrantRepository>(relaxed = true)
    private val testOwner = TestScope()
    private var processClose: Job? = null
    private var ui: UiOwner? = null
    val dependencies: AgentRunDependencies
    val manager: AgentRunManager
    val viewModel: AIAgentViewModel get() = checkNotNull(ui).viewModel
    val savedStateHandle: SavedStateHandle get() = checkNotNull(ui).savedStateHandle

    init {
        coEvery { journal.isCurrent(any()) } returns true
        coEvery { journal.record(any(), any()) } coAnswers {
            val event = firstArg<SubAgentEvent>()
            val finish = secondArg<(suspend () -> Boolean)?>()
            if (finish != null && !finish()) throw kotlinx.coroutines.CancellationException("Run changed")
            SubAgentInteractionEntity(event.eventId, event.parentSessionId, event.subSessionId, event.type.name,
                event.detail, event.timestamp, sourceMessageId = event.sourceMessageId,
                instructionId = event.instructionId, generation = event.generation,
                parentGeneration = event.parentGeneration, runId = event.runId)
        }
        every { previewFileAccess.readers } returns flowOf(null)
        every { messages.getMessagesBySessionPaged(any(), any()) } returns flowOf(emptyList())
        every { chatSessions.getByIdFlow(any()) } answers { flowOf(sessionRows[firstArg<String>()]) }
        coEvery { chatSessions.getById(any()) } coAnswers { sessionRows[firstArg<String>()] }
        every { chatSessions.getRootSessionsByWorkspace(any<String>()) } answers {
            val workspace = firstArg<String>()
            flowOf(sessionRows.values.filter { it.workspacePath == workspace && it.parentId == null })
        }
        every { chatSessions.getAllSessionsByWorkspace(any<String>()) } answers {
            val workspace = firstArg<String>()
            flowOf(sessionRows.values.filter { it.workspacePath == workspace })
        }
        every { generalSettings.speedTierFlow } returns flowOf(SpeedTier.STANDARD)
        coEvery { generalSettings.startupSessionMode() } returns StartupSessionMode.RECENT_SESSION
        coEvery { selectionStore.load(any()) } coAnswers { savedSelections[firstArg<String>()] }
        coEvery { selectionStore.save(any(), any()) } coAnswers {
            savedSelections[secondArg<String>()] = firstArg<String>()
        }
        coEvery { selectionStore.clear(any()) } coAnswers { savedSelections.remove(firstArg<String>()); Unit }
        every { attachmentDraftSources.changes } returns attachmentDraftSourceChanges
        coEvery { attachmentDraftSources.capture(any()) } coAnswers {
            val identity = attachmentDraftSourceIdentity
            val mode = executionModeHolder.currentMode()
            val revision = executionModeHolder.modeSelectionRevision
            AttachmentDraftSource(identity) {
                if (attachmentDraftSourceIdentity != identity || executionModeHolder.currentMode() != mode ||
                    executionModeHolder.modeSelectionRevision != revision) {
                    throw kotlinx.coroutines.CancellationException("Test attachment source changed")
                }
            }
        }
        every { projectIdentityResolver.environmentChanges } returns emptyFlow()
        coEvery { projectIdentityResolver.capture(any(), any(), any()) } returns projectCapture
        every { projectJournal.sessionIdentity(any()) } returns null
        every { projectJournal.recoverProgress(any()) } returns 0
        every { projectJournal.listProjects(any()) } returns emptyList()
        every { projectCoordinator.resolve(any(), any(), any(), any(), any(), any(), any()) } returns
            ProjectMemorySessionCoordinator.Selection(null, null, true)
        if (recovery == null) {
            val requests = mutableMapOf<String, RecoveryRequest>()
            val payloads = mutableMapOf<String, RecoveryRequestPayload>()
            val runs = mutableMapOf<String, RecoveryRun>()
            every { recoveryRepository.observePending(any<String>()) } returns flowOf(emptyList())
            every { recoveryRepository.observePending(any<RecoveryScope>()) } returns flowOf(emptyList())
            every { recoveryRepository.observeNotificationInputMessageIds(any()) } returns flowOf(emptyMap())
            coEvery { recoveryRepository.initialize() } returns Unit
            coEvery { recoveryRepository.unboundNotifications(any(), any()) } answers {
                val sessionId = firstArg<String>()
                val bound = payloads.filterKeys { requests[it]?.sessionId == sessionId }.values.flatMap { it.notificationSeqs }
                secondArg<List<PendingNotification>>().filterNot { it.seq in bound }
            }
            coEvery { recoveryRepository.enqueue(any(), any(), any(), any(), any()) } answers {
                val sessionId = firstArg<String>()
                val payload = secondArg<RecoveryRequestPayload>()
                val environment = thirdArg<String>()
                val requestId = arg<String>(3)
                val inputId = arg<String>(4)
                val session = checkNotNull(sessionRows[sessionId]) { "Target session deleted" }
                check(session.autoDispatchBlockedReason != WORKSPACE_MOVE_PENDING)
                payloads[requestId] = payload
                requests.getOrPut(requestId) {
                    RecoveryRequest(requestId, sessionId, session.executionGeneration, environment, inputId, requests.size.toLong(),
                        if (session.autoDispatchBlockedReason == null) RecoveryStatus.QUEUED else RecoveryStatus.AWAITING_CONFIRMATION,
                        null, 0, 0, 0, 1, 1)
                }
            }
            coEvery { recoveryRepository.claim(any(), any(), any()) } answers {
                val request = requests[firstArg<String>()]
                val session = request?.let { sessionRows[it.sessionId] }
                if (request == null || session == null || request.generation != session.executionGeneration ||
                    session.autoDispatchBlockedReason != null || request.environment != secondArg<String>() ||
                    request.status != RecoveryStatus.QUEUED && (!thirdArg<Boolean>() ||
                        request.status !in listOf(RecoveryStatus.AWAITING_CONFIRMATION, RecoveryStatus.INTERRUPTED, RecoveryStatus.FAILED))) null
                else {
                    val runId = "run-${request.id}"
                    runs.getOrPut(runId) {
                        RecoveryRun(runId, request.id, request.sessionId, request.generation, "fixture-owner",
                            RecoveryStatus.RUNNING, 0, 0, 0, 1, 1, null)
                    }.also { requests[request.id] = request.copy(status = RecoveryStatus.RUNNING, activeRunId = it.id) }
                }
            }
            coEvery { recoveryRepository.request(any()) } answers { requests[firstArg<String>()] }
            coEvery { recoveryRepository.payload(any()) } answers { payloads[firstArg<String>()] }
            coEvery { recoveryRepository.run(any()) } answers { runs[firstArg<String>()] }
            coEvery { recoveryRepository.runFor(any()) } answers {
                val requestId = firstArg<String>()
                runs.values.firstOrNull { it.requestId == requestId }
            }
            coEvery { recoveryRepository.isCurrent(any()) } answers {
                runs[firstArg<String>()]?.let { run ->
                    val request = requests[run.requestId]
                    val session = sessionRows[run.sessionId]
                    request != null && session != null && run.status == RecoveryStatus.RUNNING &&
                        request.status == RecoveryStatus.RUNNING && request.activeRunId == run.id &&
                        request.sessionId == run.sessionId && request.generation == run.generation &&
                        session.executionGeneration == run.generation && session.autoDispatchBlockedReason == null
                } == true
            }
            coEvery { recoveryRepository.canDispatch(any()) } answers {
                sessionRows[firstArg<String>()]?.let { it.autoDispatchBlockedReason == null } == true
            }
            coEvery { recoveryRepository.invalidateSession(any(), any(), any()) } answers {
                val sessionId = firstArg<String>()
                val reason = secondArg<String>()
                require(reason.isNotBlank())
                val session = sessionRows[sessionId]
                val now = System.currentTimeMillis()
                requests.values.filter { it.sessionId == sessionId &&
                    it.status !in listOf(RecoveryStatus.COMPLETED, RecoveryStatus.ABANDONED) }.forEach { request ->
                    requests[request.id] = request.copy(status = RecoveryStatus.ABANDONED, updatedAt = now)
                    runs.values.filter { it.requestId == request.id && it.status == RecoveryStatus.RUNNING }.forEach { run ->
                        runs[run.id] = run.copy(status = RecoveryStatus.ABANDONED, updatedAt = now, endedAt = now)
                    }
                }
                if (session != null && session.autoDispatchBlockedReason != WORKSPACE_MOVE_PENDING) {
                    sessionRows[sessionId] = session.copy(
                        executionGeneration = session.executionGeneration + if (thirdArg<Boolean>()) 1 else 0,
                        autoDispatchBlockedReason = reason
                    )
                }
                session != null
            }
            coEvery { recoveryRepository.beginStep(any()) } returns RecoveryStep(1, 0)
            coEvery { recoveryRepository.restartStream(any(), any()) } answers { secondArg<RecoveryStep>() }
            coEvery { recoveryRepository.saveDraft(any(), any(), any(), any()) } returns true
            coEvery { recoveryRepository.finish(any(), any(), any()) } returns true
            coEvery { recoveryRepository.clearExplicitHold(any()) } answers {
                val sessionId = firstArg<String>()
                val session = sessionRows[sessionId]
                if (session == null || session.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING) false else {
                    sessionRows[sessionId] = session.copy(autoDispatchBlockedReason = null)
                    true
                }
            }
            coEvery { recoveryRepository.holdSession(any(), any()) } returns true
            coEvery { recoveryRepository.updateQueued(any(), any()) } answers {
                val id = firstArg<String>()
                if (requests[id]?.status != RecoveryStatus.QUEUED) false else {
                    payloads[id] = secondArg()
                    true
                }
            }
            coEvery { recoveryRepository.interject(any(), any(), any(), any()) } coAnswers {
                val id = firstArg<String>()
                val request = requests.getValue(id)
                val input = payloads.getValue(id)
                if (request.sessionId != secondArg<String>() || request.generation != thirdArg<Long>() ||
                    request.status != RecoveryStatus.QUEUED || input.subAgentInstructionId != null) return@coAnswers 0L
                requests[id] = request.copy(status = RecoveryStatus.ABANDONED)
                arg<AgentNotificationCenter>(3).enqueue(request.sessionId, PendingNotification(
                    AgentNotificationKind.USER_MESSAGE, id, "", NotificationOutcome.COMPLETED,
                    message = input.request, eventId = id
                ), request.generation)
            }
            coEvery { recoveryRepository.reorderQueued(any(), any()) } returns true
            coEvery { recoveryRepository.abandon(any()) } returns true
        }
        every { container.initProgress } returns MutableStateFlow<ContainerInitState>(ContainerInitState.Idle)
        every { containerSettings.activeProfileFlow } returns emptyFlow()
        every { containerSettings.activeProfileIdFlow } returns flowOf("test")
        every { containerSettings.activeProfileSelectionRevision } returns 0L
        every { containerSettings.activeProfileSelectionRevisions } returns MutableStateFlow(0L)
        every { containerSettings.profileConfigurationRevision } answers { containerConfigurationRevisions.value }
        every { containerSettings.profileConfigurationRevisions } returns containerConfigurationRevisions
        every { localFolders.snapshots } returns localFolderSnapshots
        every { localFolders.revision } returns localFolderRevisions
        every { localFolders.snapshot() } answers { localFolderSnapshots.value }
        every { browseFileAccess.cacheIdentity() } returns "queue-fixture"
        coEvery { executionFactory.freeze(any(), any(), any()) } coAnswers {
            firstArg<ProjectMemoryCapture?>()?.assertCurrent()
            val owner = secondArg<RuntimeOwner?>()
            val checkSource = thirdArg<(() -> Unit)?>()
            val mode = executionModeHolder.currentMode()
            val modeRevision = executionModeHolder.modeSelectionRevision
            checkSource?.invoke()
            WorkspaceExecutionContext(mode, "queue-fixture", browseFileAccess, null, null, runtimeOwner = owner) {
                checkSource?.invoke()
                if (executionModeHolder.currentMode() != mode || executionModeHolder.modeSelectionRevision != modeRevision) {
                    throw kotlinx.coroutines.CancellationException("Fixture source changed")
                }
            }
        }
        every { osDetector.osMap } returns MutableStateFlow(emptyMap())
        if (permissionManager == null) {
            every { permissions.pendingRequest } returns MutableStateFlow(null)
            every { permissions.awaitingSessionIds } returns MutableStateFlow(emptySet())
            every { permissions.pendingForSession(any()) } returns null
        }
        every { rootSettings.state } returns MutableStateFlow(RootAccessState())
        every { approvalSettings.enabledFlow } returns flowOf(false)
        every { terminals.tabFinishedEvents } returns terminalEvents
        every { commands.commands } returns MutableStateFlow(emptyList())
        every { commands.resolve(any()) } returns null
        every { tools.getAvailableTools() } returns emptyList()
        every { workflow.executeEvents(any(), any(), any()) } returns emptyFlow()
        coEvery { sessions.getSessionById(any()) } answers { sessionRows[firstArg<String>()] }
        every { sessions.getSessionsOfWorkspace(any<WorkspaceRef>(), any()) } answers {
            val ref = firstArg<WorkspaceRef>()
            val rootsOnly = secondArg<Boolean>()
            flowOf(sessionRows.values.filter { it.belongsToChatWorkspace(ref) && (!rootsOnly || it.parentId == null) })
        }
        coEvery { sessions.getMostRecentSessionOfWorkspace(any<String>()) } answers {
            val workspace = firstArg<String>()
            sessionRows.values.firstOrNull { it.workspacePath == workspace && it.parentId == null }
        }
        coEvery { sessions.updateProviderModelWithDirectChildren(any(), any(), any()) } answers {
            val id = firstArg<String>()
            val provider = secondArg<String?>()
            val model = thirdArg<String?>()
            val parent = sessionRows[id]
            if (parent == null) emptyList() else {
                val targets = sessionRows.values.filter {
                    it.id == id || (it.parentId == id && it.workspacePath == parent.workspacePath)
                }.map { it.id }
                targets.forEach { target ->
                    sessionRows[target] = sessionRows.getValue(target).copy(providerId = provider, model = model, lastInputTokens = 0)
                }
                targets
            }
        }
        coEvery { sessions.isSessionEmpty(any()) } returns true
        coEvery { sessions.deleteSession(any()) } answers {
            val id = firstArg<String>()
            sessionRows.remove(id)
            listOf(id)
        }
        coEvery { persistence.buildHistory(any(), any()) } returns emptyList()
        coEvery { workflow.generateTitle(any<String>(), any()) } returns null

        dependencies = AgentRunDependencies(
            agentWorkflow = workflow,
            toolRegistry = tools,
            agentMessageDao = messages,
            chatSessionDao = chatSessions,
            llmCallRecordDao = mockk(relaxed = true),
            modelCostCalculator = mockk(relaxed = true),
            aiProviderRepository = mockk(relaxed = true),
            defaultModelSettingsRepository = mockk(relaxed = true),
            modelReasoningEffortRepository = mockk(relaxed = true),
            toolPermissionManager = permissions,
            askUserQuestionManager = AskUserQuestionManager(),
            planApprovalManager = plans,
            sessionUseCase = sessions,
            messagePersistenceUseCase = persistence,
            terminalSessionProvider = terminals,
            terminalSessionManager = mockk(relaxed = true),
            slashCommandRegistry = commands,
            checkpointManager = mockk(relaxed = true),
            checkpointDao = mockk(relaxed = true),
            agentSoundSettings = mockk(relaxed = true),
            generalSettingsRepository = generalSettings,
            rootAccessSettingsRepository = rootSettings,
            agentLiveNotificationManager = mockk(relaxed = true),
            approvalNotificationSettings = approvalSettings,
            agentApprovalNotificationManager = mockk(relaxed = true),
            subAgentEventBus = events,
            agentNotificationCenter = notifications,
            agentDefinitionRepository = agentDefinitions,
            todoItemDao = mockk(relaxed = true),
            recoveryRepository = recoveryRepository,
            projectMemoryJournal = projectJournal,
            projectMemoryIdentityResolver = projectIdentityResolver,
            projectMemorySessionCoordinator = projectCoordinator,
            projectMemoryRuntimeBindings = projectBindings,
            projectMemoryPathResolver = projectPaths,
            projectProgressTerminalTracker = projectTracker,
            context = context.applicationContext,
            fileVersions = com.aicode.feature.agent.domain.tool.FileVersionRegistry(),
            executionModeHolder = executionModeHolder,
            containerSettingsRepository = containerSettings,
            remoteSshConnection = mockk(relaxed = true),
            workspaceExecutionContextFactory = executionFactory
        ).let { dependencyOverrides?.invoke(it) ?: it }
        every { dependencies.llmCallRecordDao.getSummary(any()) } returns flowOf(
            com.aicode.feature.agent.data.local.dao.CallSummary(0, 0, 0, 0, 0, 0, null, null)
        )
        every { dependencies.llmCallRecordDao.getModelProviderCostStats(any()) } returns flowOf(emptyList())
        every { dependencies.aiProviderRepository.getAllProviders() } returns flowOf(emptyList())
        configureBeforeStart()
        val processContext = runtimeContext ?: testOwner.backgroundScope.coroutineContext
        manager = AgentRunManager(dependencies, processContext, processContext[ContinuationInterceptor] as CoroutineDispatcher)
        reopenUi()
    }

    private fun createViewModel(savedStateHandle: SavedStateHandle) = AIAgentViewModel(
        agentMessageDao = messages,
        chatSessionDao = chatSessions,
        defaultModelSettingsRepository = dependencies.defaultModelSettingsRepository,
        modelReasoningEffortRepository = dependencies.modelReasoningEffortRepository,
        containerEngine = container,
        sessionUseCase = sessions,
        messagePersistenceUseCase = persistence,
        slashCommandRegistry = commands,
        fileMentionRepository = fileMentionRepository ?: mockk(relaxed = true),
        backupManager = mockk(relaxed = true),
        mcpManager = mockk(relaxed = true),
        containerSettingsRepository = containerSettings,
        containerOsDetector = osDetector,
        generalSettingsRepository = generalSettings,
        sessionSelectionStore = selectionStore,
        subAgentInteractionReader = interactionReader,
        subAgentInstructionGateway = SubAgentInstructionGateway(sessions, events),
        agentNotificationCenter = notifications,
        todoItemDao = dependencies.todoItemDao,
        fileAccess = browseFileAccess,
        browserManager = mockk(relaxed = true),
        previewPathMapper = mockk(relaxed = true),
        toolPreviewFileAccessAdapter = previewFileAccess,
        fileChangeHub = fileChangeHub,
        executionModeHolder = executionModeHolder,
        workspaceExecutionContextFactory = executionFactory,
        localFolderGrants = localFolders,
        fileBackendRouting = com.aicode.feature.workspace.domain.FileBackendRouting(),
        fileTransfers = mockk(relaxed = true),
        recoveryRepository = recoveryRepository,
        projectMemoryIdentityResolver = projectIdentityResolver,
        context = context,
        agentRunManager = manager,
        savedStateHandle = savedStateHandle,
        attachmentDraftStore = attachmentDraftStore,
        attachmentDraftSources = attachmentDraftSources
    )

    fun setLocalFolderSnapshot(snapshot: LocalFolderSnapshot) {
        localFolderRevisions.value = snapshot.revision
        localFolderSnapshots.value = snapshot
    }

    fun createUiOwner(savedStateHandle: SavedStateHandle = SavedStateHandle()): UiOwner {
        check(processClose == null)
        return UiOwner(createViewModel(savedStateHandle), savedStateHandle)
    }

    fun reopenUi(savedStateHandle: SavedStateHandle = SavedStateHandle()): AIAgentViewModel {
        check(ui == null)
        return createUiOwner(savedStateHandle).also { ui = it }.viewModel
    }

    fun closeUi() {
        ui?.close()
        ui = null
    }

    fun closeProcessOwner(): Job = processClose ?: testOwner.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        jobs.values.toList().forEach { it.cancel() }
        manager.closeForTest()
    }.also { job ->
        processClose = job
        job.invokeOnCompletion { testOwner.cancel() }
    }

    internal class UiOwner(viewModel: AIAgentViewModel, val savedStateHandle: SavedStateHandle) : AutoCloseable {
        private val store = ViewModelStore().apply { put("queue-test", viewModel) }
        private var current: AIAgentViewModel? = viewModel
        val viewModel: AIAgentViewModel get() = checkNotNull(current)

        override fun close() {
            store.clear()
            current = null
        }
    }

    fun installCommand(input: String): ActionCommandHandler {
        val handler = mockk<ActionCommandHandler>(relaxed = true)
        every { commands.resolve(input) } returns SlashCommandRegistry.ResolvedCommand.Action(handler, "")
        return handler
    }

    val jobs: MutableMap<String, Job> get() = state("sessionJobs")
    val stopping: MutableSet<String> = object : AbstractMutableSet<String>() {
        private val flow get() = state<MutableStateFlow<Set<String>>>("_stoppingSessions")
        override val size: Int get() = flow.value.size
        override fun add(element: String): Boolean {
            val before = flow.value
            flow.value = before + element
            return element !in before
        }
        override fun remove(element: String): Boolean {
            val before = flow.value
            flow.value = before - element
            return element in before
        }
        override fun iterator(): MutableIterator<String> = flow.value.toMutableSet().iterator()
    }
    val liveNotifications: com.aicode.feature.agent.presentation.notification.AgentLiveNotificationManager
        get() = dependencies.agentLiveNotificationManager
    val agentStates: MutableStateFlow<Map<String, AgentUIState>> get() = state("_agentStates")
    val runningTools: MutableStateFlow<Map<String, Map<String, RunningToolOutput>>> get() = state("_runningTools")

    // 只访问测试安排所需的运行时状态，不替代任何队列或停止逻辑。
    @Suppress("UNCHECKED_CAST")
    private fun <T> state(name: String): T = AgentRunManager::class.java.getDeclaredField(name).run {
        isAccessible = true
        get(manager) as T
    }

    override fun close() {
        closeUi()
        closeProcessOwner()
    }

    companion object {
        const val PARENT = "parent"
        const val CHILD = "child"
    }
}
